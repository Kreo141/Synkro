package com.synkro.server.feature.screen.shizuku

import com.synkro.server.core.privileges.ShizukuState
import com.synkro.server.core.privileges.ShizukuStateManager
import com.synkro.server.core.server.contract.CreateStreamSessionRequest
import com.synkro.server.core.server.contract.PatchStreamSessionRequest
import com.synkro.server.core.server.stream.SbspMessage
import com.synkro.server.core.server.stream.SbspProtocol
import com.synkro.server.core.server.stream.StreamBackendCallbacks
import com.synkro.server.core.server.stream.StreamFrameSink
import com.synkro.server.feature.screen.scrcpy.ScrcpyAssetVerifier
import com.synkro.server.feature.screen.scrcpy.ScrcpyControlEncoder
import com.synkro.server.feature.screen.scrcpy.ScrcpyJarLoader
import com.synkro.server.feature.screen.scrcpy.ScrcpyVideoStreamParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Unit tests for ShizukuScrcpyAdapter (Tasks S-08 & S-09):
 * - Physical screen-off toggle without restart & guaranteed power restoration on stop/crash
 * - Bi-directional clipboard sync gated by OwnerMasterSwitches.clipboardSync
 * - Dynamic PATCH encoder reconfiguration restarting scrcpy child seamlessly
 * - Shizuku binder death propagating SBSP ERR_SHIZUKU_DIED
 * - Unauthorized loopback peer rejection on nonce mismatch
 */
class ShizukuScrcpyAdapterTest {

    private class FakeShizukuManager(
        initial: ShizukuState = ShizukuState(binderActive = true, authorized = true, version = 13, uid = 2000),
    ) : ShizukuStateManager {
        private val _state = MutableStateFlow(initial)
        override val state: StateFlow<ShizukuState> = _state.asStateFlow()
        override fun startMonitoring() = Unit
        override fun stopMonitoring() = Unit
        override fun refresh(): ShizukuState = _state.value
        override fun requestPermission(requestCode: Int): Boolean = true
        fun emit(next: ShizukuState) {
            _state.value = next
        }
    }

    private class RecordingSink : StreamFrameSink {
        val configs = CopyOnWriteArrayList<SbspMessage.VideoConfig>()
        val frames = CopyOnWriteArrayList<SbspMessage.VideoFrame>()
        val displayStates = CopyOnWriteArrayList<SbspMessage.DisplayState>()
        val clipboards = CopyOnWriteArrayList<SbspMessage.ClipboardEvent>()
        val errors = CopyOnWriteArrayList<Pair<Int, String>>()

        override suspend fun sendVideoConfig(config: SbspMessage.VideoConfig) {
            configs.add(config)
        }

        override suspend fun sendVideoFrame(frame: SbspMessage.VideoFrame) {
            frames.add(frame)
        }

        override suspend fun sendDisplayState(state: SbspMessage.DisplayState) {
            displayStates.add(state)
        }

        override suspend fun sendClipboardEvent(event: SbspMessage.ClipboardEvent) {
            clipboards.add(event)
        }

        override suspend fun sendStreamErrorAndClose(errorCode: Int, reason: String) {
            errors.add(errorCode to reason)
        }
    }

    private class RecordingCallbacks : StreamBackendCallbacks {
        val fatalErrors = CopyOnWriteArrayList<Pair<Int, String>>()
        override suspend fun onConsentApproved(sessionId: String, width: Int, height: Int, rotation: Int) = Unit
        override suspend fun onConsentDenied(sessionId: String, reason: String) = Unit
        override suspend fun onFatalError(sessionId: String, sbspErrorCode: Int, reason: String) {
            fatalErrors.add(sbspErrorCode to reason)
        }
    }

