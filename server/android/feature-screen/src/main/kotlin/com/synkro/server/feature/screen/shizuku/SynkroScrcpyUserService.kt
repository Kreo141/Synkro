package com.synkro.server.feature.screen.shizuku

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import androidx.annotation.Keep
import com.synkro.server.feature.screen.scrcpy.ScrcpyAssetVerifier
import com.synkro.server.feature.screen.scrcpy.ScrcpyControlEncoder
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shizuku UserService running under `uid 2000` (`shell`) to extract, SHA-256-verify, launch,
 * and bridge `scrcpy-server` v3.3.4 across Android 10-16 SELinux boundaries (Tasks S-08 & S-09).
 *
 * Bridging via `shell`-owned `LocalSocket` (`localabstract:scrcpy_<scid>`) -> loopback TCP
 * sockets authenticated by 16-byte random nonces avoids both:
 * - `app_data_file` SELinux denial when `shell` tries to read app cache directories, and
 * - `unix_stream_socket connectto` SELinux denial when `untrusted_app` tries to connect to
 *   `shell`-created abstract UNIX sockets.
 */
@Keep
class SynkroScrcpyUserService() : ISynkroScrcpyUserService.Stub() {
    private val stateLock = Any()
    private val controlWriteLock = Any()
    private val generation = AtomicInteger(0)
    private val running = AtomicBoolean(false)
    private val displayPowerOff = AtomicBoolean(false)

    @Volatile private var scrcpyProcess: Process? = null
    @Volatile private var videoLocal: LocalSocket? = null
    @Volatile private var controlLocal: LocalSocket? = null
    @Volatile private var videoTcp: Socket? = null
    @Volatile private var controlTcp: Socket? = null
    @Volatile private var controlUplinkThread: Thread? = null

