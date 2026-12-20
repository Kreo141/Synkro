package com.synkro.server.feature.screen.shizuku

import android.util.Log
import com.synkro.server.core.privileges.ShizukuStateManager
import com.synkro.server.core.server.contract.CreateStreamSessionRequest
import com.synkro.server.core.server.contract.PatchStreamSessionRequest
import com.synkro.server.core.server.contract.StreamBackendMode
import com.synkro.server.core.server.contract.StreamCodec
import com.synkro.server.core.server.contract.StreamSessionState
import com.synkro.server.core.server.stream.PreparedStreamBackend
import com.synkro.server.core.server.stream.ReconfiguredStreamParams
import com.synkro.server.core.server.stream.SbspMessage
import com.synkro.server.core.server.stream.SbspProtocol
import com.synkro.server.core.server.stream.StreamBackendAdapter
import com.synkro.server.core.server.stream.StreamBackendCallbacks
import com.synkro.server.core.server.stream.StreamFrameSink
import com.synkro.server.feature.screen.scrcpy.ScrcpyAssetVerifier
import com.synkro.server.feature.screen.scrcpy.ScrcpyControlEncoder
import com.synkro.server.feature.screen.scrcpy.ScrcpyDeviceMessage
import com.synkro.server.feature.screen.scrcpy.ScrcpyDeviceMessageParser
import com.synkro.server.feature.screen.scrcpy.ScrcpyJarLoader
import com.synkro.server.feature.screen.scrcpy.ScrcpyVideoPacket
import com.synkro.server.feature.screen.scrcpy.ScrcpyVideoStreamParser
import com.synkro.server.feature.screen.scrcpy.VideoSpsDimensionParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Primary Shizuku-privileged screen capture & input adapter powered by pinned `scrcpy-server`
 * v3.3.4 via SELinux-safe Shizuku `UserService` + nonce-authenticated loopback TCP bridges
 * (Tasks S-08 & S-09).
 */
