package com.synkro.server.feature.screen.shizuku

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import com.synkro.server.feature.screen.scrcpy.ScrcpyAssetVerifier
import com.synkro.server.feature.screen.scrcpy.ScrcpyControlEncoder
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Minimal abstraction over Android's `LocalSocket` so [ScrcpyBridgeController] can be unit-tested
 * on pure JVM without Robolectric.
 */
interface LocalBridgeSocket : Closeable {
    val inputStream: InputStream
    val outputStream: OutputStream
}

/**
 * Core `uid 2000` (`shell`) scrcpy-server lifecycle & socket-bridge controller shared by:
 * - [SynkroScrcpyBridgeMain] (primary `UserService`-free `IShizukuService.newProcess` + `app_process`
 *   bridge that never invokes `LoadedApk.makeApplicationInner()`), and
 * - [SynkroScrcpyUserService] (legacy Shizuku `UserService` Binder fallback).
 *
 * Bridging via `shell`-owned `LocalSocket` (`localabstract:scrcpy_<scid>`) -> loopback TCP sockets
 * authenticated by 16-byte random nonces avoids both:
 * - `app_data_file` SELinux denial when `shell` tries to read app private cache directories, and
 * - `unix_stream_socket connectto` SELinux denial when `untrusted_app` tries to connect to
 *   `shell`-created abstract UNIX sockets.
 */
