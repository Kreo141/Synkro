package com.synkro.server.core.server.stream

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Wire constants for Synkro Binary Stream Protocol v1 (SBSP/1) strictly conforming to
 * shared/protocols/STREAM_BINARY_PROTOCOL.md (contracts-v1.0.0, Task S-07).
 */
object SbspProtocol {
    val MAGIC_BYTES: ByteArray = byteArrayOf(0x53, 0x42, 0x53, 0x50) // "SBSP"
    const val PROTOCOL_MAJOR: Int = 1
    const val PROTOCOL_MINOR: Int = 0

    const val CLIENT_HELLO_SIZE: Int = 48
    const val SERVER_HELLO_SIZE: Int = 24
    const val FRAME_HEADER_SIZE: Int = 12
    const val STREAM_TOKEN_BYTES: Int = 32

    // Hard payload caps per Section 3
    const val MAX_VIDEO_PAYLOAD_BYTES: Int = 16 * 1024 * 1024 // 16 MiB
    const val MAX_CONTROL_PAYLOAD_BYTES: Int = 64 * 1024 // 64 KiB
    const val MAX_INPUT_TEXT_BYTES: Int = 4096
    const val MAX_CLIPBOARD_TEXT_BYTES: Int = 65_527

    // Client/Server feature flags bitmask
    const val FEATURE_H265: Int = 0x0001
    const val FEATURE_AV1: Int = 0x0002
    const val FEATURE_CLIPBOARD: Int = 0x0004

    // ServerHello status codes
    const val STATUS_OK: Int = 0x00
    const val STATUS_INVALID_TOKEN: Int = 0x01
    const val STATUS_SESSION_EXPIRED: Int = 0x02
    const val STATUS_VERSION_UNSUPPORTED: Int = 0x03
    const val STATUS_ENGINE_ERROR: Int = 0x04

    // Codec IDs
    const val CODEC_H264: Int = 0x01
    const val CODEC_H265: Int = 0x02
    const val CODEC_AV1: Int = 0x03

    // Backend modes
    const val BACKEND_SHIZUKU_SCRCPY: Int = 0x01
    const val BACKEND_MEDIA_PROJECTION: Int = 0x02

    // Input capabilities bitmask
    const val CAP_TOUCH: Int = 0x01
    const val CAP_KEYCODES: Int = 0x02
    const val CAP_TEXT_UTF8: Int = 0x04
    const val CAP_SCROLL: Int = 0x08
    const val CAP_CLIPBOARD: Int = 0x10
    const val CAP_DISPLAY_POWER: Int = 0x20
    const val CAP_ALL_SHIZUKU: Int =
        CAP_TOUCH or CAP_KEYCODES or CAP_TEXT_UTF8 or CAP_SCROLL or CAP_CLIPBOARD or CAP_DISPLAY_POWER

    // Downlink message types (Server -> Client)
    const val MSG_VIDEO_CONFIG: Int = 0x01
    const val MSG_VIDEO_FRAME: Int = 0x02
    const val MSG_DISPLAY_STATE: Int = 0x03
    const val MSG_CLIPBOARD_EVENT: Int = 0x04
    const val MSG_KEEPALIVE_PONG: Int = 0x05
    const val MSG_INPUT_ACK: Int = 0x06
    const val MSG_STREAM_ERROR: Int = 0x7F

    // Uplink message types (Client -> Server)
    const val MSG_INPUT_TOUCH: Int = 0x81
    const val MSG_INPUT_KEY: Int = 0x82
    const val MSG_INPUT_TEXT: Int = 0x83
    const val MSG_INPUT_SCROLL: Int = 0x84
    const val MSG_INPUT_GLOBAL_ACTION: Int = 0x85
    const val MSG_SET_CLIPBOARD: Int = 0x86
    const val MSG_REQUEST_KEYFRAME: Int = 0x87
    const val MSG_KEEPALIVE_PING: Int = 0x88

    // Video frame header flags
    const val VIDEO_FLAG_KEYFRAME: Int = 0x01
    const val VIDEO_FLAG_DISCONTINUITY: Int = 0x02

    // Display state flags
    const val DISPLAY_FLAG_SECURE_ACTIVE: Int = 0x0001

