package com.synkro.server.feature.screen.scrcpy

import com.synkro.server.core.server.stream.SbspProtocol
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin wire parser for `scrcpy-server` v3.3.4 video socket output:
 * - 1-byte dummy (`0x00`)
 * - 64-byte UTF-8 null-padded device name
 * - 12-byte codec metadata (`codec_id: u32, width: u32, height: u32`)
 * - Repeated 12-byte frame headers (`pts_and_flags: u64, packet_size: u32`) + packet payload
 * (Task S-08).
 */
data class ScrcpyVideoStreamHeader(
    val deviceName: String,
    val scrcpyCodecId: Int,
    val sbspCodecId: Int,
    val width: Int,
    val height: Int,
)

sealed interface ScrcpyVideoPacket {
    data class Config(val extradata: ByteArray) : ScrcpyVideoPacket {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Config && extradata.contentEquals(other.extradata))

        override fun hashCode(): Int = extradata.contentHashCode()
    }

    data class Frame(
        val ptsUs: Long,
        val isKeyframe: Boolean,
        val encodedBytes: ByteArray,
    ) : ScrcpyVideoPacket {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Frame) return false
            return ptsUs == other.ptsUs &&
                isKeyframe == other.isKeyframe &&
                encodedBytes.contentEquals(other.encodedBytes)
        }

        override fun hashCode(): Int {
            var r = ptsUs.hashCode()
            r = 31 * r + isKeyframe.hashCode()
            r = 31 * r + encodedBytes.contentHashCode()
            return r
        }
    }
}

object ScrcpyVideoStreamParser {
    const val SCRCPY_CODEC_H264: Int = 0x68323634 // "h264"
    const val SCRCPY_CODEC_H265: Int = 0x68323635 // "h265"
    const val SCRCPY_CODEC_AV1: Int = 0x00617631 // "\0av1"

    const val DEVICE_NAME_FIELD_LEN: Int = 64
    const val CODEC_META_LEN: Int = 12
    const val PACKET_HEADER_LEN: Int = 12

    const val FLAG_CONFIG: Long = Long.MIN_VALUE // Bit 63 (1L shl 63)
    const val FLAG_KEY_FRAME: Long = 1L shl 62 // Bit 62
    const val PTS_MASK: Long = 0x3FFF_FFFF_FFFF_FFFFL

    fun mapScrcpyCodecIdToSbsp(scrcpyCodecId: Int): Int = when (scrcpyCodecId) {
        SCRCPY_CODEC_H264 -> SbspProtocol.CODEC_H264
        SCRCPY_CODEC_H265 -> SbspProtocol.CODEC_H265
        SCRCPY_CODEC_AV1 -> SbspProtocol.CODEC_AV1
        else -> throw IOException("Unsupported scrcpy codec id: 0x${scrcpyCodecId.toUInt().toString(16)}")
    }

    fun readStreamHeader(input: InputStream): ScrcpyVideoStreamHeader {
        // 1-byte dummy byte sent when send_dummy_byte=true
        readExact(input, 1)

        // 64-byte null-padded UTF-8 device name (send_device_meta=true)
        val nameBytes = readExact(input, DEVICE_NAME_FIELD_LEN)
        val nullIndex = nameBytes.indexOf(0.toByte()).let { if (it >= 0) it else nameBytes.size }
        val deviceName = String(nameBytes, 0, nullIndex, StandardCharsets.UTF_8)

        // 12-byte codec metadata (send_codec_meta=true)
        val codecMeta = ByteBuffer.wrap(readExact(input, CODEC_META_LEN)).order(ByteOrder.BIG_ENDIAN)
        val scrcpyCodecId = codecMeta.int
        val width = codecMeta.int
        val height = codecMeta.int
        if (width <= 0 || height <= 0 || width > 16384 || height > 16384) {
            throw IOException("Invalid scrcpy initial video dimensions: ${width}x$height")
        }

        return ScrcpyVideoStreamHeader(
            deviceName = deviceName,
            scrcpyCodecId = scrcpyCodecId,
            sbspCodecId = mapScrcpyCodecIdToSbsp(scrcpyCodecId),
            width = width,
            height = height,
        )
    }

    fun readPacket(input: InputStream): ScrcpyVideoPacket {
        val header = ByteBuffer.wrap(readExact(input, PACKET_HEADER_LEN)).order(ByteOrder.BIG_ENDIAN)
        val ptsAndFlags = header.long
        val packetSizeUnsigned = header.int.toLong() and 0xFFFFFFFFL
        if (packetSizeUnsigned > SbspProtocol.MAX_VIDEO_PAYLOAD_BYTES.toLong()) {
            throw IOException(
                "scrcpy packet size $packetSizeUnsigned exceeds 16 MiB cap (${SbspProtocol.MAX_VIDEO_PAYLOAD_BYTES})",
            )
        }
        val payload = readExact(input, packetSizeUnsigned.toInt())
        if ((ptsAndFlags and FLAG_CONFIG) != 0L) {
            return ScrcpyVideoPacket.Config(extradata = payload)
        }
        val isKeyframe = (ptsAndFlags and FLAG_KEY_FRAME) != 0L
        val ptsUs = ptsAndFlags and PTS_MASK
        return ScrcpyVideoPacket.Frame(
            ptsUs = ptsUs,
            isKeyframe = isKeyframe,
            encodedBytes = payload,
        )
    }

    internal fun readExact(input: InputStream, count: Int): ByteArray {
        if (count == 0) return ByteArray(0)
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(out, offset, count - offset)
            if (read < 0) {
                throw EOFException("Unexpected EOF while reading $count bytes (read $offset)")
            }
            offset += read
        }
        return out
    }
}