    /**
     * Simulates SynkroScrcpyUserService over real loopback TCP sockets so ShizukuScrcpyAdapter's
     * nonce verification, video/control parsing, dynamic PATCH restart, and screen-off restoration
     * are exercised end-to-end on JVM.
     */
    private class FakeUserServiceHandle(
        private val injectRoguePeerFirst: Boolean = false,
    ) : ScrcpyUserServiceHandle {
        val startCount = AtomicInteger(0)
        val lastArgs = CopyOnWriteArrayList<List<String>>()
        val displayPowerCalls = CopyOnWriteArrayList<Boolean>()
        val receivedControlBytes = ByteArrayOutputStream()
        private val controlLock = Any()

        @Volatile private var currentVideoSock: Socket? = null
        @Volatile private var currentControlSock: Socket? = null
        @Volatile private var running = false
        val unbound = AtomicBoolean(false)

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
            val gen = startCount.incrementAndGet()
            lastArgs.add(scrcpyArgs.toList())
            running = true

            val loopback = ScrcpyBridgeController.ipv4LoopbackAddress()
            if (injectRoguePeerFirst && gen == 1) {
                // Connect an unauthorized loopback client with a wrong nonce; adapter must reject it.
                runCatching {
                    Socket(loopback, videoBridgePort).use { rogue ->
                        rogue.outputStream.write(ByteArray(16) { 0x55 })
                        rogue.outputStream.flush()
                    }
                }
            }

            val vSock = Socket(loopback, videoBridgePort).apply {
                tcpNoDelay = true
                outputStream.write(videoNonce)
                outputStream.write(buildInitialVideoPayload(width = 720, height = 1600))
                outputStream.flush()
            }
            val cSock = Socket(loopback, controlBridgePort).apply {
                tcpNoDelay = true
                outputStream.write(controlNonce)
                outputStream.flush()
            }
            currentVideoSock = vSock
            currentControlSock = cSock

            // Read all uplink control bytes sent by ShizukuScrcpyAdapter
            Thread({
                val buf = ByteArray(4096)
                runCatching {
                    while (true) {
                        val n = cSock.inputStream.read(buf)
                        if (n < 0) break
                        synchronized(controlLock) {
                            receivedControlBytes.write(buf, 0, n)
                        }
                    }
                }
            }, "fake-ctrl-reader-$gen").apply {
                isDaemon = true
                start()
            }
        }

        fun sendDeviceClipboard(text: String) {
            val sock = currentControlSock ?: error("Control socket not open")
            val utf8 = text.toByteArray(StandardCharsets.UTF_8)
            val frame = ByteBuffer.allocate(5 + utf8.size).order(ByteOrder.BIG_ENDIAN)
                .put(0x00.toByte())
                .putInt(utf8.size)
                .put(utf8)
                .array()
            sock.outputStream.write(frame)
            sock.outputStream.flush()
        }

        fun controlBytesSnapshot(): ByteArray = synchronized(controlLock) {
            receivedControlBytes.toByteArray()
        }

        override fun setDisplayPower(on: Boolean) {
            displayPowerCalls.add(on)
        }

        override fun stopSession() {
            running = false
            // Give the daemon reader thread a brief window to drain any just-flushed
            // SET_DISPLAY_POWER(on=true) bytes before tearing down the mock loopback socket.
            runCatching { Thread.sleep(30) }
            runCatching { currentVideoSock?.close() }
            runCatching { currentControlSock?.close() }
        }

        override fun isRunning(): Boolean = running

        override fun unbind() {
            unbound.set(true)
            stopSession()
        }

