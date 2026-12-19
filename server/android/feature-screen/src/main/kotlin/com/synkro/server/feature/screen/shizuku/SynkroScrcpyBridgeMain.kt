package com.synkro.server.feature.screen.shizuku

import android.util.Log
import androidx.annotation.Keep
import com.synkro.server.feature.screen.shizuku.ScrcpyBridgeProtocol.BridgeRequest
import com.synkro.server.feature.screen.shizuku.ScrcpyBridgeProtocol.BridgeResponse
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Pure `app_process` entry point launched via Shizuku's `IShizukuService.newProcess(...)` under
 * `uid 2000` (`shell`, or `uid 0` if rooted).
 *
 * Unlike Shizuku's `UserService` bootstrapper (`moe.shizuku.starter.ServiceStarter`), this entry
 * point NEVER constructs an `ActivityThread`, `Context`, or `Application`, and NEVER calls
 * `LoadedApk.makeApplicationInner()` — eliminating the Android 16 / OEM (e.g. Infinix XOS)
 * `LoadedApk.makeApplicationInner()` `NullPointerException` that causes `Shizuku.bindUserService`
 * to time out.
 *
 * Lifecycle & safety guarantees:
 * - Immediately captures raw `fd 1` for protocol responses and redirects `System.out -> System.err`
 *   so stray logs never corrupt the response stream.
 * - Executes `StartSession` on a single-thread daemon worker while keeping the `stdin` command
 *   reader non-blocking, so `StopSession`, `SetDisplayPower`, `Shutdown`, and `stdin` EOF (app
 *   crash) are handled immediately without waiting on socket retries.
 * - Always calls [ScrcpyBridgeController.stopSession] on `Shutdown`, `stdin` EOF, fatal protocol
 *   error, and JVM shutdown hook, guaranteeing physical display power restoration (`[0x0A, 0x01]`
 *   + `input keyevent 224` fallback) and child `scrcpy-server` cleanup.
 */
@Keep
object SynkroScrcpyBridgeMain {
    private const val TAG: String = "SynkroBridgeMain"
    private const val WORKER_SHUTDOWN_WAIT_MS: Long = 300L

    @Keep
    @JvmStatic
    fun main(args: Array<String>) {
        val rawIn = BufferedInputStream(FileInputStream(FileDescriptor.`in`))
        val rawOut = BufferedOutputStream(FileOutputStream(FileDescriptor.out))
        val rawErr = PrintStream(FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8.name())
        // Redirect System.out to raw fd 2 immediately so third-party/framework prints cannot
        // interleave with framed protocol lines on fd 1 and remain visible to parent stderr drain.
        System.setOut(rawErr)

        val controller = ScrcpyBridgeController()
        val shutdownHook = Thread({
            runCatching { controller.stopSession() }
        }, "synkro-bridge-shutdown-hook")
        runCatching { Runtime.getRuntime().addShutdownHook(shutdownHook) }

        try {
            runLoop(
                input = rawIn,
                output = rawOut,
                controller = controller,
            )
        } catch (ex: Throwable) {
            logWarn("Bridge main loop terminated with error: ${ex.message}", ex)
            runCatching {
                rawErr.println("SynkroBridgeMain fatal: ${ex.message ?: ex.javaClass.simpleName}")
                ex.printStackTrace(rawErr)
                rawErr.flush()
            }
        } finally {
            runCatching { controller.stopSession() }
            runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
            runCatching { rawOut.flush() }
            runCatching { rawErr.flush() }
            exitProcess(0)
        }
    }

    internal fun runLoop(
        input: InputStream,
        output: OutputStream,
        controller: ScrcpyBridgeController,
    ) {
        val outLock = Any()
        val dataIn = DataInputStream(input)
        val startExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "synkro-bridge-start-worker").apply { isDaemon = true }
        }

        fun sendResponse(response: BridgeResponse, leadingNewline: Boolean = false) {
            val line = ScrcpyBridgeProtocol.formatResponse(response)
            val payload = if (leadingNewline) "\n$line\n" else "$line\n"
            val bytes = payload.toByteArray(StandardCharsets.UTF_8)
            synchronized(outLock) {
                output.write(bytes)
                output.flush()
            }
        }

        try {
            // Leading newline ensures READY starts on a clean line even if native code printed
            // partial diagnostics to fd 1 before main() ran.
            sendResponse(BridgeResponse.Ready, leadingNewline = true)

            while (true) {
                val request = ScrcpyBridgeProtocol.readRequest(dataIn) ?: break
                when (request) {
                    is BridgeRequest.StartSession -> {
                        startExecutor.execute {
                            try {
                                controller.startSession(
                                    serverJarBytes = request.serverJarBytes,
                                    expectedSha256 = request.expectedSha256,
                                    scrcpyArgs = request.scrcpyArgs,
                                    scidHex = request.scidHex,
                                    videoBridgePort = request.videoBridgePort,
                                    videoNonce = request.videoNonce,
                                    controlBridgePort = request.controlBridgePort,
                                    controlNonce = request.controlNonce,
                                )
                                runCatching { sendResponse(BridgeResponse.Ok(request.reqId)) }
                            } catch (ex: Throwable) {
                                runCatching {
                                    sendResponse(
                                        BridgeResponse.Error(
                                            reqId = request.reqId,
                                            message = ex.message ?: ex.javaClass.simpleName,
                                        ),
                                    )
                                }
                            }
                        }
                    }

                    is BridgeRequest.SetDisplayPower -> {
                        try {
                            controller.setDisplayPower(request.on)
                            sendResponse(BridgeResponse.Ok(request.reqId))
                        } catch (ex: Throwable) {
                            sendResponse(
                                BridgeResponse.Error(
                                    reqId = request.reqId,
                                    message = ex.message ?: ex.javaClass.simpleName,
                                ),
                            )
                        }
                    }

                    is BridgeRequest.StopSession -> {
                        try {
                            controller.stopSession()
                            sendResponse(BridgeResponse.Ok(request.reqId))
                        } catch (ex: Throwable) {
                            sendResponse(
                                BridgeResponse.Error(
                                    reqId = request.reqId,
                                    message = ex.message ?: ex.javaClass.simpleName,
                                ),
                            )
                        }
                    }

                    is BridgeRequest.IsRunning -> {
                        try {
                            sendResponse(BridgeResponse.BoolResult(request.reqId, controller.isRunning()))
                        } catch (ex: Throwable) {
                            sendResponse(
                                BridgeResponse.Error(
                                    reqId = request.reqId,
                                    message = ex.message ?: ex.javaClass.simpleName,
                                ),
                            )
                        }
                    }

                    is BridgeRequest.Shutdown -> {
                        runCatching { controller.stopSession() }
                        runCatching { sendResponse(BridgeResponse.Ok(request.reqId)) }
                        break
                    }
                }
            }
        } finally {
            runCatching { controller.stopSession() }
            startExecutor.shutdownNow()
            runCatching { startExecutor.awaitTermination(WORKER_SHUTDOWN_WAIT_MS, TimeUnit.MILLISECONDS) }
        }
    }

    private fun logWarn(msg: String, ex: Throwable? = null) {
        runCatching {
            if (ex != null) Log.w(TAG, msg, ex) else Log.w(TAG, msg)
        }
    }
}