    // InputAck status codes
    const val INPUT_ACK_OK: Int = 0
    const val INPUT_ACK_UNSUPPORTED_IN_FALLBACK: Int = 1
    const val INPUT_ACK_INPUT_DISABLED: Int = 2
    const val INPUT_ACK_INJECT_FAILED: Int = 3

    // StreamError codes (0x7F)
    const val ERR_SHIZUKU_DIED: Int = 0x0001
    const val ERR_MEDIA_PROJECTION_STOPPED: Int = 0x0002
    const val ERR_ENCODER_FAILED: Int = 0x0003
    const val ERR_SESSION_REPLACED: Int = 0x0004
    const val ERR_OWNER_STOPPED: Int = 0x0005

    // Global action IDs (0x85)
    const val GLOBAL_ACTION_BACK: Int = 0x01
    const val GLOBAL_ACTION_HOME: Int = 0x02
    const val GLOBAL_ACTION_RECENTS: Int = 0x03
    const val GLOBAL_ACTION_NOTIFICATIONS_SHADE: Int = 0x04
    const val GLOBAL_ACTION_QUICK_SETTINGS: Int = 0x05
    const val GLOBAL_ACTION_POWER_WAKE_OR_LOCK: Int = 0x06
    const val GLOBAL_ACTION_VOLUME_UP: Int = 0x07
    const val GLOBAL_ACTION_VOLUME_DOWN: Int = 0x08
    const val GLOBAL_ACTION_ROTATE_DEVICE: Int = 0x09

    fun maxPayloadBytesFor(msgType: Int): Int = when (msgType) {
        MSG_VIDEO_CONFIG, MSG_VIDEO_FRAME -> MAX_VIDEO_PAYLOAD_BYTES
        else -> MAX_CONTROL_PAYLOAD_BYTES
    }
}

class SbspProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class SbspClientHello(
    val protocolMajor: Int = SbspProtocol.PROTOCOL_MAJOR,
    val protocolMinor: Int = SbspProtocol.PROTOCOL_MINOR,
    val clientFlags: Int = 0,
    val streamToken: ByteArray,
    val reserved: Long = 0L,
) {
    init {
        require(streamToken.size == SbspProtocol.STREAM_TOKEN_BYTES) {
            "streamToken must be exactly ${SbspProtocol.STREAM_TOKEN_BYTES} bytes"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SbspClientHello) return false
        return protocolMajor == other.protocolMajor &&
            protocolMinor == other.protocolMinor &&
            clientFlags == other.clientFlags &&
            streamToken.contentEquals(other.streamToken) &&
            reserved == other.reserved
    }

    override fun hashCode(): Int {
        var result = protocolMajor
        result = 31 * result + protocolMinor
        result = 31 * result + clientFlags
        result = 31 * result + streamToken.contentHashCode()
        result = 31 * result + reserved.hashCode()
        return result
    }
}

data class SbspServerHello(
    val protocolMajor: Int = SbspProtocol.PROTOCOL_MAJOR,
    val status: Int,
    val negotiatedFlags: Int = 0,
    val codecId: Int = 0,
    val backendMode: Int = 0,
    val initialWidth: Int = 0,
    val initialHeight: Int = 0,
    val initialRotation: Int = 0,
    val inputCapabilities: Int = 0,
    val serverTimeUs: Long = 0L,
)

data class SbspFrameHeader(
    val msgType: Int,
    val flags: Int,
    val reserved: Int = 0,
    val payloadLen: Int,
    val seq: Long,
)

data class SbspRawFrame(
    val header: SbspFrameHeader,
    val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SbspRawFrame) return false
        return header == other.header && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int = 31 * header.hashCode() + payload.contentHashCode()
}

data class SbspEnvelope(
    val seq: Long,
    val flags: Int = 0,
    val message: SbspMessage,
)

sealed interface SbspMessage {
    val msgType: Int