        private fun buildInitialVideoPayload(width: Int, height: Int): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(0x00) // dummy byte
            val name = ByteArray(64)
            "Synkro Test Phone".toByteArray(StandardCharsets.UTF_8).copyInto(name)
            out.write(name)
            out.write(
                ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
                    .putInt(ScrcpyVideoStreamParser.SCRCPY_CODEC_H264)
                    .putInt(width)
                    .putInt(height)
                    .array(),
            )
            // Config SPS (720x1600)
            val sps = byteArrayOf(
                0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xC0.toByte(), 0x29,
                0xDA.toByte(), 0x02, 0xD0.toByte(), 0x32, 0x64,
            )
            out.write(
                ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
                    .putLong(ScrcpyVideoStreamParser.FLAG_CONFIG)
                    .putInt(sps.size)
                    .array(),
            )
            out.write(sps)
            // Keyframe IDR
            val idr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte())
            out.write(
                ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
                    .putLong(ScrcpyVideoStreamParser.FLAG_KEY_FRAME or 1000L)
                    .putInt(idr.size)
                    .array(),
            )
            out.write(idr)
            return out.toByteArray()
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

    private suspend fun awaitCondition(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(15)
            }
        }
    }

    private fun newAdapter(
        fakeService: FakeUserServiceHandle,
        shizuku: FakeShizukuManager = FakeShizukuManager(),
        clipboardEnabled: AtomicBoolean = AtomicBoolean(true),
        resetVideoCooldownMs: Long = ShizukuScrcpyAdapter.DEFAULT_RESET_VIDEO_COOLDOWN_MS,
        clockMillis: () -> Long = { System.currentTimeMillis() },
    ): ShizukuScrcpyAdapter {
        val sampleJar = "mock-scrcpy-jar".toByteArray(StandardCharsets.UTF_8)
        val sampleSha = ScrcpyAssetVerifier.sha256Hex(sampleJar)
        return ShizukuScrcpyAdapter(
            jarLoader = ScrcpyJarLoader { ScrcpyAssetVerifier.verifyBytes(sampleJar, sampleSha) },
            userServiceConnector = ScrcpyUserServiceConnector { fakeService },
            shizukuStateManager = shizuku,
            displayMetricsProvider = DisplayMetricsProvider { DisplayGeometry(1080, 2400, 0) },
            clipboardSyncEnabled = { clipboardEnabled.get() },
            expectedSha256 = sampleSha,
            bridgeAcceptTimeoutMs = 4_000,
            resetVideoCooldownMs = resetVideoCooldownMs,
            clockMillis = clockMillis,
        )
    }

    @Test
    fun screenOffToggle_sendsDisplayPowerWithoutRestart_andStopAlwaysRestoresPower() = runBlocking {
        val fakeService = FakeUserServiceHandle(injectRoguePeerFirst = true)
        val adapter = newAdapter(fakeService)
        val sink = RecordingSink()
        val callbacks = RecordingCallbacks()

        adapter.prepareSession("str_01", CreateStreamSessionRequest(turnScreenOff = false), callbacks)
        val captureJob = launch(Dispatchers.IO) {
            adapter.startCapture("str_01", sink)
        }

        awaitCondition { sink.configs.size >= 1 && sink.frames.size >= 1 }
        assertEquals(1, fakeService.startCount.get())

        // Toggle screen OFF via PATCH -> NO encoder restart, sends [0x0A, 0x00] + DISPLAY_STATE(screenOn=false)
        val patched = adapter.reconfigure("str_01", PatchStreamSessionRequest(turnScreenOff = true))
        assertTrue(patched.turnScreenOff)
        assertEquals(1, fakeService.startCount.get())
        awaitCondition {
            containsSubarray(fakeService.controlBytesSnapshot(), ScrcpyControlEncoder.encodeSetDisplayPower(false))
        }
        assertTrue(sink.displayStates.any { !it.screenOn })

        // Stop session -> MUST restore display power ([0x0A, 0x01] + userService.setDisplayPower(true))
        adapter.stopSession("str_01")
        captureJob.join()

        assertTrue(
            containsSubarray(fakeService.controlBytesSnapshot(), ScrcpyControlEncoder.encodeSetDisplayPower(true)),
        )
        assertEquals(true, fakeService.displayPowerCalls.lastOrNull())
        assertTrue(fakeService.unbound.get())
    }

    @Test
    fun clipboardSync_isGatedByOwnerMasterSwitchInBothDirections() = runBlocking {
        val fakeService = FakeUserServiceHandle()
        val clipEnabled = AtomicBoolean(true)
        val adapter = newAdapter(fakeService, clipboardEnabled = clipEnabled)
        val sink = RecordingSink()
        val callbacks = RecordingCallbacks()

        adapter.prepareSession("str_02", CreateStreamSessionRequest(), callbacks)
        val captureJob = launch(Dispatchers.IO) {
            adapter.startCapture("str_02", sink)
        }
        awaitCondition { sink.configs.size >= 1 }

        // Enabled: uplink SET_CLIPBOARD succeeds and downlink TYPE_CLIPBOARD emits ClipboardEvent
        assertTrue(adapter.inputCapabilities and SbspProtocol.CAP_CLIPBOARD != 0)
        assertTrue(adapter.supportedFlags and SbspProtocol.FEATURE_CLIPBOARD != 0)
        val ackOk = adapter.injectInput(
            "str_02",
            SbspMessage.SetClipboard(pasteImmediately = false, sequence = 1L, text = "from-desktop"),
        )
        assertEquals(SbspProtocol.INPUT_ACK_OK, ackOk)
        fakeService.sendDeviceClipboard("from-android-1")
        awaitCondition { sink.clipboards.any { it.text == "from-android-1" } }

        // Disabled by owner: uplink returns INPUT_ACK_INPUT_DISABLED and downlink is dropped
        clipEnabled.set(false)
        assertEquals(0, adapter.inputCapabilities and SbspProtocol.CAP_CLIPBOARD)
        assertEquals(0, adapter.supportedFlags and SbspProtocol.FEATURE_CLIPBOARD)
        val ackDisabled = adapter.injectInput(
            "str_02",
            SbspMessage.SetClipboard(pasteImmediately = true, sequence = 2L, text = "blocked"),
        )
        assertEquals(SbspProtocol.INPUT_ACK_INPUT_DISABLED, ackDisabled)
        fakeService.sendDeviceClipboard("blocked-from-android")
        delay(120)
        assertFalse(sink.clipboards.any { it.text == "blocked-from-android" })

        adapter.stopSession("str_02")
        captureJob.join()
    }

    @Test
    fun dynamicPatchEncoderChange_restartsScrcpyChildAndEmitsSecondVideoConfig() = runBlocking {
        val fakeService = FakeUserServiceHandle()
        val adapter = newAdapter(fakeService)
        val sink = RecordingSink()
        val callbacks = RecordingCallbacks()

        adapter.prepareSession("str_03", CreateStreamSessionRequest(maxDimension = 1280, maxFps = 30), callbacks)
        val captureJob = launch(Dispatchers.IO) {
            adapter.startCapture("str_03", sink)
        }
        awaitCondition { sink.configs.size >= 1 }
        assertEquals(1, fakeService.startCount.get())

        val reconf = adapter.reconfigure(
            "str_03",
            PatchStreamSessionRequest(maxDimension = 720, maxFps = 60, bitrateBps = 6_000_000),
        )
        assertEquals(60, reconf.maxFps)
        assertEquals(6_000_000, reconf.bitrateBps)

        awaitCondition { fakeService.startCount.get() >= 2 && sink.configs.size >= 2 }
        val secondArgs = fakeService.lastArgs[1]
        assertTrue("max_size=720" in secondArgs)
        assertTrue("max_fps=60" in secondArgs)
        assertTrue("video_bit_rate=6000000" in secondArgs)

        // REQUEST_KEYFRAME writes 0x11 RESET_VIDEO
        adapter.requestKeyframe("str_03")
        awaitCondition {
            containsSubarray(fakeService.controlBytesSnapshot(), ScrcpyControlEncoder.encodeResetVideo())
        }

        adapter.stopSession("str_03")
        captureJob.join()
    }

    @Test
    fun shizukuBinderDeathMidStream_propagatesErrShizukuDiedAndRestoresPower() = runBlocking {
        val fakeService = FakeUserServiceHandle()
        val shizuku = FakeShizukuManager()
        val adapter = newAdapter(fakeService, shizuku = shizuku)
        val sink = RecordingSink()
        val callbacks = RecordingCallbacks()

        adapter.prepareSession("str_04", CreateStreamSessionRequest(turnScreenOff = true), callbacks)
        val captureJob = launch(Dispatchers.IO) {
            adapter.startCapture("str_04", sink)
        }
        awaitCondition { sink.configs.size >= 1 }

        // Simulate Shizuku binder dying mid-stream
        shizuku.emit(ShizukuState(binderActive = false, authorized = false))

        awaitCondition { callbacks.fatalErrors.isNotEmpty() }
        captureJob.join()

        assertEquals(SbspProtocol.ERR_SHIZUKU_DIED, callbacks.fatalErrors.first().first)
        assertEquals(true, fakeService.displayPowerCalls.lastOrNull())
    }

    @Test
    fun requestKeyframe_enforcesCooldownToPreventResetVideoTeardownStorm() = runBlocking {
        val fakeService = FakeUserServiceHandle()
        val nowMs = AtomicLong(10_000L)
        val adapter = newAdapter(
            fakeService = fakeService,
            resetVideoCooldownMs = 5_000L,
            clockMillis = { nowMs.get() },
        )
        val sink = RecordingSink()
        val callbacks = RecordingCallbacks()

        adapter.prepareSession("str_05", CreateStreamSessionRequest(), callbacks)
        val captureJob = launch(Dispatchers.IO) {
            adapter.startCapture("str_05", sink)
        }
        awaitCondition { sink.configs.size >= 1 }

        // First request succeeds and emits a single 0x11 RESET_VIDEO byte
        adapter.requestKeyframe("str_05")
        awaitCondition {
            fakeService.controlBytesSnapshot().count { it == ScrcpyControlEncoder.TYPE_RESET_VIDEO } == 1
        }

        // Rapid burst within 5s cooldown must be suppressed (prevents VirtualDisplay teardown storm)
        nowMs.addAndGet(500L)
        adapter.requestKeyframe("str_05")
        nowMs.addAndGet(4_000L) // +4.5s total (< 5s)
        adapter.requestKeyframe("str_05")
        delay(80)
        assertEquals(
            1,
            fakeService.controlBytesSnapshot().count { it == ScrcpyControlEncoder.TYPE_RESET_VIDEO },
        )

        // After >= 5s cooldown elapses, a subsequent explicit recovery request is permitted
        nowMs.addAndGet(600L) // +5.1s total
        adapter.requestKeyframe("str_05")
        awaitCondition {
            fakeService.controlBytesSnapshot().count { it == ScrcpyControlEncoder.TYPE_RESET_VIDEO } == 2
        }

        adapter.stopSession("str_05")
        captureJob.join()
    }
}
