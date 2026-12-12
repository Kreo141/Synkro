package com.synkro.server.feature.screen.scrcpy

import com.synkro.server.core.server.stream.SbspProtocol
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin downlink control-socket parser for `scrcpy-server` v3.3.4 device messages:
 * - `0x00 TYPE_CLIPBOARD`: `len(4) + utf8(len)`
 * - `0x01 TYPE_ACK_CLIPBOARD`: `sequence(8)`
 * - `0x02 TYPE_UHID_OUTPUT`: `id(2) + size(2) + data(size)`
 * (Task S-09).
 */
sealed interface ScrcpyDeviceMessage {
    data class Clipboard(val text: String) : ScrcpyDeviceMessage

    data class AckClipboard(val sequence: Long) : ScrcpyDeviceMessage

    data class UhidOutput(
        val id: Int,
        val data: ByteArray,
    ) : ScrcpyDeviceMessage {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is UhidOutput) return false
            return id == other.id && data.contentEquals(other.data)
        }

        override fun hashCode(): Int = 31 * id + data.contentHashCode()
    }
}

object ScrcpyDeviceMessageParser {
    const val TYPE_CLIPBOARD: Int = 0x00
    const val TYPE_ACK_CLIPBOARD: Int = 0x01
    const val TYPE_UHID_OUTPUT: Int = 0x02

    const val MAX_DEVICE_CLIPBOARD_READ_BYTES: Int = 256 * 1024 // 256 KiB safety cap

    fun readDeviceMessage(input: InputStream): ScrcpyDeviceMessage {
        val typeByte = ScrcpyVideoStreamParser.readExact(input, 1)[0].toInt() and 0xFF
        return when (typeByte) {
            TYPE_CLIPBOARD -> {
                val lenUnsigned = ByteBuffer.wrap(ScrcpyVideoStreamParser.readExact(input, 4))
                    .order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                if (lenUnsigned > MAX_DEVICE_CLIPBOARD_READ_BYTES.toLong()) {
                    throw IOException(
                        "scrcpy TYPE_CLIPBOARD length $lenUnsigned exceeds cap $MAX_DEVICE_CLIPBOARD_READ_BYTES",
                    )
                }
                val raw = ScrcpyVideoStreamParser.readExact(input, lenUnsigned.toInt())
                val capped = truncateUtf8Bytes(raw, SbspProtocol.MAX_CLIPBOARD_TEXT_BYTES)
                ScrcpyDeviceMessage.Clipboard(String(capped, StandardCharsets.UTF_8))
            }

            TYPE_ACK_CLIPBOARD -> {
                val seq = ByteBuffer.wrap(ScrcpyVideoStreamParser.readExact(input, 8))
                    .order(ByteOrder.BIG_ENDIAN).long
                ScrcpyDeviceMessage.AckClipboard(sequence = seq)
            }

            TYPE_UHID_OUTPUT -> {
                val hdr = ByteBuffer.wrap(ScrcpyVideoStreamParser.readExact(input, 4))
                    .order(ByteOrder.BIG_ENDIAN)
                val id = hdr.short.toInt() and 0xFFFF
                val size = hdr.short.toInt() and 0xFFFF
                val data = ScrcpyVideoStreamParser.readExact(input, size)
                ScrcpyDeviceMessage.UhidOutput(id = id, data = data)
            }

            else -> throw IOException("Unknown scrcpy device message type: 0x${typeByte.toString(16)}")
        }
    }

    /**
     * Truncates a UTF-8 byte array to at most `maxBytes` without splitting a multi-byte UTF-8
     * sequence mid-character.
     */
    fun truncateUtf8Bytes(bytes: ByteArray, maxBytes: Int): ByteArray {
        if (bytes.size <= maxBytes) return bytes
        var end = maxBytes
        // Back up past UTF-8 continuation bytes (10xxxxxx)
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return bytes.copyOf(end)
    }
}
