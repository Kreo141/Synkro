package com.synkro.server.feature.screen.shizuku

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import com.synkro.server.feature.screen.shizuku.ScrcpyBridgeProtocol.BridgeRequest
import com.synkro.server.feature.screen.shizuku.ScrcpyBridgeProtocol.BridgeResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Minimal abstraction over a Shizuku `IRemoteProcess` so [ShizukuRemoteProcessConnector] can be
 * thoroughly tested on pure JVM using in-memory pipes.
 */
interface RemoteProcessSession {
    val stdin: OutputStream
    val stdout: InputStream
    val stderr: InputStream
    fun isAlive(): Boolean
    fun waitForExit(timeoutMs: Long): Boolean
    fun destroy()
}

fun interface RemoteProcessLauncher {
    fun launch(): RemoteProcessSession
}

/**
 * Launches [SynkroScrcpyBridgeMain] as a standalone `uid 2000` (`shell`) `app_process` directly
 * through Shizuku 13.x `IShizukuService.newProcess(...)` (obtained from `Shizuku.getBinder()`),
 * completely bypassing Shizuku's `UserService` (`ServiceStarter` -> `LoadedApk.makeApplicationInner`)
 * which crashes with a `NullPointerException` on Android 16 / Infinix XOS and similar OEM builds.
 *
 * Passing `env = null` to `IShizukuService.newProcess` preserves `shizuku_server`'s full
 * environment (`BOOTCLASSPATH`, `ANDROID_ROOT`, `ANDROID_ART_ROOT`, etc.), while setting
 * `CLASSPATH` via `/system/bin/sh -c` positional parameters avoids shell injection and replaces
 * the shell directly with `app_process` via `exec`.
 */
