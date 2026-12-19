package com.synkro.server.feature.screen.shizuku

import com.synkro.server.feature.screen.scrcpy.ScrcpyAssetVerifier
import com.synkro.server.feature.screen.scrcpy.ScrcpyControlEncoder
import com.synkro.server.feature.screen.shizuku.ScrcpyBridgeProtocol.BridgeRequest
import com.synkro.server.feature.screen.shizuku.ScrcpyBridgeProtocol.BridgeResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.Inet4Address
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-JVM unit tests for the `UserService`-free Shizuku `IShizukuService.newProcess` +
 * `app_process` bridge (`ScrcpyBridgeProtocol`, `ScrcpyBridgeController`,
 * `SynkroScrcpyBridgeMain`, `ShizukuRemoteProcessConnector`, and
 * `FallbackScrcpyUserServiceConnector`).
 */
class ShizukuRemoteProcessBridgeTest {

    private class FakeChildProcess : Process() {
        private val alive = AtomicBoolean(true)
        private val exitLatch = CountDownLatch(1)
        val destroyed = AtomicBoolean(false)
        private val stdoutOut = PipedOutputStream()
        private val stdoutIn = PipedInputStream(stdoutOut, 4096)

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = stdoutIn
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun waitFor(): Int {
            exitLatch.await()
            return 0
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean =
            exitLatch.await(timeout, unit)

        override fun exitValue(): Int {
            if (alive.get()) throw IllegalThreadStateException("Process still alive")
            return 0
        }

        override fun isAlive(): Boolean = alive.get()

        override fun destroy() {
            destroyed.set(true)
            alive.set(false)
            runCatching { stdoutOut.close() }
            exitLatch.countDown()
        }

        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
    }