    // Downlink (Server -> Client)
    data class VideoConfig(
        val width: Int,
        val height: Int,
        val rotation: Int,
        val codecId: Int,
        val reserved: Int = 0,
        val extradata: ByteArray,
    ) : SbspMessage {
        override val msgType: Int get() = SbspProtocol.MSG_VIDEO_CONFIG

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is VideoConfig) return false
            return width == other.width &&
                height == other.height &&
                rotation == other.rotation &&
                codecId == other.codecId &&
                reserved == other.reserved &&
                extradata.contentEquals(other.extradata)
        }

        override fun hashCode(): Int {
            var r = width
            r = 31 * r + height
            r = 31 * r + rotation
            r = 31 * r + codecId
            r = 31 * r + reserved
            r = 31 * r + extradata.contentHashCode()
            return r
        }
    }

    data class VideoFrame(
        val ptsUs: Long,
        val encodedBytes: ByteArray,
        val isKeyframe: Boolean = false,
        val hasDiscontinuity: Boolean = false,
    ) : SbspMessage {
        override val msgType: Int get() = SbspProtocol.MSG_VIDEO_FRAME

        fun toHeaderFlags(): Int {
            var f = 0
            if (isKeyframe) f = f or SbspProtocol.VIDEO_FLAG_KEYFRAME
            if (hasDiscontinuity) f = f or SbspProtocol.VIDEO_FLAG_DISCONTINUITY
            return f
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is VideoFrame) return false
            return ptsUs == other.ptsUs &&
                isKeyframe == other.isKeyframe &&
                hasDiscontinuity == other.hasDiscontinuity &&
                encodedBytes.contentEquals(other.encodedBytes)
        }

        override fun hashCode(): Int {
            var r = ptsUs.hashCode()
            r = 31 * r + isKeyframe.hashCode()
            r = 31 * r + hasDiscontinuity.hashCode()
            r = 31 * r + encodedBytes.contentHashCode()
            return r
        }
    }

    data class DisplayState(
        val width: Int,
        val height: Int,
        val rotation: Int,
        val screenOn: Boolean,
        val flags: Int = 0,
    ) : SbspMessage {
        override val msgType: Int get() = SbspProtocol.MSG_DISPLAY_STATE
    }

    data class ClipboardEvent(
        val sequence: Long,
        val text: String,
    ) : SbspMessage {
        override val msgType: Int get() = SbspProtocol.MSG_CLIPBOARD_EVENT
    }

    data class KeepalivePong(
        val clientTsUs: Long,
        val serverTsUs: Long,
        val droppedFramesTotal: Long,
        val currentBitrateBps: Long,
    ) : SbspMessage {
        override val msgType: Int get() = SbspProtocol.MSG_KEEPALIVE_PONG
    }

    data class InputAck(
        val inputSeq: Long,
        val status: Int,
    ) : SbspMessage {
        override val msgType: Int get() = SbspProtocol.MSG_INPUT_ACK
    }

    data class StreamError(
        val errorCode: Int,
        val reason: String,
    ) : SbspMessage {
        override val msgType: Int get() = SbspProtocol.MSG_STREAM_ERROR
    }

    // Uplink (Client -> Server)
    data class InputTouch(
        val action: Int,
        val pointerId: Long,
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val pressure: Int,
        val buttons: Int,
    ) : SbspMessage {
        override val msgType: Int get() = SbspProtocol.MSG_INPUT_TOUCH
    }

    data class InputKey(
        val action: Int,
        val androidKeycode: Int,
        val repeat: Int,
        val metaState: Int,
    ) : SbspMessage {
        override val msgType: Int get() = SbspProtocol.MSG_INPUT_KEY
    }

    data class InputText(
        val text: String,
    ) : SbspMessage {
        override val msgType: Int get() = SbspProtocol.MSG_INPUT_TEXT
    }

    data class InputScroll(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val hScroll: Float,
        val vScroll: Float,
    ) : SbspMessage {
        override val msgType: Int get() = SbspProtocol.MSG_INPUT_SCROLL
    }

    data class InputGlobalAction(
        val actionId: Int,
    ) : SbspMessage {
        override val msgType: Int get() = SbspProtocol.MSG_INPUT_GLOBAL_ACTION
    }

    data class SetClipboard(
        val pasteImmediately: Boolean,
        val sequence: Long,
        val text: String,
    ) : SbspMessage {
        override val msgType: Int get() = SbspProtocol.MSG_SET_CLIPBOARD
    }

    data object RequestKeyframe : SbspMessage {
        override val msgType: Int get() = SbspProtocol.MSG_REQUEST_KEYFRAME
    }

    data class KeepalivePing(
        val clientTsUs: Long,
    ) : SbspMessage {
        override val msgType: Int get() = SbspProtocol.MSG_KEEPALIVE_PING
    }
}