class ShizukuRemoteProcessConnector(
    private val processLauncher: RemoteProcessLauncher,
    private val readyTimeoutMs: Long = DEFAULT_READY_TIMEOUT_MS,
    private val startSessionTimeoutMs: Long = DEFAULT_START_SESSION_TIMEOUT_MS,
    private val controlCommandTimeoutMs: Long = DEFAULT_CONTROL_COMMAND_TIMEOUT_MS,
) : ScrcpyUserServiceConnector {

    override suspend fun bind(): ScrcpyUserServiceHandle = withContext(Dispatchers.IO) {
        val session = try {
            processLauncher.launch()
        } catch (ex: Throwable) {
            throw IOException("Failed to spawn Shizuku remote bridge process: ${ex.message}", ex)
        }

        val handle = ShizukuRemoteProcessHandle(
            session = session,
            startSessionTimeoutMs = startSessionTimeoutMs,
            controlCommandTimeoutMs = controlCommandTimeoutMs,
        )
        try {
            handle.awaitReady(readyTimeoutMs)
            handle
        } catch (ex: CancellationException) {
            runCatching { handle.unbind() }
            throw ex
        } catch (ex: Throwable) {
            runCatching { handle.unbind() }
            throw IOException("Shizuku remote bridge process failed to become ready: ${ex.message}", ex)
        }
    }

    companion object {
        private const val TAG: String = "SynkroBridgeClient"
        private const val STDERR_LOG_TAG: String = "SynkroBridgeErr"
        private const val STDOUT_LOG_TAG: String = "SynkroBridgeOut"
        const val DEFAULT_READY_TIMEOUT_MS: Long = 8_000L
        const val DEFAULT_START_SESSION_TIMEOUT_MS: Long = 12_000L
        const val DEFAULT_CONTROL_COMMAND_TIMEOUT_MS: Long = 3_000L

        fun forAndroid(
            context: Context,
            readyTimeoutMs: Long = DEFAULT_READY_TIMEOUT_MS,
        ): ShizukuRemoteProcessConnector = ShizukuRemoteProcessConnector(
            processLauncher = RemoteProcessLauncher { launchAndroidShizukuBridge(context) },
            readyTimeoutMs = readyTimeoutMs,
        )

        internal fun resolveApkClasspath(context: Context): String {
            val appInfo = context.applicationInfo
            val dirs = buildList {
                val base = appInfo.sourceDir
                if (!base.isNullOrBlank()) add(base)
                appInfo.splitSourceDirs?.forEach { split ->
                    if (!split.isNullOrBlank()) add(split)
                }
            }
            if (dirs.isEmpty()) {
                throw IOException("Unable to resolve Synkro APK sourceDir for Shizuku bridge classpath.")
            }
            return dirs.joinToString(File.pathSeparator)
        }

        internal fun buildBridgeLaunchCommand(
            classpath: String,
            niceName: String,
            mainClassName: String = SynkroScrcpyBridgeMain::class.java.name,
        ): Array<String> {
            require(classpath.isNotBlank()) { "APK classpath must not be blank" }
            require(niceName.isNotBlank()) { "Process niceName must not be blank" }
            require(mainClassName.isNotBlank()) { "Main class name must not be blank" }
            return arrayOf(
                "/system/bin/sh",
                "-c",
                "CLASSPATH=\"\$1\" exec /system/bin/app_process / --nice-name=\"\$2\" \"\$3\"",
                "synkro-bridge-launcher",
                classpath,
                niceName,
                mainClassName,
            )
        }

        private fun launchAndroidShizukuBridge(context: Context): RemoteProcessSession {
            val binder = Shizuku.getBinder()
                ?: throw IOException("Shizuku binder is null; Shizuku service is not connected.")
            val service = IShizukuService.Stub.asInterface(binder)
                ?: throw IOException("Failed to obtain IShizukuService proxy from Shizuku binder.")

            val classpath = resolveApkClasspath(context)
            val niceName = "${context.packageName}:scrcpy"
            val cmd = buildBridgeLaunchCommand(classpath = classpath, niceName = niceName)

            val remote: IRemoteProcess = try {
                // Pass env = null so the child inherits shizuku_server's full Android runtime
                // environment (BOOTCLASSPATH, ANDROID_ROOT, ANDROID_ART_ROOT, etc.).
                service.newProcess(cmd, null, null)
                    ?: throw IOException("IShizukuService.newProcess returned null.")
            } catch (ex: Throwable) {
                throw IOException("IShizukuService.newProcess failed: ${ex.message}", ex)
            }

            var stdinOut: OutputStream? = null
            var stdoutIn: InputStream? = null
            var stderrIn: InputStream? = null
            try {
                val stdinPfd = remote.outputStream
                    ?: throw IOException("IRemoteProcess.getOutputStream returned null.")
                stdinOut = ParcelFileDescriptor.AutoCloseOutputStream(stdinPfd)

                val stdoutPfd = remote.inputStream
                    ?: throw IOException("IRemoteProcess.getInputStream returned null.")
                stdoutIn = ParcelFileDescriptor.AutoCloseInputStream(stdoutPfd)

                val stderrPfd = remote.errorStream
                    ?: throw IOException("IRemoteProcess.getErrorStream returned null.")
                stderrIn = ParcelFileDescriptor.AutoCloseInputStream(stderrPfd)
            } catch (ex: Throwable) {
                runCatching { stdinOut?.close() }
                runCatching { stdoutIn?.close() }
                runCatching { stderrIn?.close() }
                runCatching { remote.destroy() }
                throw ex
            }

            return AndroidShizukuRemoteProcessSession(
                remote = remote,
                stdin = stdinOut,
                stdout = stdoutIn,
                stderr = stderrIn,
            )
        }
    }

    private class AndroidShizukuRemoteProcessSession(
        private val remote: IRemoteProcess,
        override val stdin: OutputStream,
        override val stdout: InputStream,
        override val stderr: InputStream,
    ) : RemoteProcessSession {
        override fun isAlive(): Boolean = runCatching { remote.alive() }.getOrDefault(false)

        override fun waitForExit(timeoutMs: Long): Boolean =
            runCatching { remote.waitForTimeout(timeoutMs, TimeUnit.MILLISECONDS.name) }.getOrDefault(false)

        override fun destroy() {
            runCatching { remote.destroy() }
        }
    }

    internal class ShizukuRemoteProcessHandle(
        private val session: RemoteProcessSession,
        private val startSessionTimeoutMs: Long = DEFAULT_START_SESSION_TIMEOUT_MS,
        private val controlCommandTimeoutMs: Long = DEFAULT_CONTROL_COMMAND_TIMEOUT_MS,
    ) : ScrcpyUserServiceHandle {
        private val writeLock = Any()
        private val stderrLock = Any()
        private val nextReqId = AtomicInteger(1)
        private val closed = AtomicBoolean(false)

        private val dataOut = DataOutputStream(BufferedOutputStream(session.stdin, STDIN_BUFFER_BYTES))
        private val readyReceived = AtomicBoolean(false)
        private val readyDeferred = CompletableDeferred<Unit>()
        private val pending = ConcurrentHashMap<Int, CompletableFuture<BridgeResponse>>()
        private val recentStderr = ArrayDeque<String>(MAX_STDERR_LINES)
        private val stderrThread: Thread

        init {
            stderrThread = startStderrDrainThread()
            startStdoutReaderThread()
        }

        suspend fun awaitReady(timeoutMs: Long) {
            try {
                withTimeout(timeoutMs) {
                    readyDeferred.await()
                }
            } catch (ex: TimeoutCancellationException) {
                throw IOException(appendStderr("Timed out after ${timeoutMs}ms waiting for bridge READY"), ex)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Throwable) {
                throw IOException(appendStderr(ex.message ?: "Bridge exited before READY"), ex)
            }
        }

        override fun startSession(
            serverJarBytes: ByteArray,
            expectedSha256: String,
            scrcpyArgs: Array<String>,
            scidHex: String,
            videoBridgePort: Int,
            videoNonce: ByteArray,
            controlBridgePort: Int,
            controlNonce: ByteArray,
        ) {
            val reqId = nextReqId.getAndIncrement()
            val response = sendAndAwait(
                request = BridgeRequest.StartSession(
                    reqId = reqId,
                    expectedSha256 = expectedSha256,
                    scidHex = scidHex,
                    videoBridgePort = videoBridgePort,
                    videoNonce = videoNonce,
                    controlBridgePort = controlBridgePort,
                    controlNonce = controlNonce,
                    scrcpyArgs = scrcpyArgs,
                    serverJarBytes = serverJarBytes,
                ),
                timeoutMs = startSessionTimeoutMs,
            )
            when (response) {
                is BridgeResponse.Ok -> Unit
                is BridgeResponse.Error -> throw IOException(appendStderr(response.message))
                else -> throw IOException("Unexpected response to StartSession: $response")
            }
        }

        override fun setDisplayPower(on: Boolean) {
            if (closed.get()) return
            runCatching {
                val reqId = nextReqId.getAndIncrement()
                val response = sendAndAwait(
                    request = BridgeRequest.SetDisplayPower(reqId = reqId, on = on),
                    timeoutMs = controlCommandTimeoutMs,
                )
                if (response is BridgeResponse.Error) {
                    logWarn("setDisplayPower($on) bridge error: ${response.message}")
                }
            }.onFailure { ex ->
                logWarn("setDisplayPower($on) failed: ${ex.message}")
            }
        }

        override fun stopSession() {
            if (closed.get()) return
            runCatching {
                val reqId = nextReqId.getAndIncrement()
                val response = sendAndAwait(
                    request = BridgeRequest.StopSession(reqId = reqId),
                    timeoutMs = controlCommandTimeoutMs,
                )
                if (response is BridgeResponse.Error) {
                    logWarn("stopSession() bridge error: ${response.message}")
                }
            }.onFailure { ex ->
                logWarn("stopSession() failed: ${ex.message}")
            }
        }

        override fun isRunning(): Boolean {
            if (closed.get() || !session.isAlive()) return false
            return runCatching {
                val reqId = nextReqId.getAndIncrement()
                val response = sendAndAwait(
                    request = BridgeRequest.IsRunning(reqId = reqId),
                    timeoutMs = IS_RUNNING_TIMEOUT_MS,
                )
                (response as? BridgeResponse.BoolResult)?.value ?: false
            }.getOrDefault(false)
        }

        override fun unbind() {
            if (!closed.compareAndSet(false, true)) return

            // 1. Best-effort graceful shutdown command ONLY if the bridge reached READY and is
            // still alive; avoids wasting SHUTDOWN_ACK_TIMEOUT_MS on a hung/unready process.
            runCatching {
                if (readyReceived.get() && session.isAlive()) {
                    val reqId = nextReqId.getAndIncrement()
                    sendAndAwait(
                        request = BridgeRequest.Shutdown(reqId = reqId),
                        timeoutMs = SHUTDOWN_ACK_TIMEOUT_MS,
                        allowWhenClosing = true,
                    )
                }
            }

            // 2. Close stdin first (triggers immediate EOF cleanup in SynkroScrcpyBridgeMain if
            // shutdown was not acknowledged), then stdout/stderr.
            runCatching {
                synchronized(writeLock) {
                    dataOut.close()
                }
            }
            runCatching { session.stdin.close() }
            runCatching { session.stdout.close() }
            runCatching { session.stderr.close() }

            // 3. Give a ready bridge a brief window to exit cleanly before forceful destroy();
            // destroy an unready/hung bridge immediately.
            val exited = if (readyReceived.get()) {
                runCatching { session.waitForExit(CLEAN_EXIT_WAIT_MS) }.getOrDefault(false)
            } else {
                false
            }
            if (!exited) {
                runCatching { session.destroy() }
            }

            failAllPending(IOException("Shizuku remote bridge closed"))
        }

        private fun sendAndAwait(
            request: BridgeRequest,
            timeoutMs: Long,
            allowWhenClosing: Boolean = false,
        ): BridgeResponse {
            if (closed.get() && !allowWhenClosing) {
                throw IOException("Shizuku remote bridge handle is already closed")
            }
            val future = CompletableFuture<BridgeResponse>()
            pending[request.reqId] = future
            try {
                synchronized(writeLock) {
                    if (closed.get() && !allowWhenClosing) {
                        throw IOException("Shizuku remote bridge handle is already closed")
                    }
                    ScrcpyBridgeProtocol.writeRequest(dataOut, request)
                }
            } catch (ex: Throwable) {
                pending.remove(request.reqId)
                throw IOException(appendStderr("Failed writing bridge request: ${ex.message}"), ex)
            }

            return try {
                future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (ex: TimeoutException) {
                pending.remove(request.reqId)
                throw IOException(appendStderr("Timed out after ${timeoutMs}ms waiting for bridge reply"), ex)
            } catch (ex: ExecutionException) {
                pending.remove(request.reqId)
                val cause = ex.cause ?: ex
                throw IOException(appendStderr(cause.message ?: "Bridge command failed"), cause)
            } catch (ex: InterruptedException) {
                pending.remove(request.reqId)
                Thread.currentThread().interrupt()
                throw IOException("Interrupted waiting for bridge reply", ex)
            }
        }

        private fun startStdoutReaderThread() {
            Thread({
                var terminationError: IOException? = null
                try {
                    BufferedReader(InputStreamReader(session.stdout, StandardCharsets.UTF_8)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            val parsed = ScrcpyBridgeProtocol.parseResponseLine(line)
                            if (parsed == null) {
                                if (line.isNotBlank()) {
                                    runCatching { Log.i(STDOUT_LOG_TAG, line) }
                                }
                                continue
                            }
                            when (parsed) {
                                BridgeResponse.Ready -> {
                                    readyReceived.set(true)
                                    readyDeferred.complete(Unit)
                                }
                                is BridgeResponse.Ok -> pending.remove(parsed.reqId)?.complete(parsed)
                                is BridgeResponse.BoolResult -> pending.remove(parsed.reqId)?.complete(parsed)
                                is BridgeResponse.Error -> pending.remove(parsed.reqId)?.complete(parsed)
                            }
                        }
                    }
                } catch (ex: Throwable) {
                    if (!closed.get()) {
                        terminationError = IOException("Shizuku bridge stdout reader failed: ${ex.message}", ex)
                    }
                } finally {
                    if (!closed.get()) {
                        runCatching { stderrThread.join(STDERR_DRAIN_JOIN_MS) }
                    }
                    val err = terminationError
                        ?: IOException("Shizuku bridge process exited unexpectedly")
                    failAllPending(err)
                }
            }, "synkro-bridge-stdout").apply {
                isDaemon = true
                start()
            }
        }

        private fun startStderrDrainThread(): Thread =
            Thread({
                runCatching {
                    BufferedReader(InputStreamReader(session.stderr, StandardCharsets.UTF_8)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            synchronized(stderrLock) {
                                if (recentStderr.size >= MAX_STDERR_LINES) {
                                    recentStderr.removeFirst()
                                }
                                recentStderr.addLast(line)
                            }
                            runCatching { Log.w(STDERR_LOG_TAG, line) }
                        }
                    }
                }
            }, "synkro-bridge-stderr").apply {
                isDaemon = true
                start()
            }

        private fun failAllPending(error: Throwable) {
            if (!readyDeferred.isCompleted) {
                readyDeferred.completeExceptionally(error)
            }
            val keys = pending.keys.toList()
            for (k in keys) {
                pending.remove(k)?.completeExceptionally(error)
            }
        }

        private fun appendStderr(base: String): String {
            if (base.contains("[stderr:")) return base
            val tail = synchronized(stderrLock) {
                if (recentStderr.isEmpty()) "" else recentStderr.joinToString(" | ")
            }
            return if (tail.isEmpty()) base else "$base [stderr: $tail]"
        }

        private fun logWarn(msg: String) {
            runCatching { Log.w(TAG, msg) }
        }

        companion object {
            private const val STDIN_BUFFER_BYTES: Int = 32 * 1024
            private const val MAX_STDERR_LINES: Int = 16
            private const val STDERR_DRAIN_JOIN_MS: Long = 100L
            private const val IS_RUNNING_TIMEOUT_MS: Long = 1_500L
            private const val SHUTDOWN_ACK_TIMEOUT_MS: Long = 1_000L
            private const val CLEAN_EXIT_WAIT_MS: Long = 500L
        }
    }
}

