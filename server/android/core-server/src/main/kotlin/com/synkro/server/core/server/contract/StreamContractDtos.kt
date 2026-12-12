package com.synkro.server.core.server.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private val STREAM_TOKEN_REGEX = Regex("^[A-Za-z0-9_-]{43}$")

/**
 * Canonical DTOs matching shared/schemas/stream.schema.json (contracts-v1.0.0, Task S-07).
 */
@Serializable
enum class StreamCodec(val sbspCodecId: Int) {
    @SerialName("h264")
    H264(0x01),

    @SerialName("h265")
    H265(0x02),

    @SerialName("av1")
    AV1(0x03),
}

@Serializable
enum class StreamBackendPreference {
    @SerialName("auto")
    AUTO,

    @SerialName("shizuku_scrcpy")
    SHIZUKU_SCRCPY,

    @SerialName("media_projection")
    MEDIA_PROJECTION,
}

@Serializable
enum class StreamBackendMode(val sbspBackendId: Int) {
    @SerialName("shizuku_scrcpy")
    SHIZUKU_SCRCPY(0x01),

    @SerialName("media_projection")
    MEDIA_PROJECTION(0x02),
}

@Serializable
enum class StreamSessionState {
    @SerialName("awaiting_device_consent")
    AWAITING_DEVICE_CONSENT,

    @SerialName("ready")
    READY,

    @SerialName("streaming")
    STREAMING,

    @SerialName("stopped")
    STOPPED,

    @SerialName("failed")
    FAILED,
}

@Serializable
data class CreateStreamSessionRequest(
    @SerialName("preferred_backend")
    val preferredBackend: StreamBackendPreference = StreamBackendPreference.AUTO,
    val codec: StreamCodec = StreamCodec.H264,
    @SerialName("max_dimension")
    val maxDimension: Int = 1280,
    @SerialName("max_fps")
    val maxFps: Int = 30,
    @SerialName("bitrate_bps")
    val bitrateBps: Int = 4_000_000,
    @SerialName("turn_screen_off")
    val turnScreenOff: Boolean = false,
    @SerialName("input_enabled")
    val inputEnabled: Boolean = true,
    @SerialName("replace_existing")
    val replaceExisting: Boolean = false,
) {
    fun validate(): List<String> = buildList {
        if (maxDimension !in 360..4096) add("max_dimension must be in 360..4096")
        if (maxFps !in 5..120) add("max_fps must be in 5..120")
        if (bitrateBps !in 250_000..24_000_000) add("bitrate_bps must be in 250000..24000000")
    }
}

@Serializable
data class PatchStreamSessionRequest(
    @SerialName("max_dimension")
    val maxDimension: Int? = null,
    @SerialName("max_fps")
    val maxFps: Int? = null,
    @SerialName("bitrate_bps")
    val bitrateBps: Int? = null,
    @SerialName("turn_screen_off")
    val turnScreenOff: Boolean? = null,
) {
    fun validate(): List<String> = buildList {
        if (maxDimension != null && maxDimension !in 360..4096) {
            add("max_dimension must be in 360..4096")
        }
        if (maxFps != null && maxFps !in 5..120) {
            add("max_fps must be in 5..120")
        }
        if (bitrateBps != null && bitrateBps !in 250_000..24_000_000) {
            add("bitrate_bps must be in 250000..24000000")
        }
    }
}

@Serializable
data class StreamStats(
    @SerialName("encoded_frames")
    val encodedFrames: Long = 0L,
    @SerialName("dropped_frames")
    val droppedFrames: Long = 0L,
    @SerialName("current_fps")
    val currentFps: Double = 0.0,
    @SerialName("current_bitrate_bps")
    val currentBitrateBps: Int = 0,
) {
    fun validate(): List<String> = buildList {
        if (encodedFrames < 0L) add("stats.encoded_frames must be >= 0")
        if (droppedFrames < 0L) add("stats.dropped_frames must be >= 0")
        if (currentFps < 0.0) add("stats.current_fps must be >= 0")
        if (currentBitrateBps < 0) add("stats.current_bitrate_bps must be >= 0")
    }
}

@Serializable
data class StreamSessionResponse(
    @SerialName("session_id")
    val sessionId: String,
    val state: StreamSessionState,
    val backend: StreamBackendMode,
    val protocol: String = PROTOCOL_SBSP_1,
    @SerialName("stream_port")
    val streamPort: Int,
    @SerialName("stream_token")
    val streamToken: String? = null,
    @SerialName("stream_token_expires_at")
    val streamTokenExpiresAt: String? = null,
    val codec: StreamCodec,
    val width: Int,
    val height: Int,
    @SerialName("max_fps")
    val maxFps: Int,
    @SerialName("bitrate_bps")
    val bitrateBps: Int,
    @SerialName("turn_screen_off")
    val turnScreenOff: Boolean,
    @SerialName("input_enabled")
    val inputEnabled: Boolean,
    val stats: StreamStats? = null,
    @SerialName("created_at")
    val createdAt: String,
) {
    fun validate(): List<String> = buildList {
        if (protocol != PROTOCOL_SBSP_1) add("protocol '$protocol' must equal '$PROTOCOL_SBSP_1'")
        if (streamPort !in 1..65535) add("stream_port must be in 1..65535")
        if (streamToken != null && !STREAM_TOKEN_REGEX.matches(streamToken)) {
            add("stream_token must match 43-char unpadded base64url pattern")
        }
        if (width < 0) add("width must be >= 0")
        if (height < 0) add("height must be >= 0")
        if (maxFps < 5) add("max_fps must be >= 5")
        if (bitrateBps < 250_000) add("bitrate_bps must be >= 250000")
        stats?.let { addAll(it.validate()) }
    }

    companion object {
        const val PROTOCOL_SBSP_1: String = "sbsp/1"
    }
}

@Serializable
data class StreamStateEvent(
    @SerialName("session_id")
    val sessionId: String,
    val state: StreamSessionState,
    val backend: StreamBackendMode,
    val reason: String? = null,
)