/**
 * Big-Endian wire encoder/decoder for SBSP/1 handshake and frames.
 */
object SbspCodec {

    fun encodeClientHello(hello: SbspClientHello): ByteArray {
        val buf = ByteBuffer.allocate(SbspProtocol.CLIENT_HELLO_SIZE).order(ByteOrder.BIG_ENDIAN)
        buf.put(SbspProtocol.MAGIC_BYTES)
        buf.put(hello.protocolMajor.toByte())
        buf.put(hello.protocolMinor.toByte())
        buf.putShort(hello.clientFlags.toShort())
        buf.put(hello.streamToken)
        buf.putLong(hello.reserved)
        return buf.array()
    }

    fun decodeClientHello(bytes: ByteArray): SbspClientHello {
        if (bytes.size != SbspProtocol.CLIENT_HELLO_SIZE) {
            throw SbspProtocolException("ClientHello must be ${SbspProtocol.CLIENT_HELLO_SIZE} bytes, got ${bytes.size}")
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val magic = ByteArray(4)
        buf.get(magic)
        if (!magic.contentEquals(SbspProtocol.MAGIC_BYTES)) {
            throw SbspProtocolException("Invalid SBSP magic bytes in ClientHello")
        }
        val major = buf.get().toInt() and 0xFF
        val minor = buf.get().toInt() and 0xFF
        val flags = buf.short.toInt() and 0xFFFF
        val token = ByteArray(SbspProtocol.STREAM_TOKEN_BYTES)
        buf.get(token)
        val reserved = buf.long
        return SbspClientHello(
            protocolMajor = major,
            protocolMinor = minor,
            clientFlags = flags,
            streamToken = token,
            reserved = reserved,
        )
    }

    fun readClientHello(input: InputStream): SbspClientHello =
        decodeClientHello(readExact(input, SbspProtocol.CLIENT_HELLO_SIZE))

    fun encodeServerHello(hello: SbspServerHello): ByteArray {
        val buf = ByteBuffer.allocate(SbspProtocol.SERVER_HELLO_SIZE).order(ByteOrder.BIG_ENDIAN)
        buf.put(SbspProtocol.MAGIC_BYTES)
        buf.put(hello.protocolMajor.toByte())
        buf.put(hello.status.toByte())
        buf.putShort(hello.negotiatedFlags.toShort())
        buf.put(hello.codecId.toByte())
        buf.put(hello.backendMode.toByte())
        buf.putShort(hello.initialWidth.toShort())
        buf.putShort(hello.initialHeight.toShort())
        buf.put(hello.initialRotation.toByte())
        buf.put(hello.inputCapabilities.toByte())
        buf.putLong(hello.serverTimeUs)
        return buf.array()
    }

    fun decodeServerHello(bytes: ByteArray): SbspServerHello {
        if (bytes.size != SbspProtocol.SERVER_HELLO_SIZE) {
            throw SbspProtocolException("ServerHello must be ${SbspProtocol.SERVER_HELLO_SIZE} bytes, got ${bytes.size}")
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val magic = ByteArray(4)
        buf.get(magic)
        if (!magic.contentEquals(SbspProtocol.MAGIC_BYTES)) {
            throw SbspProtocolException("Invalid SBSP magic bytes in ServerHello")
        }
        return SbspServerHello(
            protocolMajor = buf.get().toInt() and 0xFF,
            status = buf.get().toInt() and 0xFF,
            negotiatedFlags = buf.short.toInt() and 0xFFFF,
            codecId = buf.get().toInt() and 0xFF,
            backendMode = buf.get().toInt() and 0xFF,
            initialWidth = buf.short.toInt() and 0xFFFF,
            initialHeight = buf.short.toInt() and 0xFFFF,
            initialRotation = buf.get().toInt() and 0xFF,
            inputCapabilities = buf.get().toInt() and 0xFF,
            serverTimeUs = buf.long,
        )
    }

    fun readServerHello(input: InputStream): SbspServerHello =
        decodeServerHello(readExact(input, SbspProtocol.SERVER_HELLO_SIZE))

    fun encodeHeader(header: SbspFrameHeader): ByteArray {
        val buf = ByteBuffer.allocate(SbspProtocol.FRAME_HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        buf.put(header.msgType.toByte())
        buf.put(header.flags.toByte())
        buf.putShort(header.reserved.toShort())
        buf.putInt(header.payloadLen)
        buf.putInt(header.seq.toInt())
        return buf.array()
    }

    fun decodeHeader(bytes: ByteArray): SbspFrameHeader {
        if (bytes.size != SbspProtocol.FRAME_HEADER_SIZE) {
            throw SbspProtocolException("Frame header must be ${SbspProtocol.FRAME_HEADER_SIZE} bytes, got ${bytes.size}")
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val msgType = buf.get().toInt() and 0xFF
        val flags = buf.get().toInt() and 0xFF
        val reserved = buf.short.toInt() and 0xFFFF
        val payloadLenUnsigned = buf.int.toLong() and 0xFFFFFFFFL
        val maxCap = SbspProtocol.maxPayloadBytesFor(msgType)
        if (payloadLenUnsigned > maxCap.toLong()) {
            throw SbspProtocolException(
                "Payload length $payloadLenUnsigned exceeds cap $maxCap for msg_type=0x${msgType.toString(16)}",
            )
        }
        val seq = buf.int.toLong() and 0xFFFFFFFFL
        return SbspFrameHeader(
            msgType = msgType,
            flags = flags,
            reserved = reserved,
            payloadLen = payloadLenUnsigned.toInt(),
            seq = seq,
        )
    }

    fun encodeMessage(message: SbspMessage, seq: Long, flagsOverride: Int? = null): ByteArray {
        val payload = encodePayload(message)
        val maxCap = SbspProtocol.maxPayloadBytesFor(message.msgType)
        if (payload.size > maxCap) {
            throw SbspProtocolException(
                "Encoded payload (${payload.size} bytes) exceeds cap $maxCap for msg_type=0x${message.msgType.toString(16)}",
            )
        }
        val flags = flagsOverride ?: when (message) {
            is SbspMessage.VideoFrame -> message.toHeaderFlags()
            else -> 0
        }
        val header = SbspFrameHeader(
            msgType = message.msgType,
            flags = flags,
            reserved = 0,
            payloadLen = payload.size,
            seq = seq,
        )
        val frame = ByteArray(SbspProtocol.FRAME_HEADER_SIZE + payload.size)
        System.arraycopy(encodeHeader(header), 0, frame, 0, SbspProtocol.FRAME_HEADER_SIZE)
        System.arraycopy(payload, 0, frame, SbspProtocol.FRAME_HEADER_SIZE, payload.size)
        return frame
    }

    fun writeMessage(output: OutputStream, message: SbspMessage, seq: Long, flagsOverride: Int? = null) {
        output.write(encodeMessage(message, seq, flagsOverride))
        output.flush()
    }

    fun readRawFrame(input: InputStream): SbspRawFrame {
        val header = decodeHeader(readExact(input, SbspProtocol.FRAME_HEADER_SIZE))
        val payload = if (header.payloadLen == 0) {
            ByteArray(0)
        } else {
            readExact(input, header.payloadLen)
        }
        return SbspRawFrame(header = header, payload = payload)
    }

    fun readEnvelope(input: InputStream): SbspEnvelope = decodeRawFrame(readRawFrame(input))

    fun decodeFrameBytes(bytes: ByteArray): SbspEnvelope {
        if (bytes.size < SbspProtocol.FRAME_HEADER_SIZE) {
            throw SbspProtocolException("Frame shorter than ${SbspProtocol.FRAME_HEADER_SIZE}-byte header")
        }
        val header = decodeHeader(bytes.copyOfRange(0, SbspProtocol.FRAME_HEADER_SIZE))
        val expectedSize = SbspProtocol.FRAME_HEADER_SIZE + header.payloadLen
        if (bytes.size != expectedSize) {
            throw SbspProtocolException("Frame byte length ${bytes.size} != expected $expectedSize")
        }
        val payload = bytes.copyOfRange(SbspProtocol.FRAME_HEADER_SIZE, expectedSize)
        return decodeRawFrame(SbspRawFrame(header = header, payload = payload))
    }

    fun decodeRawFrame(frame: SbspRawFrame): SbspEnvelope {
        val header = frame.header
        val payload = frame.payload
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)

        val message: SbspMessage = when (header.msgType) {
            SbspProtocol.MSG_VIDEO_CONFIG -> {
                requireMinLen(payload, 8, "VIDEO_CONFIG")
                val width = buf.short.toInt() and 0xFFFF
                val height = buf.short.toInt() and 0xFFFF
                val rotation = buf.get().toInt() and 0xFF
                val codecId = buf.get().toInt() and 0xFF
                val reserved = buf.short.toInt() and 0xFFFF
                val extradata = ByteArray(payload.size - 8)
                buf.get(extradata)
                SbspMessage.VideoConfig(width, height, rotation, codecId, reserved, extradata)
            }

            SbspProtocol.MSG_VIDEO_FRAME -> {
                requireMinLen(payload, 8, "VIDEO_FRAME")
                val ptsUs = buf.long
                val encoded = ByteArray(payload.size - 8)
                buf.get(encoded)
                SbspMessage.VideoFrame(
                    ptsUs = ptsUs,
                    encodedBytes = encoded,
                    isKeyframe = (header.flags and SbspProtocol.VIDEO_FLAG_KEYFRAME) != 0,
                    hasDiscontinuity = (header.flags and SbspProtocol.VIDEO_FLAG_DISCONTINUITY) != 0,
                )
            }

            SbspProtocol.MSG_DISPLAY_STATE -> {
                requireExactLen(payload, 8, "DISPLAY_STATE")
                val width = buf.short.toInt() and 0xFFFF
                val height = buf.short.toInt() and 0xFFFF
                val rotation = buf.get().toInt() and 0xFF
                val screenOn = (buf.get().toInt() and 0xFF) != 0
                val flags = buf.short.toInt() and 0xFFFF
                SbspMessage.DisplayState(width, height, rotation, screenOn, flags)
            }

            SbspProtocol.MSG_CLIPBOARD_EVENT -> {
                requireMinLen(payload, 8, "CLIPBOARD_EVENT")
                val seqVal = buf.long
                val textBytes = ByteArray(payload.size - 8)
                buf.get(textBytes)
                if (textBytes.size > SbspProtocol.MAX_CLIPBOARD_TEXT_BYTES) {
                    throw SbspProtocolException("CLIPBOARD_EVENT utf8_text exceeds ${SbspProtocol.MAX_CLIPBOARD_TEXT_BYTES} bytes")
                }
                SbspMessage.ClipboardEvent(seqVal, String(textBytes, StandardCharsets.UTF_8))
            }

            SbspProtocol.MSG_KEEPALIVE_PONG -> {
                requireExactLen(payload, 24, "KEEPALIVE_PONG")
                SbspMessage.KeepalivePong(
                    clientTsUs = buf.long,
                    serverTsUs = buf.long,
                    droppedFramesTotal = buf.int.toLong() and 0xFFFFFFFFL,
                    currentBitrateBps = buf.int.toLong() and 0xFFFFFFFFL,
                )
            }

            SbspProtocol.MSG_INPUT_ACK -> {
                requireExactLen(payload, 5, "INPUT_ACK")
                SbspMessage.InputAck(
                    inputSeq = buf.int.toLong() and 0xFFFFFFFFL,
                    status = buf.get().toInt() and 0xFF,
                )
            }

            SbspProtocol.MSG_STREAM_ERROR -> {
                requireMinLen(payload, 2, "STREAM_ERROR")
                val errorCode = buf.short.toInt() and 0xFFFF
                val reasonBytes = ByteArray(payload.size - 2)
                buf.get(reasonBytes)
                SbspMessage.StreamError(errorCode, String(reasonBytes, StandardCharsets.UTF_8))
            }

            SbspProtocol.MSG_INPUT_TOUCH -> {
                requireExactLen(payload, 24, "INPUT_TOUCH")
                SbspMessage.InputTouch(
                    action = buf.get().toInt() and 0xFF,
                    pointerId = buf.long,
                    x = buf.int,
                    y = buf.int,
                    width = buf.short.toInt() and 0xFFFF,
                    height = buf.short.toInt() and 0xFFFF,
                    pressure = buf.short.toInt() and 0xFFFF,
                    buttons = buf.get().toInt() and 0xFF,
                )
            }

            SbspProtocol.MSG_INPUT_KEY -> {
                requireExactLen(payload, 13, "INPUT_KEY")
                SbspMessage.InputKey(
                    action = buf.get().toInt() and 0xFF,
                    androidKeycode = buf.int,
                    repeat = buf.int,
                    metaState = buf.int,
                )
            }

            SbspProtocol.MSG_INPUT_TEXT -> {
                if (payload.size > SbspProtocol.MAX_INPUT_TEXT_BYTES) {
                    throw SbspProtocolException("INPUT_TEXT exceeds ${SbspProtocol.MAX_INPUT_TEXT_BYTES} bytes")
                }
                SbspMessage.InputText(String(payload, StandardCharsets.UTF_8))
            }

            SbspProtocol.MSG_INPUT_SCROLL -> {
                requireExactLen(payload, 20, "INPUT_SCROLL")
                SbspMessage.InputScroll(
                    x = buf.int,
                    y = buf.int,
                    width = buf.short.toInt() and 0xFFFF,
                    height = buf.short.toInt() and 0xFFFF,
                    hScroll = buf.float,
                    vScroll = buf.float,
                )
            }

            SbspProtocol.MSG_INPUT_GLOBAL_ACTION -> {
                requireExactLen(payload, 1, "INPUT_GLOBAL_ACTION")
                SbspMessage.InputGlobalAction(buf.get().toInt() and 0xFF)
            }

            SbspProtocol.MSG_SET_CLIPBOARD -> {
                requireMinLen(payload, 9, "SET_CLIPBOARD")
                val paste = (buf.get().toInt() and 0xFF) != 0
                val sequence = buf.long
                val textBytes = ByteArray(payload.size - 9)
                buf.get(textBytes)
                if (textBytes.size > SbspProtocol.MAX_CLIPBOARD_TEXT_BYTES) {
                    throw SbspProtocolException("SET_CLIPBOARD utf8_text exceeds ${SbspProtocol.MAX_CLIPBOARD_TEXT_BYTES} bytes")
                }
                SbspMessage.SetClipboard(paste, sequence, String(textBytes, StandardCharsets.UTF_8))
            }

            SbspProtocol.MSG_REQUEST_KEYFRAME -> {
                requireExactLen(payload, 0, "REQUEST_KEYFRAME")
                SbspMessage.RequestKeyframe
            }

            SbspProtocol.MSG_KEEPALIVE_PING -> {
                requireExactLen(payload, 8, "KEEPALIVE_PING")
                SbspMessage.KeepalivePing(buf.long)
            }

            else -> throw SbspProtocolException("Unknown SBSP/1 msg_type=0x${header.msgType.toString(16)}")
        }

        return SbspEnvelope(seq = header.seq, flags = header.flags, message = message)
    }

    private fun encodePayload(message: SbspMessage): ByteArray = when (message) {
        is SbspMessage.VideoConfig -> {
            ByteBuffer.allocate(8 + message.extradata.size).order(ByteOrder.BIG_ENDIAN).apply {
                putShort(message.width.toShort())
                putShort(message.height.toShort())
                put(message.rotation.toByte())
                put(message.codecId.toByte())
                putShort(message.reserved.toShort())
                put(message.extradata)
            }.array()
        }

        is SbspMessage.VideoFrame -> {
            ByteBuffer.allocate(8 + message.encodedBytes.size).order(ByteOrder.BIG_ENDIAN).apply {
                putLong(message.ptsUs)
                put(message.encodedBytes)
            }.array()
        }

        is SbspMessage.DisplayState -> {
            ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).apply {
                putShort(message.width.toShort())
                putShort(message.height.toShort())
                put(message.rotation.toByte())
                put(if (message.screenOn) 1.toByte() else 0.toByte())
                putShort(message.flags.toShort())
            }.array()
        }

        is SbspMessage.ClipboardEvent -> {
            val textBytes = message.text.toByteArray(StandardCharsets.UTF_8)
            if (textBytes.size > SbspProtocol.MAX_CLIPBOARD_TEXT_BYTES) {
                throw SbspProtocolException("CLIPBOARD_EVENT utf8_text exceeds ${SbspProtocol.MAX_CLIPBOARD_TEXT_BYTES} bytes")
            }
            ByteBuffer.allocate(8 + textBytes.size).order(ByteOrder.BIG_ENDIAN).apply {
                putLong(message.sequence)
                put(textBytes)
            }.array()
        }

        is SbspMessage.KeepalivePong -> {
            ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN).apply {
                putLong(message.clientTsUs)
                putLong(message.serverTsUs)
                putInt(message.droppedFramesTotal.toInt())
                putInt(message.currentBitrateBps.toInt())
            }.array()
        }

        is SbspMessage.InputAck -> {
            ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(message.inputSeq.toInt())
                put(message.status.toByte())
            }.array()
        }

        is SbspMessage.StreamError -> {
            val reasonBytes = message.reason.toByteArray(StandardCharsets.UTF_8)
            ByteBuffer.allocate(2 + reasonBytes.size).order(ByteOrder.BIG_ENDIAN).apply {
                putShort(message.errorCode.toShort())
                put(reasonBytes)
            }.array()
        }

        is SbspMessage.InputTouch -> {
            ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN).apply {
                put(message.action.toByte())
                putLong(message.pointerId)
                putInt(message.x)
                putInt(message.y)
                putShort(message.width.toShort())
                putShort(message.height.toShort())
                putShort(message.pressure.toShort())
                put(message.buttons.toByte())
            }.array()
        }