class ShizukuScrcpyAdapter(
    private val jarLoader: ScrcpyJarLoader,
    private val userServiceConnector: ScrcpyUserServiceConnector,
    private val shizukuStateManager: ShizukuStateManager,
    private val displayMetricsProvider: DisplayMetricsProvider,
    private val clipboardSyncEnabled: () -> Boolean,
    private val expectedSha256: String = ScrcpyAssetVerifier.SCRCPY_EXPECTED_SHA256,
    private val bridgeAcceptTimeoutMs: Int = DEFAULT_BRIDGE_ACCEPT_TIMEOUT_MS,
    private val resetVideoCooldownMs: Long = DEFAULT_RESET_VIDEO_COOLDOWN_MS,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) : StreamBackendAdapter {

    override val mode: StreamBackendMode = StreamBackendMode.SHIZUKU_SCRCPY
    override val supportedFlags: Int
        get() = SbspProtocol.FEATURE_H265 or SbspProtocol.FEATURE_AV1 or
            (if (clipboardSyncEnabled()) SbspProtocol.FEATURE_CLIPBOARD else 0)
    override val inputCapabilities: Int
        get() = if (clipboardSyncEnabled()) SbspProtocol.CAP_ALL_SHIZUKU
            else SbspProtocol.CAP_ALL_SHIZUKU and SbspProtocol.CAP_CLIPBOARD.inv()

    private val random = SecureRandom()
    private val controlWriteLock = Any()
    private val stopped = AtomicBoolean(false)
    private val fatalReported = AtomicBoolean(false)
    private val reconfigureGeneration = AtomicInteger(0)
    private val clipboardSeq = AtomicLong(0L)
    private val lastResetVideoMs = AtomicLong(NEVER_RESET_MS)

    @Volatile private var activeSessionId: String? = null
    @Volatile private var callbacks: StreamBackendCallbacks? = null
    @Volatile private var verifiedJarBytes: ByteArray? = null
    @Volatile private var activeSink: StreamFrameSink? = null
    @Volatile private var userService: ScrcpyUserServiceHandle? = null

    @Volatile private var activeVideoServer: ServerSocket? = null
    @Volatile private var activeControlServer: ServerSocket? = null
    @Volatile private var activeVideoSocket: Socket? = null
    @Volatile private var activeControlSocket: Socket? = null
    @Volatile private var activeControlOut: OutputStream? = null

    @Volatile private var codec: StreamCodec = StreamCodec.H264
    @Volatile private var maxDimension: Int = 1280
    @Volatile private var maxFps: Int = 30
    @Volatile private var bitrateBps: Int = 4_000_000
    @Volatile private var turnScreenOff: Boolean = false
    @Volatile private var displayPowerCurrentlyOff: Boolean = false
    @Volatile private var currentWidth: Int = 720
    @Volatile private var currentHeight: Int = 1280
    @Volatile private var currentRotation: Int = 0

    override suspend fun prepareSession(
        sessionId: String,
        request: CreateStreamSessionRequest,
        callbacks: StreamBackendCallbacks,
    ): PreparedStreamBackend {
        // Verify pinned scrcpy-server v3.3.4 SHA-256 BEFORE accepting session creation.
        val jarBytes = withContext(Dispatchers.IO) { jarLoader.loadVerifiedJar() }

        val geometry = displayMetricsProvider.currentDisplay()
        val (scaledW, scaledH) = scaleDimensions(geometry.width, geometry.height, request.maxDimension)

        this.activeSessionId = sessionId
        this.callbacks = callbacks
        this.verifiedJarBytes = jarBytes
        this.codec = request.codec
        this.maxDimension = request.maxDimension
        this.maxFps = request.maxFps
        this.bitrateBps = request.bitrateBps
        this.turnScreenOff = request.turnScreenOff
        this.currentWidth = scaledW
        this.currentHeight = scaledH
        this.currentRotation = geometry.rotation
        this.stopped.set(false)
        this.fatalReported.set(false)
        this.lastResetVideoMs.set(NEVER_RESET_MS)

        return PreparedStreamBackend(
            initialState = StreamSessionState.READY,
            codec = request.codec,
            width = scaledW,
            height = scaledH,
            rotation = geometry.rotation,
            maxFps = request.maxFps,
            bitrateBps = request.bitrateBps,
            turnScreenOff = request.turnScreenOff,
        )
    }

    override suspend fun startCapture(sessionId: String, frameSink: StreamFrameSink) = coroutineScope {
        activeSink = frameSink
        val jarBytes = verifiedJarBytes
            ?: throw IOException("prepareSession must complete before startCapture")

        // Watch Shizuku binder death mid-stream -> emit SBSP ERR_SHIZUKU_DIED & transition to failed.
        val binderWatcherJob = launch {
            shizukuStateManager.state.collect { st ->
                if (!st.binderActive && !stopped.get()) {
                    if (fatalReported.compareAndSet(false, true)) {
                        stopped.set(true)
                        closeCurrentBridgeSockets()
                        callbacks?.onFatalError(
                            sessionId = sessionId,
                            sbspErrorCode = SbspProtocol.ERR_SHIZUKU_DIED,
                            reason = "Shizuku binder disconnected during active stream.",
                        )
                    }
                }
            }
        }

        try {
            val handle = userServiceConnector.bind()
            userService = handle

            while (isActive && !stopped.get()) {
                val genBefore = reconfigureGeneration.get()
                try {
                    runSingleScrcpyGeneration(
                        jarBytes = jarBytes,
                        handle = handle,
                        frameSink = frameSink,
                    )
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Throwable) {
                    if (stopped.get() || !isActive) {
                        break
                    }
                    if (reconfigureGeneration.get() != genBefore) {
                        // Expected interruption caused by dynamic PATCH reconfiguration; relaunch!
                        logInfo("Relaunching scrcpy-server for dynamic PATCH reconfigure (gen=${reconfigureGeneration.get()})")
                        continue
                    }
                    logWarn("scrcpy capture generation failed unexpectedly: ${ex.message}", ex)
                    if (fatalReported.compareAndSet(false, true)) {
                        stopped.set(true)
                        callbacks?.onFatalError(
                            sessionId = sessionId,
                            sbspErrorCode = SbspProtocol.ERR_ENCODER_FAILED,
                            reason = ex.message ?: "scrcpy-server process ended unexpectedly",
                        )
                    }
                    break
                }

                // Clean EOF: if a dynamic PATCH triggered restart, loop seamlessly; otherwise report failure.
                if (stopped.get() || !isActive) {
                    break
                }
                if (reconfigureGeneration.get() != genBefore) {
                    logInfo("Restarting scrcpy-server after PATCH reconfigure (gen=${reconfigureGeneration.get()})")
                    continue
                }
                if (fatalReported.compareAndSet(false, true)) {
                    stopped.set(true)
                    callbacks?.onFatalError(
                        sessionId = sessionId,
                        sbspErrorCode = SbspProtocol.ERR_ENCODER_FAILED,
                        reason = "scrcpy-server video stream ended unexpectedly",
                    )
                }
                break
            }
        } finally {
            binderWatcherJob.cancel()
            withContext(NonCancellable) {
                teardownAndRestoreDisplayPower()
            }
        }
    }

    override suspend fun reconfigure(
        sessionId: String,
        patch: PatchStreamSessionRequest,
    ): ReconfiguredStreamParams {
        val oldMaxDim = maxDimension
        val oldMaxFps = maxFps
        val oldBitrate = bitrateBps
        val oldTurnOff = turnScreenOff

        val newMaxDim = patch.maxDimension ?: oldMaxDim
        val newMaxFps = patch.maxFps ?: oldMaxFps
        val newBitrate = patch.bitrateBps ?: oldBitrate
        val newTurnOff = patch.turnScreenOff ?: oldTurnOff

        maxDimension = newMaxDim
        maxFps = newMaxFps
        bitrateBps = newBitrate
        turnScreenOff = newTurnOff

        val needsEncoderRestart =
            newMaxDim != oldMaxDim || newMaxFps != oldMaxFps || newBitrate != oldBitrate

        if (!needsEncoderRestart) {
            if (newTurnOff != oldTurnOff) {
                applyDisplayPower(on = !newTurnOff, emitDisplayState = true)
            }
            return ReconfiguredStreamParams(
                width = currentWidth,
                height = currentHeight,
                maxFps = maxFps,
                bitrateBps = bitrateBps,
                turnScreenOff = turnScreenOff,
            )
        }

        // Dynamic encoder reconfigure: bump generation, stop current scrcpy-server child & bridge
        // sockets so startCapture seamlessly relaunches with new parameters while SBSP/1 stays live.
        val geometry = displayMetricsProvider.currentDisplay()
        val (scaledW, scaledH) = scaleDimensions(geometry.width, geometry.height, newMaxDim)
        currentWidth = scaledW
        currentHeight = scaledH
        currentRotation = geometry.rotation

        reconfigureGeneration.incrementAndGet()
        withContext(Dispatchers.IO) {
            runCatching { userService?.stopSession() }
            closeCurrentBridgeSockets()
        }

        return ReconfiguredStreamParams(
            width = scaledW,
            height = scaledH,
            maxFps = newMaxFps,
            bitrateBps = newBitrate,
            turnScreenOff = newTurnOff,
        )
    }

    override suspend fun injectInput(sessionId: String, input: SbspMessage): Int {
        if (stopped.get()) return SbspProtocol.INPUT_ACK_INJECT_FAILED
        return when (input) {
            is SbspMessage.InputTouch -> writeControlOrFail(ScrcpyControlEncoder.encodeTouch(input))
            is SbspMessage.InputKey -> writeControlOrFail(ScrcpyControlEncoder.encodeKey(input))
            is SbspMessage.InputText -> writeControlOrFail(ScrcpyControlEncoder.encodeText(input))
            is SbspMessage.InputScroll -> writeControlOrFail(ScrcpyControlEncoder.encodeScroll(input))
            is SbspMessage.InputGlobalAction -> {
                val packets = ScrcpyControlEncoder.encodeGlobalAction(input.actionId)
                    ?: return SbspProtocol.INPUT_ACK_INJECT_FAILED
                writeControlPacketsOrFail(packets)
            }

            is SbspMessage.SetClipboard -> {
                if (!clipboardSyncEnabled()) {
                    return SbspProtocol.INPUT_ACK_INPUT_DISABLED
                }
                writeControlOrFail(ScrcpyControlEncoder.encodeSetClipboard(input))
            }

            else -> SbspProtocol.INPUT_ACK_INJECT_FAILED
        }
    }

    override suspend fun requestKeyframe(sessionId: String) {
        if (stopped.get() || activeControlOut == null) return
        // scrcpy-server v3.3.4 opcode 0x11 (TYPE_RESET_VIDEO) tears down and recreates the entire
        // VirtualDisplay + MediaCodec encoder (~200-500ms stall + cold-start QP reset). Enforce a
        // strict cooldown so transient packet/congestion events cannot trigger a teardown storm;
        // periodic clean IDRs are delivered naturally via video_codec_options=i-frame-interval=2.
        if (!tryAcquireResetVideoPermit()) {
            return
        }
        withContext(Dispatchers.IO) {
            runCatching { writeControlRaw(ScrcpyControlEncoder.encodeResetVideo()) }
        }
    }

    private fun tryAcquireResetVideoPermit(): Boolean {
        val now = clockMillis()
        while (true) {
            val prev = lastResetVideoMs.get()
            if (prev != NEVER_RESET_MS && (now - prev) < resetVideoCooldownMs) {
                return false
            }
            if (lastResetVideoMs.compareAndSet(prev, now)) {
                return true
            }
        }
    }

    override suspend fun stopSession(sessionId: String) {
        stopped.set(true)
        withContext(NonCancellable + Dispatchers.IO) {
            teardownAndRestoreDisplayPower()
        }
    }

    private suspend fun runSingleScrcpyGeneration(
        jarBytes: ByteArray,
        handle: ScrcpyUserServiceHandle,
        frameSink: StreamFrameSink,
    ) = coroutineScope {
        val loopback = ScrcpyBridgeController.ipv4LoopbackAddress()
        val videoServer = ServerSocket(0, 4, loopback).apply { soTimeout = bridgeAcceptTimeoutMs }
        val controlServer = ServerSocket(0, 4, loopback).apply { soTimeout = bridgeAcceptTimeoutMs }
        activeVideoServer = videoServer
        activeControlServer = controlServer

        val videoNonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val controlNonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val scidHex = "%08x".format(random.nextInt() and 0x7FFF_FFFF)

        val scrcpyArgs = ScrcpyControlEncoder.buildScrcpyServerArgs(
            scidHex = scidHex,
            codec = codec,
            maxDimension = maxDimension,
            maxFps = maxFps,
            bitrateBps = bitrateBps,
        )

        val videoAcceptDeferred = async(Dispatchers.IO) {
            acceptAuthenticatedSocket(videoServer, videoNonce, "video")
        }
        val controlAcceptDeferred = async(Dispatchers.IO) {
            acceptAuthenticatedSocket(controlServer, controlNonce, "control")
        }

        try {
            withContext(Dispatchers.IO) {
                handle.startSession(
                    serverJarBytes = jarBytes,
                    expectedSha256 = expectedSha256,
                    scrcpyArgs = scrcpyArgs,
                    scidHex = scidHex,
                    videoBridgePort = videoServer.localPort,
                    videoNonce = videoNonce,
                    controlBridgePort = controlServer.localPort,
                    controlNonce = controlNonce,
                )
            }

            val videoSocket = videoAcceptDeferred.await()
            val controlSocket = controlAcceptDeferred.await()
            activeVideoSocket = videoSocket
            activeControlSocket = controlSocket
            activeControlOut = controlSocket.outputStream

            // Close listener ServerSockets immediately once both authenticated peers connect.
            runCatching { videoServer.close() }
            runCatching { controlServer.close() }

            // Task S-09: reset tracked power state for fresh child and apply screen-off if requested.
            displayPowerCurrentlyOff = false
            if (turnScreenOff) {
                applyDisplayPower(on = false, emitDisplayState = false)
            }

            // Downlink control reader: forwards Android clipboard updates -> SBSP CLIPBOARD_EVENT.
            val controlReaderJob = launch(Dispatchers.IO) {
                runControlDownlinkLoop(controlSocket, frameSink)
            }

            try {
                withContext(Dispatchers.IO) {
                    runVideoDownlinkLoop(videoSocket, frameSink)
                }
            } finally {
                controlReaderJob.cancel()
            }
        } finally {
            videoAcceptDeferred.cancel()
            controlAcceptDeferred.cancel()
            closeCurrentBridgeSockets()
        }
    }

    private suspend fun runVideoDownlinkLoop(
        videoSocket: Socket,
        frameSink: StreamFrameSink,
    ) {
        val input = BufferedInputStream(videoSocket.inputStream, VIDEO_READ_BUFFER_BYTES)
        val header = ScrcpyVideoStreamParser.readStreamHeader(input)
        var trackedWidth = header.width
        var trackedHeight = header.height
        var trackedRotation = displayMetricsProvider.currentDisplay().rotation
        currentWidth = trackedWidth
        currentHeight = trackedHeight
        currentRotation = trackedRotation

        var receivedFirstConfig = false

        while (!stopped.get()) {
            val packet = try {
                ScrcpyVideoStreamParser.readPacket(input)
            } catch (_: EOFException) {
                break
            }

            when (packet) {
                is ScrcpyVideoPacket.Config -> {
                    val parsed = VideoSpsDimensionParser.parseDimensions(header.sbspCodecId, packet.extradata)
                    val latestDisplay = displayMetricsProvider.currentDisplay()
                    val nextWidth: Int
                    val nextHeight: Int
                    if (parsed != null) {
                        nextWidth = parsed.width
                        nextHeight = parsed.height
                    } else if (receivedFirstConfig) {
                        val displayIsLandscape = latestDisplay.width > latestDisplay.height
                        val trackedIsLandscape = trackedWidth > trackedHeight
                        if (displayIsLandscape != trackedIsLandscape) {
                            nextWidth = trackedHeight
                            nextHeight = trackedWidth
                        } else {
                            nextWidth = trackedWidth
                            nextHeight = trackedHeight
                        }
                    } else {
                        nextWidth = trackedWidth
                        nextHeight = trackedHeight
                    }

                    val dimensionsChanged = receivedFirstConfig &&
                        (nextWidth != trackedWidth || nextHeight != trackedHeight)
                    val nextRotation = latestDisplay.rotation
                    trackedWidth = nextWidth
                    trackedHeight = nextHeight
                    trackedRotation = nextRotation
                    currentWidth = trackedWidth
                    currentHeight = trackedHeight
                    currentRotation = trackedRotation

                    frameSink.sendVideoConfig(
                        SbspMessage.VideoConfig(
                            width = trackedWidth,
                            height = trackedHeight,
                            rotation = trackedRotation,
                            codecId = header.sbspCodecId,
                            extradata = packet.extradata,
                        ),
                    )
                    if (!receivedFirstConfig || dimensionsChanged) {
                        frameSink.sendDisplayState(
                            SbspMessage.DisplayState(
                                width = trackedWidth,
                                height = trackedHeight,
                                rotation = trackedRotation,
                                screenOn = !displayPowerCurrentlyOff,
                                flags = 0,
                            ),
                        )
                    }
                    receivedFirstConfig = true
                }

                is ScrcpyVideoPacket.Frame -> {
                    frameSink.sendVideoFrame(
                        SbspMessage.VideoFrame(
                            ptsUs = packet.ptsUs,
                            encodedBytes = packet.encodedBytes,
                            isKeyframe = packet.isKeyframe,
                            hasDiscontinuity = false,
                        ),
                    )
                }
            }
        }
    }

    private suspend fun runControlDownlinkLoop(
        controlSocket: Socket,
        frameSink: StreamFrameSink,
    ) {
        val input = controlSocket.inputStream
        while (!stopped.get()) {
            val msg = try {
                ScrcpyDeviceMessageParser.readDeviceMessage(input)
            } catch (_: EOFException) {
                break
            } catch (_: IOException) {
                break
            }

            when (msg) {
                is ScrcpyDeviceMessage.Clipboard -> {
                    if (clipboardSyncEnabled()) {
                        val seq = clipboardSeq.incrementAndGet()
                        frameSink.sendClipboardEvent(
                            SbspMessage.ClipboardEvent(
                                sequence = seq,
                                text = msg.text,
                            ),
                        )
                    }
                }

                is ScrcpyDeviceMessage.AckClipboard,
                is ScrcpyDeviceMessage.UhidOutput,
                -> {
                    // Consumed cleanly.
                }
            }
        }
    }

    private suspend fun applyDisplayPower(on: Boolean, emitDisplayState: Boolean) {
        displayPowerCurrentlyOff = !on
        withContext(Dispatchers.IO) {
            runCatching { writeControlRaw(ScrcpyControlEncoder.encodeSetDisplayPower(on)) }
            runCatching { userService?.setDisplayPower(on) }
        }
        if (emitDisplayState) {
            activeSink?.sendDisplayState(
                SbspMessage.DisplayState(
                    width = currentWidth,
                    height = currentHeight,
                    rotation = currentRotation,
                    screenOn = on,
                    flags = 0,
                ),
            )
        }
    }

    private fun teardownAndRestoreDisplayPower() {
        val shouldRestore = displayPowerCurrentlyOff || turnScreenOff
        if (shouldRestore) {
            runCatching { writeControlRaw(ScrcpyControlEncoder.encodeSetDisplayPower(on = true)) }
            runCatching { userService?.setDisplayPower(true) }
            displayPowerCurrentlyOff = false
        }
        val handle = userService
        userService = null
        runCatching { handle?.stopSession() }
        closeCurrentBridgeSockets()
        runCatching { handle?.unbind() }
    }

    private fun acceptAuthenticatedSocket(
        serverSocket: ServerSocket,
        expectedNonce: ByteArray,
        label: String,
    ): Socket {
        val deadlineMs = System.currentTimeMillis() + bridgeAcceptTimeoutMs
        while (System.currentTimeMillis() < deadlineMs) {
            val peer = serverSocket.accept()
            peer.tcpNoDelay = true
            runCatching { peer.receiveBufferSize = LOOPBACK_SOCKET_BUFFER_BYTES }
            peer.soTimeout = NONCE_READ_TIMEOUT_MS
            val receivedNonce = runCatching {
                ScrcpyVideoStreamParser.readExact(peer.inputStream, NONCE_BYTES)
            }.getOrNull()
            if (receivedNonce != null && MessageDigest.isEqual(receivedNonce, expectedNonce)) {
                peer.soTimeout = 0
                return peer
            }
            logWarn("Rejected unauthorized loopback peer on $label bridge socket.")
            runCatching { peer.close() }
        }
        throw IOException("Timed out waiting for authenticated $label bridge connection")
    }

    private suspend fun writeControlOrFail(bytes: ByteArray): Int = withContext(Dispatchers.IO) {
        try {
            writeControlRaw(bytes)
            SbspProtocol.INPUT_ACK_OK
        } catch (_: Throwable) {
            SbspProtocol.INPUT_ACK_INJECT_FAILED
        }
    }

    private suspend fun writeControlPacketsOrFail(packets: List<ByteArray>): Int = withContext(Dispatchers.IO) {
        try {
            synchronized(controlWriteLock) {
                val out = activeControlOut ?: throw IOException("Control socket not connected")
                for (pkt in packets) {
                    out.write(pkt)
                }
                out.flush()
            }
            SbspProtocol.INPUT_ACK_OK
        } catch (_: Throwable) {
            SbspProtocol.INPUT_ACK_INJECT_FAILED
        }
    }

    private fun writeControlRaw(bytes: ByteArray) {
        synchronized(controlWriteLock) {
            val out = activeControlOut ?: throw IOException("Control socket not connected")
            out.write(bytes)
            out.flush()
        }
    }

    private fun closeCurrentBridgeSockets() {
        activeControlOut = null
        val vs = activeVideoSocket
        val cs = activeControlSocket
        val vSrv = activeVideoServer
        val cSrv = activeControlServer
        activeVideoSocket = null
        activeControlSocket = null
        activeVideoServer = null
        activeControlServer = null
        runCatching { vs?.close() }
        runCatching { cs?.close() }
        runCatching { vSrv?.close() }
        runCatching { cSrv?.close() }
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
        private const val TAG: String = "SynkroScrcpy"
        private const val NONCE_BYTES: Int = 16
        private const val NONCE_READ_TIMEOUT_MS: Int = 2_000
        private const val VIDEO_READ_BUFFER_BYTES: Int = 64 * 1024
        private const val LOOPBACK_SOCKET_BUFFER_BYTES: Int = 256 * 1024
        private const val NEVER_RESET_MS: Long = Long.MIN_VALUE
        const val DEFAULT_BRIDGE_ACCEPT_TIMEOUT_MS: Int = 8_000
        const val DEFAULT_RESET_VIDEO_COOLDOWN_MS: Long = 5_000L

        /**
         * Scales display dimensions to fit within `maxDimension` on the longest edge while keeping
         * encoder-friendly multiples of 8 (matching scrcpy-server sizing).
         */
        fun scaleDimensions(width: Int, height: Int, maxDimension: Int): Pair<Int, Int> {
            val w = width.coerceAtLeast(16)
            val h = height.coerceAtLeast(16)
            val longest = max(w, h)
            if (maxDimension <= 0 || longest <= maxDimension) {
                return alignMultipleOf8(w) to alignMultipleOf8(h)
            }
            val scale = maxDimension.toDouble() / longest.toDouble()
            val scaledW = alignMultipleOf8((w * scale).roundToInt())
            val scaledH = alignMultipleOf8((h * scale).roundToInt())
            return scaledW to scaledH
        }

        private fun alignMultipleOf8(value: Int): Int = ((value + 4) and -8).coerceAtLeast(16)
    }
}
