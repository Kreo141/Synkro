package com.synkro.server.core.server.e2e

import com.synkro.server.core.server.contract.CreateStreamSessionRequest
import com.synkro.server.core.server.contract.PatchStreamSessionRequest
import com.synkro.server.core.server.contract.StreamBackendMode
import com.synkro.server.core.server.contract.StreamSessionState
import com.synkro.server.core.server.stream.PreparedStreamBackend
import com.synkro.server.core.server.stream.ReconfiguredStreamParams
import com.synkro.server.core.server.stream.SbspMessage
import com.synkro.server.core.server.stream.SbspProtocol
import com.synkro.server.core.server.stream.StreamBackendAdapter
import com.synkro.server.core.server.stream.StreamBackendCallbacks
import com.synkro.server.core.server.stream.StreamFrameSink

/** Test-only capture stand-in. TLS, tokens, REST, SBSP framing and client queues are real. */
internal class LoopbackScreen(private val fallback: Boolean) : StreamBackendAdapter {
    override val mode = if (fallback) StreamBackendMode.MEDIA_PROJECTION else StreamBackendMode.SHIZUKU_SCRCPY
    override val supportedFlags = 0
    override val inputCapabilities = if (fallback) SbspProtocol.CAP_TOUCH else SbspProtocol.CAP_ALL_SHIZUKU
    private lateinit var callbacks: StreamBackendCallbacks
    private lateinit var id: String
    @Volatile private var sink: StreamFrameSink? = null

    override suspend fun prepareSession(
        sessionId: String,
        request: CreateStreamSessionRequest,
        callbacks: StreamBackendCallbacks,
    ): PreparedStreamBackend {
        this.callbacks = callbacks
        id = sessionId
        return PreparedStreamBackend(
            if (fallback) StreamSessionState.AWAITING_DEVICE_CONSENT else StreamSessionState.READY,
            request.codec, 720, 1280, 0, request.maxFps, request.bitrateBps, false,
        )
    }

    suspend fun approve() = callbacks.onConsentApproved(id, 720, 1280)

    override suspend fun startCapture(sessionId: String, frameSink: StreamFrameSink) {
        sink = frameSink
        frameSink.sendVideoConfig(SbspMessage.VideoConfig(720, 1280, 0, 1, extradata = byteArrayOf(0, 0, 0, 1, 103)))
        requestKeyframe(sessionId)
    }

    override suspend fun reconfigure(sessionId: String, patch: PatchStreamSessionRequest): ReconfiguredStreamParams {
        val width = checkNotNull(patch.maxDimension)
        val height = width * 9 / 16
        checkNotNull(sink).sendVideoConfig(SbspMessage.VideoConfig(width, height, 1, 1, extradata = byteArrayOf(0, 0, 0, 1, 103)))
        return ReconfiguredStreamParams(width, height, checkNotNull(patch.maxFps), checkNotNull(patch.bitrateBps), false)
    }

    override suspend fun requestKeyframe(sessionId: String) {
        checkNotNull(sink).sendVideoFrame(SbspMessage.VideoFrame(123, byteArrayOf(0, 0, 0, 1, 101), true))
    }

    override suspend fun injectInput(sessionId: String, input: SbspMessage): Int =
        if (input == SbspMessage.InputGlobalAction(SbspProtocol.GLOBAL_ACTION_HOME)) SbspProtocol.INPUT_ACK_OK
        else SbspProtocol.INPUT_ACK_UNSUPPORTED_IN_FALLBACK

    override suspend fun stopSession(sessionId: String) { sink = null }
}