        is SbspMessage.InputKey -> {
            ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN).apply {
                put(message.action.toByte())
                putInt(message.androidKeycode)
                putInt(message.repeat)
                putInt(message.metaState)
            }.array()
        }

        is SbspMessage.InputText -> {
            val textBytes = message.text.toByteArray(StandardCharsets.UTF_8)
            if (textBytes.size > SbspProtocol.MAX_INPUT_TEXT_BYTES) {
                throw SbspProtocolException("INPUT_TEXT exceeds ${SbspProtocol.MAX_INPUT_TEXT_BYTES} bytes")
            }
            textBytes
        }

        is SbspMessage.InputScroll -> {
            ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(message.x)
                putInt(message.y)
                putShort(message.width.toShort())
                putShort(message.height.toShort())
                putFloat(message.hScroll)
                putFloat(message.vScroll)
            }.array()
        }

        is SbspMessage.InputGlobalAction -> byteArrayOf(message.actionId.toByte())

        is SbspMessage.SetClipboard -> {
            val textBytes = message.text.toByteArray(StandardCharsets.UTF_8)
            if (textBytes.size > SbspProtocol.MAX_CLIPBOARD_TEXT_BYTES) {
                throw SbspProtocolException("SET_CLIPBOARD utf8_text exceeds ${SbspProtocol.MAX_CLIPBOARD_TEXT_BYTES} bytes")
            }
            ByteBuffer.allocate(9 + textBytes.size).order(ByteOrder.BIG_ENDIAN).apply {
                put(if (message.pasteImmediately) 1.toByte() else 0.toByte())
                putLong(message.sequence)
                put(textBytes)
            }.array()
        }

        SbspMessage.RequestKeyframe -> ByteArray(0)

        is SbspMessage.KeepalivePing -> {
            ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).apply {
                putLong(message.clientTsUs)
            }.array()
        }
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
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

    private fun requireMinLen(payload: ByteArray, min: Int, name: String) {
        if (payload.size < min) {
            throw SbspProtocolException("$name payload too short: ${payload.size} < $min")
        }
    }

    private fun requireExactLen(payload: ByteArray, exact: Int, name: String) {
        if (payload.size != exact) {
            throw SbspProtocolException("$name payload must be exactly $exact bytes, got ${payload.size}")
        }
    }
}
