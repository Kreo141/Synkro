package com.synkro.server.core.server.stream

import com.synkro.server.core.server.contract.CreateStreamSessionRequest
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.PatchStreamSessionRequest
import com.synkro.server.core.server.contract.StreamBackendMode
import com.synkro.server.core.server.contract.StreamBackendPreference
import com.synkro.server.core.server.contract.StreamCodec
import com.synkro.server.core.server.contract.StreamSessionState
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode

/**
 * Policy hook decoupling `:core-server` from Android `OwnerMasterSwitchesStore`.
 */
interface StreamPolicyProvider {
    fun isScreenStreamEnabled(): Boolean
    fun isScreenInputEnabled(): Boolean
}

object AllowAllStreamPolicyProvider : StreamPolicyProvider {
    override fun isScreenStreamEnabled(): Boolean = true
    override fun isScreenInputEnabled(): Boolean = true
}

/**
 * Downlink frame sink exposed to screen capture backends (S-08 ShizukuScrcpyAdapter and
 * S-10 MediaProjectionAdapter).
 */
interface StreamFrameSink {
    suspend fun sendVideoConfig(config: SbspMessage.VideoConfig)
    suspend fun sendVideoFrame(frame: SbspMessage.VideoFrame)
    suspend fun sendDisplayState(state: SbspMessage.DisplayState)
    suspend fun sendClipboardEvent(event: SbspMessage.ClipboardEvent)
    suspend fun sendStreamErrorAndClose(errorCode: Int, reason: String)
}

/**
 * Result of preparing a stream session on the chosen capture backend.
 */
data class PreparedStreamBackend(
    val initialState: StreamSessionState,
    val codec: StreamCodec,
    val width: Int,
    val height: Int,
    val rotation: Int = 0,
    val maxFps: Int,
    val bitrateBps: Int,
    val turnScreenOff: Boolean,
)

data class ReconfiguredStreamParams(
    val width: Int,
    val height: Int,
    val maxFps: Int,
    val bitrateBps: Int,
    val turnScreenOff: Boolean,
)

/**
 * Async lifecycle callbacks invoked by capture backends (e.g., MediaProjection consent result
 * or unexpected Shizuku/encoder death).
 */
interface StreamBackendCallbacks {
    suspend fun onConsentApproved(sessionId: String, width: Int, height: Int, rotation: Int = 0)
    suspend fun onConsentDenied(sessionId: String, reason: String)
    suspend fun onFatalError(sessionId: String, sbspErrorCode: Int, reason: String)
}

/**
 * Capture & input backend abstraction implemented by `:feature-screen` in S-08 and S-10.
 */
interface StreamBackendAdapter {
    val mode: StreamBackendMode
    val supportedFlags: Int
    val inputCapabilities: Int

    suspend fun prepareSession(
        sessionId: String,
        request: CreateStreamSessionRequest,
        callbacks: StreamBackendCallbacks,
    ): PreparedStreamBackend

    suspend fun startCapture(sessionId: String, frameSink: StreamFrameSink)

    suspend fun reconfigure(
        sessionId: String,
        patch: PatchStreamSessionRequest,
    ): ReconfiguredStreamParams

    /**
     * Injects an uplink input or clipboard message. Returns an `SbspProtocol.INPUT_ACK_*` code.
     */
    suspend fun injectInput(sessionId: String, input: SbspMessage): Int

    suspend fun requestKeyframe(sessionId: String)

    suspend fun stopSession(sessionId: String)
}

/**
 * Resolves the appropriate capture backend for a session creation request, or throws a
 * canonical `SynkroApiException` (`501 PRIVILEGE_REQUIRED`, `403 PERMISSION_DENIED`,
 * `503 ENCODER_UNAVAILABLE`).
 */
fun interface StreamBackendProvider {
    fun selectBackend(preferred: StreamBackendPreference): StreamBackendAdapter
}

/**
 * Honest placeholder backend provider used on Android until Task S-08 (`ShizukuScrcpyAdapter`)
 * and Task S-10 (`MediaProjectionAdapter`) are implemented in Milestone 2 Checkpoint 2.
 */
class UnimplementedStreamBackendProvider : StreamBackendProvider {
    override fun selectBackend(preferred: StreamBackendPreference): StreamBackendAdapter {
        throw SynkroApiException(
            httpStatus = HttpStatusCode.NotImplemented,
            code = ErrorCodes.PRIVILEGE_REQUIRED,
            category = ErrorCategory.PRIVILEGE,
            message = "Screen capture backend ($preferred) is not yet available in this build.",
            retryable = false,
            remediation = "Screen capture adapters (Shizuku scrcpy and MediaProjection fallback) are scheduled for Milestone 2 Checkpoint 2.",
        )
    }
}