class ScrcpyBridgeController(
    private val jarTargetPath: String = DEFAULT_TMP_JAR_PATH,
    private val processLauncher: (jarFile: File, scrcpyArgs: Array<String>) -> Process = { jar, args ->
        defaultProcessLauncher(jar, args)
    },
    private val localSocketConnector: (abstractName: String) -> LocalBridgeSocket = { name ->
        defaultLocalSocketConnector(name)
    },
    private val wakeupFallbackRunner: () -> Unit = { defaultWakeupFallbackRunner() },
    private val localSocketConnectTimeoutMs: Long = LOCAL_SOCKET_CONNECT_TIMEOUT_MS,
    private val localSocketRetryIntervalMs: Long = LOCAL_SOCKET_RETRY_INTERVAL_MS,
) {
    private val stateLock = Any()
    private val controlWriteLock = Any()
    private val generation = AtomicInteger(0)
    private val running = AtomicBoolean(false)
    private val displayPowerOff = AtomicBoolean(false)
    private val displayTurnedOffThisSession = AtomicBoolean(false)

    @Volatile private var scrcpyProcess: Process? = null
    @Volatile private var videoLocal: LocalBridgeSocket? = null
    @Volatile private var controlLocal: LocalBridgeSocket? = null
    @Volatile private var videoTcp: Socket? = null
    @Volatile private var controlTcp: Socket? = null
    @Volatile private var controlUplinkThread: Thread? = null

    fun startSession(
        serverJarBytes: ByteArray,
        expectedSha256: String,
        scrcpyArgs: Array<String>,
        scidHex: String,
        videoBridgePort: Int,
        videoNonce: ByteArray,
        controlBridgePort: Int,
        controlNonce: ByteArray,
    ) {
        val sha256 = expectedSha256.lowercase()
        require(videoNonce.size == NONCE_BYTES && controlNonce.size == NONCE_BYTES) {
            "Bridge nonces must be $NONCE_BYTES bytes"
        }

        val myGen = synchronized(stateLock) {
            stopSessionLocked(restorePower = true)
            generation.incrementAndGet()
        }

        try {
            val jarFile = ensureVerifiedServerJar(serverJarBytes, sha256)
            if (generation.get() != myGen) {
                throw IOException("scrcpy session cancelled before launch (gen=$myGen)")
            }

            val proc = processLauncher(jarFile, scrcpyArgs)
            synchronized(stateLock) {
                if (generation.get() != myGen) {
                    terminateProcess(proc)
                    throw IOException("scrcpy session cancelled during launch (gen=$myGen)")
                }
                scrcpyProcess = proc
                running.set(true)
                displayPowerOff.set(false)
                displayTurnedOffThisSession.set(false)
            }

            startProcessLogDrain(proc, myGen)

            // Connect as shell (uid 2000) to scrcpy's localabstract:scrcpy_<scid> socket.
            // 1st connection = video stream, 2nd connection = control stream.
            val socketName = "scrcpy_$scidHex"
            val vLocal = connectLocalSocketWithRetry(socketName, proc, myGen)
            val cLocal = try {
                connectLocalSocketWithRetry(socketName, proc, myGen)
            } catch (ex: Throwable) {
                runCatching { vLocal.close() }
                throw ex
            }

            val loopback = ipv4LoopbackAddress()
            val vTcp = try {
                Socket(loopback, videoBridgePort).apply {
                    tcpNoDelay = true
                    runCatching {
                        sendBufferSize = LOOPBACK_SOCKET_BUFFER_BYTES
                        receiveBufferSize = LOOPBACK_SOCKET_BUFFER_BYTES
                    }
                    outputStream.write(videoNonce)
                    outputStream.flush()
                }
            } catch (ex: Throwable) {
                runCatching { vLocal.close() }
                runCatching { cLocal.close() }
                throw ex
            }

            val cTcp = try {
                Socket(loopback, controlBridgePort).apply {
                    tcpNoDelay = true
                    outputStream.write(controlNonce)
                    outputStream.flush()
                }
            } catch (ex: Throwable) {
                runCatching { vTcp.close() }
                runCatching { vLocal.close() }
                runCatching { cLocal.close() }
                throw ex
            }

            synchronized(stateLock) {
                if (generation.get() != myGen) {
                    runCatching { vTcp.close() }
                    runCatching { cTcp.close() }
                    runCatching { vLocal.close() }
                    runCatching { cLocal.close() }
                    throw IOException("scrcpy session cancelled before bridge pumps started (gen=$myGen)")
                }
                videoLocal = vLocal
                controlLocal = cLocal
                videoTcp = vTcp
                controlTcp = cTcp
            }

            // Video downlink: scrcpy video LocalSocket -> app loopback TCP
            startPumpThread("synkro-scrcpy-video-$myGen", myGen) {
                pumpStream(vLocal.inputStream, vTcp.outputStream, writeLock = null)
            }

            // Control downlink: scrcpy device messages (clipboard/ack) -> app loopback TCP
            startPumpThread("synkro-scrcpy-ctrl-dl-$myGen", myGen) {
                pumpStream(cLocal.inputStream, cTcp.outputStream, writeLock = null)
            }

            // Control uplink: app loopback TCP -> scrcpy control LocalSocket
            controlUplinkThread = startPumpThread("synkro-scrcpy-ctrl-ul-$myGen", myGen) {
                pumpStream(cTcp.inputStream, cLocal.outputStream, writeLock = controlWriteLock)
            }

            logInfo("Started scrcpy-server v${ScrcpyAssetVerifier.SCRCPY_VERSION} (scid=$scidHex, gen=$myGen)")
        } catch (ex: Throwable) {
            logWarn("Failed to start scrcpy-server session (gen=$myGen): ${ex.message}", ex)
            synchronized(stateLock) {
                if (generation.get() == myGen) {
                    stopSessionLocked(restorePower = true)
                }
            }
            throw IllegalStateException("Failed to start scrcpy-server: ${ex.message}", ex)
        }
    }

    fun setDisplayPower(on: Boolean) {
        if (!on) {
            displayPowerOff.set(true)
            displayTurnedOffThisSession.set(true)
        } else {
            displayPowerOff.set(false)
        }
        // If the TCP control bridge is inactive (e.g. emergency/cleanup invocation), write directly
        // to controlLocal with exclusive lock so we never interleave mid-packet with live pumping.
        val tcpClosed = controlTcp?.let { it.isClosed || !it.isConnected } ?: true
        if (tcpClosed) {
            val wrote = writeDisplayPowerDirectly(on)
            if (on) {
                if (wrote) {
                    displayTurnedOffThisSession.set(false)
                } else if (displayTurnedOffThisSession.get()) {
                    wakeupFallbackRunner()
                }
            }
        }
    }

    fun stopSession() {
        synchronized(stateLock) {
            generation.incrementAndGet()
            stopSessionLocked(restorePower = true)
        }
    }

    fun isRunning(): Boolean {
        val proc = scrcpyProcess
        return running.get() && proc != null && proc.isAlive
    }

    internal fun ensureVerifiedServerJar(jarBytes: ByteArray, expectedSha256: String): File =
        synchronized(JAR_WRITE_LOCK) {
            val normalizedExpected = expectedSha256.lowercase()
            val target = File(jarTargetPath)
            if (target.isFile) {
                val existingHash = runCatching { ScrcpyAssetVerifier.sha256Hex(target.readBytes()) }.getOrNull()
                if (existingHash != null &&
                    MessageDigest.isEqual(existingHash.toByteArray(), normalizedExpected.toByteArray())
                ) {
                    target.setReadable(true, false)
                    target.setWritable(false, false)
                    return@synchronized target
                }
            }

            val incomingHash = ScrcpyAssetVerifier.sha256Hex(jarBytes)
            if (!MessageDigest.isEqual(incomingHash.toByteArray(), normalizedExpected.toByteArray())) {
                throw SecurityException(
                    "Refusing to write scrcpy-server.jar: SHA-256 mismatch (expected $normalizedExpected, got $incomingHash)",
                )
            }

            target.parentFile?.mkdirs()
            val tmpFile = File("$jarTargetPath.tmp")
            if (tmpFile.exists()) {
                tmpFile.setWritable(true, true)
                tmpFile.delete()
            }
            FileOutputStream(tmpFile).use { fos ->
                fos.write(jarBytes)
                fos.fd.sync()
            }
            val writtenHash = ScrcpyAssetVerifier.sha256Hex(tmpFile.readBytes())
            if (!MessageDigest.isEqual(writtenHash.toByteArray(), normalizedExpected.toByteArray())) {
                tmpFile.delete()
                throw IOException("Post-write SHA-256 verification failed for $jarTargetPath")
            }
            tmpFile.setReadable(true, false)
            tmpFile.setWritable(false, false)
            if (!tmpFile.renameTo(target)) {
                if (target.exists()) {
                    target.setWritable(true, true)
                    target.delete()
                }
                if (!tmpFile.renameTo(target)) {
                    tmpFile.setWritable(true, true)
                    tmpFile.delete()
                    throw IOException("Failed to atomically move $jarTargetPath.tmp -> $jarTargetPath")
                }
            }
            target.setReadable(true, false)
            target.setWritable(false, false)
            target
        }

    private fun onBridgeEnded(endedGen: Int) {
        // Atomic fast-path guard avoids acquiring stateLock when stopSessionLocked already
        // incremented generation/cleared running and is joining pump threads while holding stateLock.
        if (generation.get() != endedGen || !running.get()) return
        synchronized(stateLock) {
            if (generation.get() == endedGen && running.get()) {
                logInfo("scrcpy bridge ended for gen=$endedGen; cleaning up and restoring display power.")
                generation.incrementAndGet()
                stopSessionLocked(restorePower = true)
            }
        }
    }

    private fun stopSessionLocked(restorePower: Boolean) {
        running.set(false)
        val shouldWakeupIfControlDead = displayPowerOff.get() || displayTurnedOffThisSession.get()

        // 1. Close TCP bridge sockets FIRST so the control uplink pump thread terminates cleanly
        // and releases exclusive ownership of controlLocal.outputStream.
        val vTcp = videoTcp
        val cTcp = controlTcp
        videoTcp = null
        controlTcp = null
        runCatching { vTcp?.close() }
        runCatching { cTcp?.close() }

        val ulThread = controlUplinkThread
        controlUplinkThread = null
        if (ulThread != null && ulThread !== Thread.currentThread()) {
            runCatching { ulThread.join(CONTROL_UPLINK_JOIN_MS) }
        }

        // 2. Task S-09 guarantee: ALWAYS restore display power BEFORE terminating app_process.
        if (restorePower) {
            val restoredViaControl = writeDisplayPowerDirectly(on = true)
            if (!restoredViaControl && shouldWakeupIfControlDead) {
                wakeupFallbackRunner()
            }
        }
        displayPowerOff.set(false)
        displayTurnedOffThisSession.set(false)

        // 3. Close local sockets and terminate scrcpy-server app_process.
        val vLocal = videoLocal
        val cLocal = controlLocal
        videoLocal = null
        controlLocal = null
        runCatching { vLocal?.close() }
        runCatching { cLocal?.close() }

        val proc = scrcpyProcess
        scrcpyProcess = null
        if (proc != null) {
            terminateProcess(proc)
        }
    }

    private fun terminateProcess(proc: Process) {
        runCatching { proc.destroy() }
        val exited = runCatching { proc.waitFor(PROCESS_EXIT_WAIT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!exited) {
            runCatching { proc.destroyForcibly() }
        }
    }

    private fun writeDisplayPowerDirectly(on: Boolean): Boolean {
        val cLocal = controlLocal ?: return false
        return runCatching {
            synchronized(controlWriteLock) {
                val out = cLocal.outputStream
                out.write(ScrcpyControlEncoder.encodeSetDisplayPower(on))
                out.flush()
            }
            true
        }.getOrDefault(false)
    }

    private fun connectLocalSocketWithRetry(
        abstractName: String,
        proc: Process,
        myGen: Int,
    ): LocalBridgeSocket {
        val deadlineMs = System.currentTimeMillis() + localSocketConnectTimeoutMs
        var lastError: Throwable? = null
        while (System.currentTimeMillis() < deadlineMs) {
            if (generation.get() != myGen) {
                throw IOException("Cancelled while connecting to localabstract:$abstractName")
            }
            if (!proc.isAlive) {
                val exitCode = runCatching { proc.exitValue() }.getOrNull()
                throw IOException("scrcpy-server exited prematurely (exitCode=$exitCode) before opening $abstractName")
            }
            try {
                return localSocketConnector(abstractName)
            } catch (ex: IOException) {
                lastError = ex
                try {
                    Thread.sleep(localSocketRetryIntervalMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Interrupted while connecting to $abstractName")
                }
            }
        }
        throw IOException("Timed out connecting to localabstract:$abstractName", lastError)
    }

    private fun startProcessLogDrain(proc: Process, myGen: Int) {
        Thread({
            runCatching {
                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        runCatching { Log.i(PROC_LOG_TAG, line) }
                    }
                }
            }
            onBridgeEnded(myGen)
        }, "synkro-scrcpy-log-$myGen").apply {
            isDaemon = true
            start()
        }
    }

    private fun startPumpThread(name: String, myGen: Int, body: () -> Unit): Thread =
        Thread({
            try {
                body()
            } catch (_: Throwable) {
                // Socket closed or EOF
            } finally {
                onBridgeEnded(myGen)
            }
        }, name).apply {
            isDaemon = true
            start()
        }

    private fun pumpStream(input: InputStream, output: OutputStream, writeLock: Any?) {
        val buffer = ByteArray(BRIDGE_BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            if (writeLock != null) {
                synchronized(writeLock) {
                    output.write(buffer, 0, read)
                    output.flush()
                }
            } else {
                output.write(buffer, 0, read)
                output.flush()
            }
        }
    }

    private fun logInfo(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    private fun logWarn(msg: String, ex: Throwable? = null) {
        runCatching {
            if (ex != null) Log.w(TAG, msg, ex) else Log.w(TAG, msg)
        }
    }

    companion object {
        private val JAR_WRITE_LOCK = Any()
        private const val TAG: String = "SynkroScrcpyBridge"
        private const val PROC_LOG_TAG: String = "SynkroScrcpyProc"
        const val DEFAULT_TMP_JAR_PATH: String =
            "/data/local/tmp/synkro_scrcpy_server_${ScrcpyAssetVerifier.SCRCPY_VERSION}.jar"
        private const val NONCE_BYTES: Int = ScrcpyBridgeProtocol.NONCE_BYTES
        private const val BRIDGE_BUFFER_BYTES: Int = 64 * 1024
        private const val LOOPBACK_SOCKET_BUFFER_BYTES: Int = 256 * 1024
        private const val LOCAL_SOCKET_CONNECT_TIMEOUT_MS: Long = 5_000L
        private const val LOCAL_SOCKET_RETRY_INTERVAL_MS: Long = 25L
        private const val CONTROL_UPLINK_JOIN_MS: Long = 150L
        private const val PROCESS_EXIT_WAIT_MS: Long = 250L

        /**
         * Explicit IPv4 loopback (`127.0.0.1`) with zero DNS lookup. Avoids Android `libcore`'s
         * `InetAddress.getLoopbackAddress()` returning IPv6 `::1` while the bridge connects to IPv4.
         */
        fun ipv4LoopbackAddress(): InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        private fun defaultProcessLauncher(jarFile: File, scrcpyArgs: Array<String>): Process {
            val cmd = buildList {
                add("/system/bin/app_process")
                add("/")
                add("com.genymobile.scrcpy.Server")
                add(ScrcpyAssetVerifier.SCRCPY_VERSION)
                addAll(scrcpyArgs)
            }
            val pb = ProcessBuilder(cmd).apply {
                environment()["CLASSPATH"] = jarFile.absolutePath
                redirectErrorStream(true)
            }
            return pb.start()
        }

        private fun defaultLocalSocketConnector(abstractName: String): LocalBridgeSocket {
            val sock = LocalSocket()
            try {
                sock.connect(LocalSocketAddress(abstractName, LocalSocketAddress.Namespace.ABSTRACT))
            } catch (ex: IOException) {
                runCatching { sock.close() }
                throw ex
            }
            return object : LocalBridgeSocket {
                override val inputStream: InputStream get() = sock.inputStream
                override val outputStream: OutputStream get() = sock.outputStream
                override fun close() = sock.close()
            }
        }

        private fun defaultWakeupFallbackRunner() {
            runCatching {
                Log.w(TAG, "Control socket unavailable while restoring display power; invoking KEYCODE_WAKEUP fallback.")
            }
            runCatching {
                val p = ProcessBuilder("input", "keyevent", "224").start()
                p.waitFor(2, TimeUnit.SECONDS)
            }.onFailure { ex ->
                runCatching { Log.w(TAG, "KEYCODE_WAKEUP fallback failed: ${ex.message}", ex) }
            }
        }
    }
}