    override fun startSession(
        serverJarBytes: ByteArray?,
        expectedSha256: String?,
        scrcpyArgs: Array<String>?,
        scidHex: String?,
        videoBridgePort: Int,
        videoNonce: ByteArray?,
        controlBridgePort: Int,
        controlNonce: ByteArray?,
    ) {
        val jarBytes = serverJarBytes ?: throw IllegalArgumentException("serverJarBytes is null")
        val sha256 = expectedSha256?.lowercase() ?: throw IllegalArgumentException("expectedSha256 is null")
        val args = scrcpyArgs ?: emptyArray()
        val scid = scidHex ?: throw IllegalArgumentException("scidHex is null")
        val vNonce = videoNonce ?: throw IllegalArgumentException("videoNonce is null")
        val cNonce = controlNonce ?: throw IllegalArgumentException("controlNonce is null")
        require(vNonce.size == NONCE_BYTES && cNonce.size == NONCE_BYTES) {
            "Bridge nonces must be $NONCE_BYTES bytes"
        }

        val myGen = synchronized(stateLock) {
            stopSessionLocked(restorePower = true)
            generation.incrementAndGet()
        }

        try {
            val jarFile = ensureVerifiedServerJar(jarBytes, sha256)
            val cmd = buildList {
                add("app_process")
                add("/")
                add("com.genymobile.scrcpy.Server")
                add(ScrcpyAssetVerifier.SCRCPY_VERSION)
                addAll(args)
            }
            val pb = ProcessBuilder(cmd).apply {
                environment()["CLASSPATH"] = jarFile.absolutePath
                redirectErrorStream(true)
            }
            val proc = pb.start()
            scrcpyProcess = proc
            running.set(true)
            displayPowerOff.set(false)

            startProcessLogDrain(proc, myGen)

            // Connect as shell (uid 2000) to scrcpy's localabstract:scrcpy_<scid> socket.
            // 1st connection = video stream, 2nd connection = control stream.
            val socketName = "scrcpy_$scid"
            val vLocal = connectLocalSocketWithRetry(socketName, proc)
            val cLocal = try {
                connectLocalSocketWithRetry(socketName, proc)
            } catch (ex: Throwable) {
                runCatching { vLocal.close() }
                throw ex
            }

            val vTcp = Socket(LOOPBACK_HOST, videoBridgePort).apply {
                tcpNoDelay = true
                outputStream.write(vNonce)
                outputStream.flush()
            }
            val cTcp = try {
                Socket(LOOPBACK_HOST, controlBridgePort).apply {
                    tcpNoDelay = true
                    outputStream.write(cNonce)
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
                    return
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

            logInfo("Started scrcpy-server v${ScrcpyAssetVerifier.SCRCPY_VERSION} (scid=$scid, gen=$myGen)")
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

    override fun setDisplayPower(on: Boolean) {
        displayPowerOff.set(!on)
        // If the TCP control bridge is inactive (e.g. emergency/cleanup invocation), write directly
        // to controlLocal with exclusive lock so we never interleave mid-packet with live pumping.
        val tcpClosed = controlTcp?.let { it.isClosed || !it.isConnected } ?: true
        if (tcpClosed) {
            val wrote = writeDisplayPowerDirectly(on)
            if (on && !wrote) {
                runWakeupKeyeventFallback()
            }
        }
    }

    override fun stopSession() {
        synchronized(stateLock) {
            generation.incrementAndGet()
            stopSessionLocked(restorePower = true)
        }
    }

    override fun isRunning(): Boolean {
        val proc = scrcpyProcess
        return running.get() && proc != null && proc.isAlive
    }

    override fun destroy() {
        logInfo("Destroying SynkroScrcpyUserService")
        runCatching {
            synchronized(stateLock) {
                generation.incrementAndGet()
                stopSessionLocked(restorePower = true)
            }
        }
        System.exit(0)
    }

    private fun onBridgeEnded(endedGen: Int) {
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
        val wasDisplayOff = displayPowerOff.get()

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
            if (!restoredViaControl && wasDisplayOff) {
                runWakeupKeyeventFallback()
            }
        }
        displayPowerOff.set(false)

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
            runCatching { proc.destroy() }
            val exited = runCatching { proc.waitFor(PROCESS_EXIT_WAIT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!exited) {
                runCatching { proc.destroyForcibly() }
            }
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

    private fun runWakeupKeyeventFallback() {
        logWarn("Control socket unavailable while restoring display power; invoking KEYCODE_WAKEUP fallback.")
        runCatching {
            val p = ProcessBuilder("input", "keyevent", "224").start()
            p.waitFor(2, TimeUnit.SECONDS)
        }.onFailure { ex ->
            logWarn("KEYCODE_WAKEUP fallback failed: ${ex.message}", ex)
        }
    }

    private fun ensureVerifiedServerJar(jarBytes: ByteArray, expectedSha256: String): File {
        val target = File(TMP_JAR_PATH)
        if (target.isFile) {
            val existingHash = runCatching { ScrcpyAssetVerifier.sha256Hex(target.readBytes()) }.getOrNull()
            if (existingHash != null && MessageDigest.isEqual(existingHash.toByteArray(), expectedSha256.toByteArray())) {
                target.setReadable(true, false)
                return target
            }
        }

        val incomingHash = ScrcpyAssetVerifier.sha256Hex(jarBytes)
        if (!MessageDigest.isEqual(incomingHash.toByteArray(), expectedSha256.toByteArray())) {
            throw SecurityException(
                "Refusing to write scrcpy-server.jar: SHA-256 mismatch (expected $expectedSha256, got $incomingHash)",
            )
        }

        val tmpFile = File("$TMP_JAR_PATH.tmp")
        FileOutputStream(tmpFile).use { fos ->
            fos.write(jarBytes)
            fos.fd.sync()
        }
        val writtenHash = ScrcpyAssetVerifier.sha256Hex(tmpFile.readBytes())
        if (!MessageDigest.isEqual(writtenHash.toByteArray(), expectedSha256.toByteArray())) {
            tmpFile.delete()
            throw IOException("Post-write SHA-256 verification failed for $TMP_JAR_PATH")
        }
        tmpFile.setReadable(true, false)
        if (!tmpFile.renameTo(target)) {
            target.delete()
            if (!tmpFile.renameTo(target)) {
                tmpFile.delete()
                throw IOException("Failed to atomically move $TMP_JAR_PATH.tmp -> $TMP_JAR_PATH")
            }
        }
        target.setReadable(true, false)
        return target
    }

    private fun connectLocalSocketWithRetry(abstractName: String, proc: Process): LocalSocket {
        val deadlineMs = System.currentTimeMillis() + LOCAL_SOCKET_CONNECT_TIMEOUT_MS
        var lastError: Throwable? = null
        while (System.currentTimeMillis() < deadlineMs) {
            if (!proc.isAlive) {
                val exitCode = runCatching { proc.exitValue() }.getOrNull()
                throw IOException("scrcpy-server exited prematurely (exitCode=$exitCode) before opening $abstractName")
            }
            val sock = LocalSocket()
            try {
                sock.connect(LocalSocketAddress(abstractName, LocalSocketAddress.Namespace.ABSTRACT))
                return sock
            } catch (ex: IOException) {
                lastError = ex
                runCatching { sock.close() }
                try {
                    Thread.sleep(LOCAL_SOCKET_RETRY_INTERVAL_MS)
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
        private const val TAG: String = "SynkroScrcpySvc"
        private const val PROC_LOG_TAG: String = "SynkroScrcpyProc"
        private const val LOOPBACK_HOST: String = "127.0.0.1"
        private const val TMP_JAR_PATH: String =
            "/data/local/tmp/synkro_scrcpy_server_${ScrcpyAssetVerifier.SCRCPY_VERSION}.jar"
        private const val NONCE_BYTES: Int = 16
        private const val BRIDGE_BUFFER_BYTES: Int = 16 * 1024
        private const val LOCAL_SOCKET_CONNECT_TIMEOUT_MS: Long = 5_000L
        private const val LOCAL_SOCKET_RETRY_INTERVAL_MS: Long = 25L
        private const val CONTROL_UPLINK_JOIN_MS: Long = 150L
        private const val PROCESS_EXIT_WAIT_MS: Long = 250L
    }
}