    private class InMemoryLocalBridgeSocket(
        private val failWritesAfterOpen: AtomicBoolean = AtomicBoolean(false),
    ) : LocalBridgeSocket {
        private val uplinkBuffer = ByteArrayOutputStream()
        private val uplinkLock = Any()
        private val closed = AtomicBoolean(false)

        val downlinkWriter = PipedOutputStream()
        private val downlinkReader = PipedInputStream(downlinkWriter, 8192)

        override val inputStream: InputStream = downlinkReader
        override val outputStream: OutputStream = object : OutputStream() {
            override fun write(b: Int) {
                if (closed.get() || failWritesAfterOpen.get()) throw IOException("Local socket broken")
                synchronized(uplinkLock) { uplinkBuffer.write(b) }
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (closed.get() || failWritesAfterOpen.get()) throw IOException("Local socket broken")
                synchronized(uplinkLock) { uplinkBuffer.write(b, off, len) }
            }
        }

        fun writtenBytes(): ByteArray = synchronized(uplinkLock) { uplinkBuffer.toByteArray() }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                runCatching { downlinkWriter.close() }
                runCatching { downlinkReader.close() }
            }
        }
    }

    private class InProcessBridgeSession(
        controller: ScrcpyBridgeController,
        preReadyStdoutNoise: String = "",
    ) : RemoteProcessSession {
        private val parentToChildOut = PipedOutputStream()
        private val parentToChildIn = PipedInputStream(parentToChildOut, 128 * 1024)
        private val childToParentOut = PipedOutputStream()
        private val childToParentIn = PipedInputStream(childToParentOut, 16 * 1024)
        private val stderrOut = PipedOutputStream()
        private val stderrIn = PipedInputStream(stderrOut, 4096)

        private val alive = AtomicBoolean(true)
        private val exitLatch = CountDownLatch(1)

        override val stdin: OutputStream = parentToChildOut
        override val stdout: InputStream = childToParentIn
        override val stderr: InputStream = stderrIn

        init {
            Thread({
                try {
                    if (preReadyStdoutNoise.isNotEmpty()) {
                        childToParentOut.write(preReadyStdoutNoise.toByteArray(StandardCharsets.UTF_8))
                        childToParentOut.flush()
                    }
                    SynkroScrcpyBridgeMain.runLoop(
                        input = parentToChildIn,
                        output = childToParentOut,
                        controller = controller,
                    )
                } finally {
                    alive.set(false)
                    runCatching { childToParentOut.close() }
                    runCatching { stderrOut.close() }
                    runCatching { parentToChildIn.close() }
                    exitLatch.countDown()
                }
            }, "test-in-process-bridge").apply {
                isDaemon = true
                start()
            }
        }

        override fun isAlive(): Boolean = alive.get()

        override fun waitForExit(timeoutMs: Long): Boolean =
            exitLatch.await(timeoutMs, TimeUnit.MILLISECONDS)

        override fun destroy() {
            runCatching { parentToChildOut.close() }
            runCatching { parentToChildIn.close() }
            exitLatch.await(500, TimeUnit.MILLISECONDS)
        }
    }

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    @Test
    fun bridgeProtocol_roundTripsAllRequestsAndResponses_andIgnoresStdoutNoise() {
        val jarBytes = ByteArray(90 * 1024) { (it and 0xFF).toByte() }
        val sha = ScrcpyAssetVerifier.sha256Hex(jarBytes)
        val vNonce = ByteArray(16) { (it + 1).toByte() }
        val cNonce = ByteArray(16) { (it + 17).toByte() }

        val requests = listOf(
            BridgeRequest.StartSession(
                reqId = 1,
                expectedSha256 = sha,
                scidHex = "1234abcd",
                videoBridgePort = 41001,
                videoNonce = vNonce,
                controlBridgePort = 41002,
                controlNonce = cNonce,
                scrcpyArgs = arrayOf("scid=1234abcd", "max_size=1280", "max_fps=60"),
                serverJarBytes = jarBytes,
            ),
            BridgeRequest.SetDisplayPower(reqId = 2, on = false),
            BridgeRequest.SetDisplayPower(reqId = 3, on = true),
            BridgeRequest.IsRunning(reqId = 4),
            BridgeRequest.StopSession(reqId = 5),
            BridgeRequest.Shutdown(reqId = 6),
        )

        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        for (req in requests) {
            ScrcpyBridgeProtocol.writeRequest(dos, req)
        }

        val dis = DataInputStream(ByteArrayInputStream(baos.toByteArray()))
        for (expected in requests) {
            val actual = ScrcpyBridgeProtocol.readRequest(dis)
            assertEquals(expected, actual)
        }
        assertNull(ScrcpyBridgeProtocol.readRequest(dis))

        // Bad magic must throw IOException
        val badMagic = DataInputStream(ByteArrayInputStream(byteArrayOf(0x00, 0x01, 0x02, 0x03)))
        try {
            ScrcpyBridgeProtocol.readRequest(badMagic)
            fail("Expected IOException for invalid magic")
        } catch (_: IOException) {
            // expected
        }

        // Validation failure in writeRequest must write ZERO bytes (no partial frame corruption)
        val invalidOut = ByteArrayOutputStream()
        try {
            ScrcpyBridgeProtocol.writeRequest(
                DataOutputStream(invalidOut),
                BridgeRequest.StartSession(
                    reqId = 99,
                    expectedSha256 = sha,
                    scidHex = "1234abcd",
                    videoBridgePort = 41001,
                    videoNonce = ByteArray(4), // invalid length
                    controlBridgePort = 41002,
                    controlNonce = cNonce,
                    scrcpyArgs = emptyArray(),
                    serverJarBytes = jarBytes,
                ),
            )
            fail("Expected IllegalArgumentException for invalid nonce length")
        } catch (_: IllegalArgumentException) {
            assertEquals("No partial frame bytes may be written on validation failure", 0, invalidOut.size())
        }

        val oversizedArgOut = ByteArrayOutputStream()
        try {
            ScrcpyBridgeProtocol.writeRequest(
                DataOutputStream(oversizedArgOut),
                BridgeRequest.StartSession(
                    reqId = 100,
                    expectedSha256 = sha,
                    scidHex = "1234abcd",
                    videoBridgePort = 41001,
                    videoNonce = vNonce,
                    controlBridgePort = 41002,
                    controlNonce = cNonce,
                    scrcpyArgs = arrayOf("x".repeat(ScrcpyBridgeProtocol.MAX_STRING_BYTES + 1)),
                    serverJarBytes = jarBytes,
                ),
            )
            fail("Expected IllegalArgumentException for oversized arg")
        } catch (_: IllegalArgumentException) {
            assertEquals("No partial frame bytes may be written on oversized arg", 0, oversizedArgOut.size())
        }

        // Response formatting/parsing + stray stdout noise filtering
        assertEquals(BridgeResponse.Ready, ScrcpyBridgeProtocol.parseResponseLine(ScrcpyBridgeProtocol.formatResponse(BridgeResponse.Ready)))
        assertEquals(BridgeResponse.Ok(42), ScrcpyBridgeProtocol.parseResponseLine(ScrcpyBridgeProtocol.formatResponse(BridgeResponse.Ok(42))))
        assertEquals(
            BridgeResponse.BoolResult(7, true),
            ScrcpyBridgeProtocol.parseResponseLine(ScrcpyBridgeProtocol.formatResponse(BridgeResponse.BoolResult(7, true))),
        )
        assertEquals(
            BridgeResponse.BoolResult(8, false),
            ScrcpyBridgeProtocol.parseResponseLine(ScrcpyBridgeProtocol.formatResponse(BridgeResponse.BoolResult(8, false))),
        )
        val errLine = ScrcpyBridgeProtocol.formatResponse(BridgeResponse.Error(9, "line1\nline2\rline3"))
        assertFalse(errLine.contains('\n'))
        assertFalse(errLine.contains('\r'))
        assertEquals(BridgeResponse.Error(9, "line1 line2 line3"), ScrcpyBridgeProtocol.parseResponseLine(errLine))
        assertNull(ScrcpyBridgeProtocol.parseResponseLine("Using generational CollectorTypeCMC GC."))
        assertNull(ScrcpyBridgeProtocol.parseResponseLine(""))
    }

    @Test
    fun buildBridgeLaunchCommand_usesPosixShExecWithClasspathAndNiceName() {
        val cmd = ShizukuRemoteProcessConnector.buildBridgeLaunchCommand(
            classpath = "/data/app/com.synkro.server/base.apk",
            niceName = "com.synkro.server:scrcpy",
            mainClassName = SynkroScrcpyBridgeMain::class.java.name,
        )
        assertEquals("/system/bin/sh", cmd[0])
        assertEquals("-c", cmd[1])
        assertTrue(cmd[2].contains("exec /system/bin/app_process"))
        assertTrue(cmd[2].contains("CLASSPATH=\"\$1\""))
        assertEquals("/data/app/com.synkro.server/base.apk", cmd[4])
        assertEquals("com.synkro.server:scrcpy", cmd[5])
        assertEquals(SynkroScrcpyBridgeMain::class.java.name, cmd[6])
    }

    @Test
    fun ipv4LoopbackAddress_bindsAndConnectsExplicitIpv4Loopback() {
        val loopback = ScrcpyBridgeController.ipv4LoopbackAddress()
        assertTrue("Expected Inet4Address, got ${loopback.javaClass.name}", loopback is Inet4Address)
        assertEquals("127.0.0.1", loopback.hostAddress)
        assertTrue(loopback.isLoopbackAddress)

        ServerSocket(0, 2, loopback).use { srv ->
            assertTrue(srv.inetAddress is Inet4Address)
            assertEquals("127.0.0.1", srv.inetAddress.hostAddress)
            val accepted = CountDownLatch(1)
            Thread {
                srv.accept().use { accepted.countDown() }
            }.apply { isDaemon = true; start() }
            Socket(loopback, srv.localPort).use { client ->
                assertTrue(client.inetAddress is Inet4Address)
                assertEquals("127.0.0.1", client.inetAddress.hostAddress)
                assertTrue(accepted.await(2, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun scrcpyBridgeController_verifiesSha256Atomically_reusesCache_andRejectsTampering() {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "synkro-jar-test-${System.nanoTime()}")
        tempDir.mkdirs()
        val targetPath = File(tempDir, "synkro_scrcpy_server_3.3.4.jar").absolutePath
        try {
            val controller = ScrcpyBridgeController(jarTargetPath = targetPath)
            val validBytes = "verified-scrcpy-jar-bytes".toByteArray(StandardCharsets.UTF_8)
            val validSha = ScrcpyAssetVerifier.sha256Hex(validBytes)
            val tamperedBytes = "tampered-scrcpy-jar-bytes".toByteArray(StandardCharsets.UTF_8)

            // Tampered JAR must be rejected before creating target file
            try {
                controller.ensureVerifiedServerJar(tamperedBytes, validSha)
                fail("Expected SecurityException on SHA-256 mismatch")
            } catch (_: SecurityException) {
                assertFalse(File(targetPath).exists())
            }

            // Valid JAR writes atomically and is readable
            val written = controller.ensureVerifiedServerJar(validBytes, validSha)
            assertTrue(written.isFile)
            assertArrayEquals(validBytes, written.readBytes())
            val firstMtime = written.lastModified()

            // Cache hit reuses existing verified file without rewriting
            val cached = controller.ensureVerifiedServerJar(validBytes, validSha)
            assertEquals(written.absolutePath, cached.absolutePath)
            assertEquals(firstMtime, cached.lastModified())
        } finally {
            File(targetPath).setWritable(true, true)
            File(targetPath).delete()
            File("$targetPath.tmp").delete()
            tempDir.delete()
        }
    }

    @Test
    fun remoteProcessBridge_endToEndOverPipes_handlesNoiseMultiGenAndDisplayPowerRestore() = runBlocking {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "synkro-e2e-test-${System.nanoTime()}")
        tempDir.mkdirs()
        val jarPath = File(tempDir, "scrcpy.jar").absolutePath

        val launchedProcs = mutableListOf<FakeChildProcess>()
        val controlSockets = mutableListOf<InMemoryLocalBridgeSocket>()
        val wakeupCount = AtomicInteger(0)
        val connectSeq = AtomicInteger(0)

        val controller = ScrcpyBridgeController(
            jarTargetPath = jarPath,
            processLauncher = { _, _ -> FakeChildProcess().also { launchedProcs.add(it) } },
            localSocketConnector = { _ ->
                val idx = connectSeq.getAndIncrement()
                val sock = InMemoryLocalBridgeSocket()
                // Odd indices (1, 3, ...) are the 2nd localabstract connection = control stream
                if (idx % 2 == 1) {
                    controlSockets.add(sock)
                }
                sock
            },
            wakeupFallbackRunner = { wakeupCount.incrementAndGet() },
        )

        val connector = ShizukuRemoteProcessConnector(
            processLauncher = RemoteProcessLauncher {
                InProcessBridgeSession(
                    controller = controller,
                    preReadyStdoutNoise = "ART diagnostic line without newline",
                )
            },
            readyTimeoutMs = 3_000L,
            startSessionTimeoutMs = 5_000L,
            controlCommandTimeoutMs = 2_000L,
        )

        val jarBytes = "mock-scrcpy-jar-v3.3.4".toByteArray(StandardCharsets.UTF_8)
        val sha = ScrcpyAssetVerifier.sha256Hex(jarBytes)

        val handle = connector.bind()
        try {
            // Generation 1
            val loopback = ScrcpyBridgeController.ipv4LoopbackAddress()
            ServerSocket(0, 2, loopback).use { vSrv ->
                ServerSocket(0, 2, loopback).use { cSrv ->
                    val vNonce = ByteArray(16) { (it + 3).toByte() }
                    val cNonce = ByteArray(16) { (it + 21).toByte() }
                    val acceptedNonces = Array(2) { ByteArray(16) }
                    val acceptLatch = CountDownLatch(2)
                    val releasePeersLatch = CountDownLatch(1)

                    Thread {
                        vSrv.accept().use { s ->
                            DataInputStream(s.inputStream).readFully(acceptedNonces[0])
                            acceptLatch.countDown()
                            releasePeersLatch.await(5, TimeUnit.SECONDS)
                        }
                    }.apply { isDaemon = true; start() }
                    Thread {
                        cSrv.accept().use { s ->
                            DataInputStream(s.inputStream).readFully(acceptedNonces[1])
                            acceptLatch.countDown()
                            releasePeersLatch.await(5, TimeUnit.SECONDS)
                        }
                    }.apply { isDaemon = true; start() }

                    try {
                        handle.startSession(
                            serverJarBytes = jarBytes,
                            expectedSha256 = sha,
                            scrcpyArgs = arrayOf("scid=00000001"),
                            scidHex = "00000001",
                            videoBridgePort = vSrv.localPort,
                            videoNonce = vNonce,
                            controlBridgePort = cSrv.localPort,
                            controlNonce = cNonce,
                        )

                        assertTrue(acceptLatch.await(2, TimeUnit.SECONDS))
                        assertArrayEquals(vNonce, acceptedNonces[0])
                        assertArrayEquals(cNonce, acceptedNonces[1])
                        assertTrue(handle.isRunning())

                        // Turn display off, then stopSession -> MUST write [0x0A, 0x01] directly to control socket!
                        handle.setDisplayPower(false)
                        handle.stopSession()

                        assertFalse(handle.isRunning())
                        assertTrue(launchedProcs[0].destroyed.get())
                        assertTrue(
                            "Expected SET_DISPLAY_POWER(on=true) on control socket before shutdown",
                            containsSubarray(
                                controlSockets[0].writtenBytes(),
                                ScrcpyControlEncoder.encodeSetDisplayPower(true),
                            ),
                        )
                        assertEquals(0, wakeupCount.get())
                    } finally {
                        releasePeersLatch.countDown()
                    }
                }
            }

            // Generation 2 on the SAME bridge process (dynamic PATCH reconfigure)
            ServerSocket(0, 2, loopback).use { vSrv ->
                ServerSocket(0, 2, loopback).use { cSrv ->
                    val vNonce = ByteArray(16) { (it + 40).toByte() }
                    val cNonce = ByteArray(16) { (it + 60).toByte() }
                    val acceptLatch = CountDownLatch(2)
                    val releasePeersLatch = CountDownLatch(1)

                    Thread {
                        vSrv.accept().use { s ->
                            DataInputStream(s.inputStream).readFully(ByteArray(16))
                            acceptLatch.countDown()
                            releasePeersLatch.await(5, TimeUnit.SECONDS)
                        }
                    }.apply { isDaemon = true; start() }
                    Thread {
                        cSrv.accept().use { s ->
                            DataInputStream(s.inputStream).readFully(ByteArray(16))
                            acceptLatch.countDown()
                            releasePeersLatch.await(5, TimeUnit.SECONDS)
                        }
                    }.apply { isDaemon = true; start() }

                    try {
                        handle.startSession(
                            serverJarBytes = jarBytes,
                            expectedSha256 = sha,
                            scrcpyArgs = arrayOf("scid=00000002", "max_fps=60"),
                            scidHex = "00000002",
                            videoBridgePort = vSrv.localPort,
                            videoNonce = vNonce,
                            controlBridgePort = cSrv.localPort,
                            controlNonce = cNonce,
                        )
                        assertTrue(acceptLatch.await(2, TimeUnit.SECONDS))
                        assertTrue(handle.isRunning())
                        assertEquals(2, launchedProcs.size)
                    } finally {
                        releasePeersLatch.countDown()
                    }
                }
            }
        } finally {
            handle.unbind()
            File(jarPath).setWritable(true, true)
            File(jarPath).delete()
            tempDir.delete()
        }

        assertTrue(launchedProcs.all { it.destroyed.get() })
    }

    @Test
    fun remoteProcessBridge_stdinEofSimulatingAppCrash_triggersWakeupFallbackAndKillsChild() = runBlocking {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "synkro-eof-test-${System.nanoTime()}")
        tempDir.mkdirs()
        val jarPath = File(tempDir, "scrcpy.jar").absolutePath

        val childProc = FakeChildProcess()
        val breakControlWrites = AtomicBoolean(false)
        val wakeupLatch = CountDownLatch(1)
        val connectSeq = AtomicInteger(0)

        val controller = ScrcpyBridgeController(
            jarTargetPath = jarPath,
            processLauncher = { _, _ -> childProc },
            localSocketConnector = { _ ->
                val idx = connectSeq.getAndIncrement()
                if (idx % 2 == 1) InMemoryLocalBridgeSocket(breakControlWrites) else InMemoryLocalBridgeSocket()
            },
            wakeupFallbackRunner = { wakeupLatch.countDown() },
        )

        lateinit var session: InProcessBridgeSession
        val connector = ShizukuRemoteProcessConnector(
            processLauncher = RemoteProcessLauncher { InProcessBridgeSession(controller).also { session = it } },
            readyTimeoutMs = 3_000L,
        )

        val jarBytes = "eof-test-jar".toByteArray(StandardCharsets.UTF_8)
        val sha = ScrcpyAssetVerifier.sha256Hex(jarBytes)

        val handle = connector.bind()
        try {
            val loopback = ScrcpyBridgeController.ipv4LoopbackAddress()
            ServerSocket(0, 2, loopback).use { vSrv ->
                ServerSocket(0, 2, loopback).use { cSrv ->
                    val vNonce = ByteArray(16) { 1 }
                    val cNonce = ByteArray(16) { 2 }
                    val acceptLatch = CountDownLatch(2)
                    val releasePeersLatch = CountDownLatch(1)
                    Thread {
                        vSrv.accept().use { s ->
                            DataInputStream(s.inputStream).readFully(ByteArray(16))
                            acceptLatch.countDown()
                            releasePeersLatch.await(5, TimeUnit.SECONDS)
                        }
                    }.apply { isDaemon = true; start() }
                    Thread {
                        cSrv.accept().use { s ->
                            DataInputStream(s.inputStream).readFully(ByteArray(16))
                            acceptLatch.countDown()
                            releasePeersLatch.await(5, TimeUnit.SECONDS)
                        }
                    }.apply { isDaemon = true; start() }

                    try {
                        handle.startSession(
                            serverJarBytes = jarBytes,
                            expectedSha256 = sha,
                            scrcpyArgs = arrayOf("scid=00000009"),
                            scidHex = "00000009",
                            videoBridgePort = vSrv.localPort,
                            videoNonce = vNonce,
                            controlBridgePort = cSrv.localPort,
                            controlNonce = cNonce,
                        )
                        assertTrue(acceptLatch.await(2, TimeUnit.SECONDS))

                        // Screen turned off, then control local socket breaks, and even if setDisplayPower(true)
                        // was attempted while TCP looked open, stdin EOF MUST STILL fire KEYCODE_WAKEUP fallback!
                        handle.setDisplayPower(false)
                        breakControlWrites.set(true)
                        handle.setDisplayPower(true)

                        // Simulate sudden Synkro app SIGKILL by closing stdin directly without OP_SHUTDOWN
                        session.stdin.close()

                        assertTrue("Bridge should exit promptly on stdin EOF", session.waitForExit(2_000L))
                        assertTrue("KEYCODE_WAKEUP fallback must run when control socket is broken", wakeupLatch.await(2, TimeUnit.SECONDS))
                        assertTrue("Child scrcpy process must be killed on stdin EOF", childProc.destroyed.get())
                    } finally {
                        releasePeersLatch.countDown()
                    }
                }
            }
        } finally {
            handle.unbind()
            File(jarPath).setWritable(true, true)
            File(jarPath).delete()
            tempDir.delete()
        }
    }

    @Test
    fun remoteProcessBridge_earlyCrashBeforeReady_failsFastWithStderrDiagnostics() = runBlocking {
        val connector = ShizukuRemoteProcessConnector(
            processLauncher = RemoteProcessLauncher {
                object : RemoteProcessSession {
                    override val stdin: OutputStream = ByteArrayOutputStream()
                    override val stdout: InputStream = ByteArrayInputStream(ByteArray(0))
                    override val stderr: InputStream = ByteArrayInputStream(
                        "java.lang.UnsatisfiedLinkError: synthetic boom\n".toByteArray(StandardCharsets.UTF_8),
                    )
                    override fun isAlive(): Boolean = false
                    override fun waitForExit(timeoutMs: Long): Boolean = true
                    override fun destroy() = Unit
                }
            },
            readyTimeoutMs = 8_000L,
        )

        val startMs = System.currentTimeMillis()
        try {
            connector.bind()
            fail("Expected IOException on early crash")
        } catch (ex: IOException) {
            val elapsedMs = System.currentTimeMillis() - startMs
            assertTrue("Expected fast failure (<2s), took ${elapsedMs}ms", elapsedMs < 2_000L)
            val msg = ex.message ?: ""
            assertTrue("Expected stderr diagnostics in error message, got: $msg", msg.contains("synthetic boom"))
            val stderrTagCount = msg.split("[stderr:").size - 1
            assertEquals("stderr suffix must not be duplicated in: $msg", 1, stderrTagCount)
        }
    }

    @Test
    fun remoteProcessBridge_coroutineCancellationDuringBind_cancelsPromptlyAndDoesNotTriggerFallback() = runBlocking {
        val destroyed = AtomicBoolean(false)
        val fallbackCalled = AtomicBoolean(false)
        val stdoutPipeOut = PipedOutputStream()
        val stdoutPipeIn = PipedInputStream(stdoutPipeOut, 4096)
        val stderrPipeOut = PipedOutputStream()
        val stderrPipeIn = PipedInputStream(stderrPipeOut, 4096)
        val exitLatch = CountDownLatch(1)

        val primary = ShizukuRemoteProcessConnector(
            processLauncher = RemoteProcessLauncher {
                object : RemoteProcessSession {
                    override val stdin: OutputStream = ByteArrayOutputStream()
                    override val stdout: InputStream = stdoutPipeIn
                    override val stderr: InputStream = stderrPipeIn
                    override fun isAlive(): Boolean = exitLatch.count > 0
                    override fun waitForExit(timeoutMs: Long): Boolean =
                        exitLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
                    override fun destroy() {
                        destroyed.set(true)
                        runCatching { stdoutPipeOut.close() }
                        runCatching { stderrPipeOut.close() }
                        exitLatch.countDown()
                    }
                }
            },
            readyTimeoutMs = 8_000L,
        )
        val connector = FallbackScrcpyUserServiceConnector(
            primary = primary,
            fallback = ScrcpyUserServiceConnector {
                fallbackCalled.set(true)
                throw AssertionError("Fallback must not be called on coroutine cancellation")
            },
            isBinderAlive = { true },
        )

        val bindJob = async(Dispatchers.IO) { connector.bind() }
        delay(80)
        val t0 = System.currentTimeMillis()
        bindJob.cancel()
        try {
            bindJob.await()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }
        val elapsedMs = System.currentTimeMillis() - t0
        assertTrue("Cancellation must return promptly (<1500ms), took ${elapsedMs}ms", elapsedMs < 1_500L)
        assertTrue("Remote process must be destroyed on bind cancellation", destroyed.get())
        assertFalse("Fallback must not run when bind is cancelled", fallbackCalled.get())
    }

    @Test
    fun remoteProcessBridge_concurrentStopSession_interruptsInFlightStartSessionWithoutDeadlock() = runBlocking {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "synkro-cancel-test-${System.nanoTime()}")
        tempDir.mkdirs()
        val jarPath = File(tempDir, "scrcpy.jar").absolutePath

        val childProc = FakeChildProcess()
        val connectAttempted = CountDownLatch(1)
        val controller = ScrcpyBridgeController(
            jarTargetPath = jarPath,
            processLauncher = { _, _ -> childProc },
            localSocketConnector = { _ ->
                connectAttempted.countDown()
                throw IOException("socket not ready yet")
            },
            localSocketConnectTimeoutMs = 5_000L,
            localSocketRetryIntervalMs = 20L,
        )

        val connector = ShizukuRemoteProcessConnector(
            processLauncher = RemoteProcessLauncher { InProcessBridgeSession(controller) },
            readyTimeoutMs = 3_000L,
            startSessionTimeoutMs = 5_000L,
            controlCommandTimeoutMs = 2_000L,
        )

        val jarBytes = "cancel-test-jar".toByteArray(StandardCharsets.UTF_8)
        val sha = ScrcpyAssetVerifier.sha256Hex(jarBytes)

        val handle = connector.bind()
        try {
            val startResultLatch = CountDownLatch(1)
            val startError = arrayOfNulls<Throwable>(1)
            Thread {
                try {
                    handle.startSession(
                        serverJarBytes = jarBytes,
                        expectedSha256 = sha,
                        scrcpyArgs = arrayOf("scid=00000010"),
                        scidHex = "00000010",
                        videoBridgePort = 12345,
                        videoNonce = ByteArray(16) { 5 },
                        controlBridgePort = 12346,
                        controlNonce = ByteArray(16) { 6 },
                    )
                } catch (ex: Throwable) {
                    startError[0] = ex
                } finally {
                    startResultLatch.countDown()
                }
            }.apply { isDaemon = true; start() }

            assertTrue(connectAttempted.await(2, TimeUnit.SECONDS))
            val t0 = System.currentTimeMillis()
            handle.stopSession()
            assertTrue("In-flight startSession must abort promptly", startResultLatch.await(2, TimeUnit.SECONDS))
            val elapsedMs = System.currentTimeMillis() - t0
            assertTrue("Expected fast cancellation (<1500ms), took ${elapsedMs}ms", elapsedMs < 1_500L)
            assertTrue(startError[0] is IOException)
            assertTrue(childProc.destroyed.get())
        } finally {
            handle.unbind()
            File(jarPath).setWritable(true, true)
            File(jarPath).delete()
            tempDir.delete()
        }
    }

    @Test
    fun fallbackConnector_prefersPrimary_fallsBackOnlyWhenBinderAlive_andReportsBothErrors() = runBlocking {
        val dummyHandle = object : ScrcpyUserServiceHandle {
            override fun startSession(
                serverJarBytes: ByteArray,
                expectedSha256: String,
                scrcpyArgs: Array<String>,
                scidHex: String,
                videoBridgePort: Int,
                videoNonce: ByteArray,
                controlBridgePort: Int,
                controlNonce: ByteArray,
            ) = Unit
            override fun setDisplayPower(on: Boolean) = Unit
            override fun stopSession() = Unit
            override fun isRunning(): Boolean = false
            override fun unbind() = Unit
        }

        // 1. Primary succeeds -> fallback is never invoked
        val fallbackCalled1 = AtomicBoolean(false)
        val c1 = FallbackScrcpyUserServiceConnector(
            primary = ScrcpyUserServiceConnector { dummyHandle },
            fallback = ScrcpyUserServiceConnector { fallbackCalled1.set(true); dummyHandle },
            isBinderAlive = { true },
        )
        assertEquals(dummyHandle, c1.bind())
        assertFalse(fallbackCalled1.get())

        // 2. Primary fails & binder alive -> fallback succeeds
        val fallbackCalled2 = AtomicBoolean(false)
        val c2 = FallbackScrcpyUserServiceConnector(
            primary = ScrcpyUserServiceConnector { throw IOException("newProcess denied") },
            fallback = ScrcpyUserServiceConnector { fallbackCalled2.set(true); dummyHandle },
            isBinderAlive = { true },
        )
        assertEquals(dummyHandle, c2.bind())
        assertTrue(fallbackCalled2.get())

        // 3. Primary fails & binder dead -> fails immediately without invoking fallback
        val fallbackCalled3 = AtomicBoolean(false)
        val c3 = FallbackScrcpyUserServiceConnector(
            primary = ScrcpyUserServiceConnector { throw IOException("binder null") },
            fallback = ScrcpyUserServiceConnector { fallbackCalled3.set(true); dummyHandle },
            isBinderAlive = { false },
        )
        try {
            c3.bind()
            fail("Expected IOException when binder is dead")
        } catch (ex: IOException) {
            assertFalse(fallbackCalled3.get())
            assertTrue(ex.message?.contains("no longer alive") == true)
        }

        // 4. Both fail -> error surfaces both causes
        val c4 = FallbackScrcpyUserServiceConnector(
            primary = ScrcpyUserServiceConnector { throw IOException("primary-boom") },
            fallback = ScrcpyUserServiceConnector { throw IOException("fallback-timeout") },
            isBinderAlive = { true },
        )
        try {
            c4.bind()
            fail("Expected IOException when both connectors fail")
        } catch (ex: IOException) {
            assertTrue(ex.message?.contains("primary-boom") == true)
            assertTrue(ex.message?.contains("fallback-timeout") == true)
            assertEquals(1, ex.suppressed.size)
        }
    }
}
