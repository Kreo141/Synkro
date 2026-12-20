package com.synkro.server.feature.screen.projection

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.view.Surface
import com.synkro.server.core.server.contract.CreateStreamSessionRequest
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.StreamCodec
import com.synkro.server.core.server.http.SynkroApiException
import com.synkro.server.core.server.stream.SbspMessage
import com.synkro.server.core.server.stream.StreamFrameSink
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

internal data class FrameSize(val width: Int, val height: Int) {
    init {
        require(width > 0 && height > 0)
    }

    fun fit(limit: Int, widthAlignment: Int, heightAlignment: Int): FrameSize {
        val scale = minOf(1.0, limit.toDouble() / maxOf(width, height))
        fun align(value: Int, step: Int): Int {
            val maxUnits = minOf(value, limit) / step
            return (value * scale / step).roundToInt().coerceIn(1, maxUnits) * step
        }
        return FrameSize(align(width, widthAlignment), align(height, heightAlignment))
    }
}

internal data class EncodingPlan(
    val codecName: String,
    val mime: String,
    val size: FrameSize,
    val rotation: Int,
    val settings: CreateStreamSessionRequest,
)

internal fun encoderUnavailable() = SynkroApiException(
    HttpStatusCode.ServiceUnavailable, ErrorCodes.ENCODER_UNAVAILABLE, ErrorCategory.INTERNAL,
    "No compatible hardware screen encoder for these settings.",
    retryable = true, remediation = "Try H.264, a smaller resolution, or a lower frame rate and bitrate.",
)

internal fun selectEncoder(
    encoders: Map<String, List<MediaCodecInfo>>,
    settings: CreateStreamSessionRequest,
    content: FrameSize,
    rotation: Int,
): EncodingPlan {
    val mime = when (settings.codec) {
        StreamCodec.H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
        StreamCodec.H265 -> MediaFormat.MIMETYPE_VIDEO_HEVC
        StreamCodec.AV1 -> throw encoderUnavailable()
    }
    for (info in encoders[settings.codec.name.lowercase()].orEmpty()) {
        val caps = info.getCapabilitiesForType(mime).videoCapabilities ?: continue
        val size = content.fit(settings.maxDimension, caps.widthAlignment, caps.heightAlignment)
        if (settings.bitrateBps in caps.bitrateRange &&
            caps.areSizeAndRateSupported(size.width, size.height, settings.maxFps.toDouble())
        ) {
            return EncodingPlan(info.name, mime, size, rotation, settings)
        }
    }
    throw encoderUnavailable()
}

/** Normalize a raw parameter set or a length-prefixed access unit when a codec omits Annex B. */
internal fun annexB(data: ByteArray): ByteArray {
    require(data.isNotEmpty())
    if (data.size >= 3 && data[0] == 0.toByte() && data[1] == 0.toByte() &&
        (data[2] == 1.toByte() || (data.size >= 4 && data[2] == 0.toByte() && data[3] == 1.toByte()))
    ) return data
    val prefix = byteArrayOf(0, 0, 0, 1)
    val buffer = ByteBuffer.wrap(data)
    if (buffer.remaining() < 5 || buffer.getInt(0) !in 1..(data.size - 4)) return prefix + data
    while (buffer.hasRemaining()) {
        val offset = buffer.position()
        val length = buffer.int
        require(length in 1..buffer.remaining()) { "Invalid NAL size" }
        prefix.copyInto(data, offset)
        buffer.position(offset + 4 + length)
    }
    return data
}

/** Synchronous drain off the UI thread. Release each codec buffer before waiting on SBSP. */
internal class ProjectionEncoder private constructor(
    private val plan: EncodingPlan,
    private val codec: MediaCodec,
    val surface: Surface,
) : AutoCloseable {
    val syncRequested = AtomicBoolean(false)
    @Volatile var configured = false
        private set

    suspend fun drain(sink: StreamFrameSink) {
        val info = MediaCodec.BufferInfo()

        suspend fun config(data: ByteArray) {
            sink.sendVideoConfig(
                SbspMessage.VideoConfig(
                    plan.size.width, plan.size.height, plan.rotation,
                    plan.settings.codec.sbspCodecId, extradata = data,
                ),
            )
            configured = true
        }

        while (currentCoroutineContext().isActive) {
            if (syncRequested.getAndSet(false)) {
                codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            }
            val index = codec.dequeueOutputBuffer(info, 20_000)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = codec.outputFormat
                val csd = ByteArrayOutputStream()
                for (i in 0..2) {
                    val part = format.getByteBuffer("csd-$i")?.duplicate() ?: continue
                    if (part.hasRemaining()) csd.write(annexB(part.bytes()))
                }
                configured = false
                if (csd.size() > 0) config(csd.toByteArray())
            } else if (index >= 0) {
                val bytes = try {
                    if (info.size == 0) null else checkNotNull(codec.getOutputBuffer(index)).bytes()
                } finally {
                    codec.releaseOutputBuffer(index, false)
                }
                check(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) { "Encoder ended unexpectedly" }
                if (bytes == null) continue
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    if (!configured) config(annexB(bytes))
                } else {
                    check(configured) { "Encoder emitted a frame without codec configuration" }
                    sink.sendVideoFrame(
                        SbspMessage.VideoFrame(
                            info.presentationTimeUs, annexB(bytes),
                            isKeyframe = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0,
                        ),
                    )
                }
            }
        }
    }

    private fun ByteBuffer.bytes() = ByteArray(remaining()).also { get(it) }

    override fun close() {
        runCatching { codec.stop() }
        runCatching { surface.release() }
        runCatching { codec.release() }
    }

    companion object {
        fun start(plan: EncodingPlan): ProjectionEncoder {
            val format = MediaFormat.createVideoFormat(plan.mime, plan.size.width, plan.size.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, plan.settings.bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, plan.settings.maxFps)
                setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, plan.settings.maxFps.toFloat())
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_LATENCY, 0)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 500_000L)
            }
            val codec = MediaCodec.createByCodecName(plan.codecName)
            var surface: Surface? = null
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                surface = codec.createInputSurface()
                codec.start()
                return ProjectionEncoder(plan, codec, surface)
            } catch (e: Exception) {
                runCatching { surface?.release() }
                runCatching { codec.release() }
                throw e
            }
        }
    }
}