/**
 * Resilient connector that prefers the `UserService`-free [primary] launcher (`IShizukuService.newProcess`
 * + pure `app_process`, which works on Android 10–16+ including Infinix XOS without touching
 * `LoadedApk.makeApplicationInner()`) and automatically falls back to [fallback] (`Shizuku.bindUserService`)
 * if [primary] fails while the Shizuku binder is still alive.
 */
class FallbackScrcpyUserServiceConnector(
    private val primary: ScrcpyUserServiceConnector,
    private val fallback: ScrcpyUserServiceConnector,
    private val isBinderAlive: () -> Boolean = { runCatching { Shizuku.pingBinder() }.getOrDefault(false) },
) : ScrcpyUserServiceConnector {

    override suspend fun bind(): ScrcpyUserServiceHandle {
        val primaryError = try {
            return primary.bind()
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Throwable) {
            ex
        }

        if (!isBinderAlive()) {
            throw IOException(
                "Primary Shizuku remote bridge failed and Shizuku binder is no longer alive: ${primaryError.message}",
                primaryError,
            )
        }

        runCatching {
            Log.w(
                TAG,
                "Primary UserService-free Shizuku bridge failed (${primaryError.message}); falling back to Shizuku.bindUserService.",
                primaryError,
            )
        }

        return try {
            fallback.bind()
        } catch (ex: CancellationException) {
            throw ex
        } catch (fallbackError: Throwable) {
            throw IOException(
                "Both Shizuku bridge paths failed — newProcess: ${primaryError.message}; UserService fallback: ${fallbackError.message}",
                fallbackError,
            ).apply {
                addSuppressed(primaryError)
            }
        }
    }

    companion object {
        private const val TAG: String = "SynkroScrcpyConnect"
    }
}
