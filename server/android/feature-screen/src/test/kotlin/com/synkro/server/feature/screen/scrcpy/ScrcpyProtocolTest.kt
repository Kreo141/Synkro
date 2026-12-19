package com.synkro.server.feature.screen.scrcpy

import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.StreamCodec
import com.synkro.server.core.server.http.SynkroApiException
import com.synkro.server.core.server.stream.SbspMessage
import com.synkro.server.core.server.stream.SbspProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Unit tests for scrcpy-server v3.3.4 protocol translators and SHA-256 asset verification
 * (Tasks S-08 & S-09).
 */
class ScrcpyProtocolTest {

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    @Test
    fun videoStreamParser_readsHeaderConfigKeyframeAndDeltaAndEnforces16MiBCap() {
        val out = ByteArrayOutputStream()
        // 1-byte dummy
        out.write(0x00)
        // 64-byte null-padded device name
        val nameField = ByteArray(64)
        "Infinix X6853".toByteArray(StandardCharsets.UTF_8).copyInto(nameField)
        out.write(nameField)
        // 12-byte codec meta: h264, 1080x2400
        out.write(
            ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
                .putInt(ScrcpyVideoStreamParser.SCRCPY_CODEC_H264)
                .putInt(1080)
                .putInt(2400)
                .array(),
        )

        val configBytes = hexToBytes("000000016742c029da011004b79740")
        val idrBytes = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte())
        val deltaBytes = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte())

        // Packet 1: FLAG_CONFIG (bit 63)
        out.write(
            ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
                .putLong(ScrcpyVideoStreamParser.FLAG_CONFIG)
                .putInt(configBytes.size)
                .array(),
        )
        out.write(configBytes)

        // Packet 2: FLAG_KEY_FRAME (bit 62) + pts=33333
        out.write(
            ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
                .putLong(ScrcpyVideoStreamParser.FLAG_KEY_FRAME or 33_333L)
                .putInt(idrBytes.size)
                .array(),
        )
        out.write(idrBytes)

        // Packet 3: delta frame pts=66666
        out.write(
            ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
                .putLong(66_666L)
                .putInt(deltaBytes.size)
                .array(),
        )
        out.write(deltaBytes)

        val input = ByteArrayInputStream(out.toByteArray())
        val header = ScrcpyVideoStreamParser.readStreamHeader(input)
        assertEquals("Infinix X6853", header.deviceName)
        assertEquals(SbspProtocol.CODEC_H264, header.sbspCodecId)
        assertEquals(1080, header.width)
        assertEquals(2400, header.height)

        val p1 = ScrcpyVideoStreamParser.readPacket(input) as ScrcpyVideoPacket.Config
        assertArrayEquals(configBytes, p1.extradata)

        val p2 = ScrcpyVideoStreamParser.readPacket(input) as ScrcpyVideoPacket.Frame
        assertTrue(p2.isKeyframe)
        assertEquals(33_333L, p2.ptsUs)
        assertArrayEquals(idrBytes, p2.encodedBytes)

        val p3 = ScrcpyVideoStreamParser.readPacket(input) as ScrcpyVideoPacket.Frame
        assertFalse(p3.isKeyframe)
        assertEquals(66_666L, p3.ptsUs)
        assertArrayEquals(deltaBytes, p3.encodedBytes)

        // Oversize (> 16 MiB) packet must be rejected before allocation
        val oversizeHdr = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .putLong(100L)
            .putInt(SbspProtocol.MAX_VIDEO_PAYLOAD_BYTES + 1)
            .array()
        try {
            ScrcpyVideoStreamParser.readPacket(ByteArrayInputStream(oversizeHdr))
            fail("Expected IOException for packet > 16 MiB")
        } catch (_: IOException) {
            // Expected
        }
    }

    @Test
    fun videoSpsDimensionParser_extractsPortraitAndLandscapeDimensions() {
        val portraitSps = hexToBytes("000000016742c029da011004b79740")
        val landscapeSps = hexToBytes("000000016742c029da00960227e540")
        val hdSps = hexToBytes("000000016742c029da02d03264")

        assertEquals(
            ParsedVideoDimensions(1080, 2400),
            VideoSpsDimensionParser.parseDimensions(SbspProtocol.CODEC_H264, portraitSps),
        )
        assertEquals(
            ParsedVideoDimensions(2400, 1080),
            VideoSpsDimensionParser.parseDimensions(SbspProtocol.CODEC_H264, landscapeSps),
        )
        assertEquals(
            ParsedVideoDimensions(720, 1600),
            VideoSpsDimensionParser.parseDimensions(SbspProtocol.CODEC_H264, hdSps),
        )
        assertNull(VideoSpsDimensionParser.parseDimensions(SbspProtocol.CODEC_H264, byteArrayOf(0x00, 0x01)))
    }

    @Test
    fun controlEncoder_encodesScrcpy334TouchKeyScrollTextClipboardPowerResetAndGlobalActions() {
        // Touch DOWN: 32 bytes, actionButton == buttons
        val touchDown = ScrcpyControlEncoder.encodeTouch(
            SbspMessage.InputTouch(
                action = 0,
                pointerId = 1L,
                x = 540,
                y = 1200,
                width = 1080,
                height = 2400,
                pressure = 65535,
                buttons = 1,
            ),
        )
        assertEquals(32, touchDown.size)
        val tdBuf = ByteBuffer.wrap(touchDown).order(ByteOrder.BIG_ENDIAN)
        assertEquals(ScrcpyControlEncoder.TYPE_INJECT_TOUCH_EVENT, tdBuf.get())
        assertEquals(0.toByte(), tdBuf.get())
        assertEquals(1L, tdBuf.long)
        assertEquals(540, tdBuf.int)
        assertEquals(1200, tdBuf.int)
        assertEquals(1080, tdBuf.short.toInt() and 0xFFFF)
        assertEquals(2400, tdBuf.short.toInt() and 0xFFFF)
        assertEquals(65535, tdBuf.short.toInt() and 0xFFFF)
        assertEquals(1, tdBuf.int) // actionButton
        assertEquals(1, tdBuf.int) // buttons

        // Touch MOVE: actionButton == 0
        val touchMove = ScrcpyControlEncoder.encodeTouch(
            SbspMessage.InputTouch(2, 1L, 545, 1205, 1080, 2400, 65535, buttons = 1),
        )
        val tmBuf = ByteBuffer.wrap(touchMove).order(ByteOrder.BIG_ENDIAN)
        tmBuf.position(24)
        assertEquals(0, tmBuf.int) // actionButton must be 0 on MOVE
        assertEquals(1, tmBuf.int) // buttons retained

        // Key: 14 bytes
        val keyBytes = ScrcpyControlEncoder.encodeKey(
            SbspMessage.InputKey(action = 0, androidKeycode = 66, repeat = 0, metaState = 1),
        )
        assertEquals(14, keyBytes.size)
        val kBuf = ByteBuffer.wrap(keyBytes).order(ByteOrder.BIG_ENDIAN)
        assertEquals(ScrcpyControlEncoder.TYPE_INJECT_KEYCODE, kBuf.get())
        assertEquals(0.toByte(), kBuf.get())
        assertEquals(66, kBuf.int)
        assertEquals(0, kBuf.int)
        assertEquals(1, kBuf.int)

        // Scroll: 21 bytes with i16 fixed-point
        val scrollBytes = ScrcpyControlEncoder.encodeScroll(
            SbspMessage.InputScroll(540, 1200, 1080, 2400, hScroll = -0.5f, vScroll = 1.0f),
        )
        assertEquals(21, scrollBytes.size)
        val sBuf = ByteBuffer.wrap(scrollBytes).order(ByteOrder.BIG_ENDIAN)
        assertEquals(ScrcpyControlEncoder.TYPE_INJECT_SCROLL_EVENT, sBuf.get())
        assertEquals(540, sBuf.int)
        assertEquals(1200, sBuf.int)
        assertEquals(1080, sBuf.short.toInt() and 0xFFFF)
        assertEquals(2400, sBuf.short.toInt() and 0xFFFF)
        assertEquals((-16384).toShort(), sBuf.short)
        assertEquals(32767.toShort(), sBuf.short)
        assertEquals(0, sBuf.int)
        assertEquals((-32768).toShort(), ScrcpyControlEncoder.floatToI16FixedPoint(-1.0f))

        // Text
        val textBytes = ScrcpyControlEncoder.encodeText(SbspMessage.InputText("Hello"))
        assertEquals(10, textBytes.size)
        assertEquals(ScrcpyControlEncoder.TYPE_INJECT_TEXT, textBytes[0])
        assertEquals(5, ByteBuffer.wrap(textBytes, 1, 4).order(ByteOrder.BIG_ENDIAN).int)

        // Clipboard
        val clipBytes = ScrcpyControlEncoder.encodeSetClipboard(
            SbspMessage.SetClipboard(pasteImmediately = true, sequence = 99L, text = "abc"),
        )
        assertEquals(17, clipBytes.size)
        val cBuf = ByteBuffer.wrap(clipBytes).order(ByteOrder.BIG_ENDIAN)
        assertEquals(ScrcpyControlEncoder.TYPE_SET_CLIPBOARD, cBuf.get())
        assertEquals(99L, cBuf.long)
        assertEquals(1.toByte(), cBuf.get())
        assertEquals(3, cBuf.int)

        // Display power & Reset video
        assertArrayEquals(byteArrayOf(0x0A, 0x00), ScrcpyControlEncoder.encodeSetDisplayPower(false))
        assertArrayEquals(byteArrayOf(0x0A, 0x01), ScrcpyControlEncoder.encodeSetDisplayPower(true))
        assertArrayEquals(byteArrayOf(0x11), ScrcpyControlEncoder.encodeResetVideo())

        // All 9 SBSP global actions supported
        for (actionId in 1..9) {
            val pkts = ScrcpyControlEncoder.encodeGlobalAction(actionId)
            assertNotNull("Expected global action $actionId to be encoded", pkts)
            assertTrue(pkts!!.isNotEmpty())
        }
        assertNull(ScrcpyControlEncoder.encodeGlobalAction(0x7F))

        // CLI args match v3.3.4 requirements
        val args = ScrcpyControlEncoder.buildScrcpyServerArgs(
            scidHex = "1234abcd",
            codec = StreamCodec.H264,
            maxDimension = 1280,
            maxFps = 60,
            bitrateBps = 6_000_000,
        ).toList()
        assertTrue("scid=1234abcd" in args)
        assertTrue("tunnel_forward=true" in args)
        assertTrue("clipboard_autosync=true" in args)
        assertTrue("power_off_on_close=false" in args)
        assertTrue("send_dummy_byte=true" in args)
        assertTrue("video_codec=h264" in args)
        assertTrue("max_size=1280" in args)
        assertTrue("max_fps=60" in args)
        assertTrue("video_bit_rate=6000000" in args)
        assertTrue("video_codec_options=i-frame-interval=2" in args)
    }

    @Test
    fun deviceMessageParser_readsClipboardAckUhidAndTruncatesUtf8Safely() {
        val out = ByteArrayOutputStream()
        // 0x00 TYPE_CLIPBOARD
        val clipPayload = "Synkro Clipboard ✓".toByteArray(StandardCharsets.UTF_8)
        out.write(0x00)
        out.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(clipPayload.size).array())
        out.write(clipPayload)

        // 0x01 TYPE_ACK_CLIPBOARD
        out.write(0x01)
        out.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(77L).array())

        // 0x02 TYPE_UHID_OUTPUT
        out.write(0x02)
        out.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putShort(2).putShort(3).array())
        out.write(byteArrayOf(0x11, 0x22, 0x33))

        val input = ByteArrayInputStream(out.toByteArray())
        val m1 = ScrcpyDeviceMessageParser.readDeviceMessage(input) as ScrcpyDeviceMessage.Clipboard
        assertEquals("Synkro Clipboard ✓", m1.text)

        val m2 = ScrcpyDeviceMessageParser.readDeviceMessage(input) as ScrcpyDeviceMessage.AckClipboard
        assertEquals(77L, m2.sequence)

        val m3 = ScrcpyDeviceMessageParser.readDeviceMessage(input) as ScrcpyDeviceMessage.UhidOutput
        assertEquals(2, m3.id)
        assertArrayEquals(byteArrayOf(0x11, 0x22, 0x33), m3.data)

        // UTF-8 boundary-safe truncation (4-byte emoji should never be split mid-sequence)
        val emojiBytes = "🚀".repeat(20_000).toByteArray(StandardCharsets.UTF_8) // 80,000 bytes
        val truncated = ScrcpyDeviceMessageParser.truncateUtf8Bytes(emojiBytes, SbspProtocol.MAX_CLIPBOARD_TEXT_BYTES)
        assertTrue(truncated.size <= SbspProtocol.MAX_CLIPBOARD_TEXT_BYTES)
        assertEquals(0, truncated.size % 4)
    }

    @Test
    fun assetVerifier_validatesPinnedSha256AndRejectsTamperedOrEmptyPayload() {
        assertEquals(
            "8588238c9a5a00aa542906b6ec7e6d5541d9ffb9b5d0f6e1bc0e365e2303079e",
            ScrcpyAssetVerifier.SCRCPY_EXPECTED_SHA256,
        )
        assertEquals("3.3.4", ScrcpyAssetVerifier.SCRCPY_VERSION)

        val sample = "verified-scrcpy-jar-content".toByteArray(StandardCharsets.UTF_8)
        val hash = ScrcpyAssetVerifier.sha256Hex(sample)
        assertArrayEquals(sample, ScrcpyAssetVerifier.verifyBytes(sample, expectedSha256 = hash))

        // Tampered bytes must be rejected with ENCODER_UNAVAILABLE
        try {
            ScrcpyAssetVerifier.verifyBytes("tampered-jar".toByteArray(StandardCharsets.UTF_8), expectedSha256 = hash)
            fail("Expected SynkroApiException on SHA-256 mismatch")
        } catch (ex: SynkroApiException) {
            assertEquals(ErrorCodes.ENCODER_UNAVAILABLE, ex.code)
        }

        // Empty bytes must be rejected with ENCODER_UNAVAILABLE
        try {
            ScrcpyAssetVerifier.verifyBytes(ByteArray(0), expectedSha256 = hash)
            fail("Expected SynkroApiException on empty JAR")
        } catch (ex: SynkroApiException) {
            assertEquals(ErrorCodes.ENCODER_UNAVAILABLE, ex.code)
        }
    }
}
