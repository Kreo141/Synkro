package com.synkro.server.core.server.stream

import com.synkro.server.core.server.contract.CreateStreamSessionRequest
import com.synkro.server.core.server.contract.StreamBackendMode
import com.synkro.server.core.server.contract.StreamCodec
import com.synkro.server.core.server.contract.StreamSessionResponse
import com.synkro.server.core.server.contract.StreamSessionState
import com.synkro.server.core.server.contract.SynkroJson
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Byte-for-byte golden fixture verification for SBSP/1 (shared/fixtures/sbsp/ binary vectors) and
 * stream.schema.json fixtures (shared/fixtures/json/) (Task S-07).
 */
class SbspCodecAndFixturesTest {
    private val json = SynkroJson.instance

    private fun readSbspFixture(fileName: String): ByteArray {
        val candidates = buildList {
            System.getProperty("synkro.sbsp.fixtures.dir")?.let { add(File(it)) }
            add(File("../../../shared/fixtures/sbsp"))
            add(File("../../shared/fixtures/sbsp"))
        }
        val baseDir = candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate shared/fixtures/sbsp from candidates: $candidates")
        val file = File(baseDir, fileName)
        require(file.isFile) { "Missing SBSP fixture: ${file.canonicalPath}" }
        return file.readBytes()
    }

    private fun readJsonFixture(relativePath: String): String {
        val candidates = buildList {
            System.getProperty("synkro.fixtures.dir")?.let { add(File(it)) }
            add(File("../../../shared/fixtures/json"))
            add(File("../../shared/fixtures/json"))
        }
        val baseDir = candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate shared/fixtures/json from candidates: $candidates")
        val file = File(baseDir, relativePath)
        require(file.isFile) { "Missing JSON fixture: ${file.canonicalPath}" }
        return file.readText()
    }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    @Test
    fun `client_hello bin matches byte-for-byte`() {
        val expected = readSbspFixture("client_hello.bin")
        val decoded = SbspCodec.decodeClientHello(expected)

        assertEquals(1, decoded.protocolMajor)
        assertEquals(0, decoded.protocolMinor)
        assertEquals(5, decoded.clientFlags)
        assertArrayEquals(
            hexToBytes("101112131415161718191a1b1c1d1e1f202122232425262728292a2b2c2d2e2f"),
            decoded.streamToken,
        )
        assertEquals(0L, decoded.reserved)
        assertArrayEquals(expected, SbspCodec.encodeClientHello(decoded))
    }

    @Test
    fun `server_hello bin matches byte-for-byte`() {
        val expected = readSbspFixture("server_hello.bin")
        val decoded = SbspCodec.decodeServerHello(expected)

        assertEquals(1, decoded.protocolMajor)
        assertEquals(SbspProtocol.STATUS_OK, decoded.status)
        assertEquals(5, decoded.negotiatedFlags)
        assertEquals(SbspProtocol.CODEC_H264, decoded.codecId)
        assertEquals(SbspProtocol.BACKEND_SHIZUKU_SCRCPY, decoded.backendMode)
        assertEquals(1080, decoded.initialWidth)
        assertEquals(2400, decoded.initialHeight)
        assertEquals(0, decoded.initialRotation)
        assertEquals(63, decoded.inputCapabilities)
        assertEquals(1765361730123456L, decoded.serverTimeUs)
        assertArrayEquals(expected, SbspCodec.encodeServerHello(decoded))
    }

    @Test
    fun `video_config bin matches byte-for-byte`() {
        val expected = readSbspFixture("video_config.bin")
        val env = SbspCodec.decodeFrameBytes(expected)
        val msg = env.message as SbspMessage.VideoConfig

        assertEquals(1L, env.seq)
        assertEquals(0, env.flags)
        assertEquals(1080, msg.width)
        assertEquals(2400, msg.height)
        assertEquals(0, msg.rotation)
        assertEquals(SbspProtocol.CODEC_H264, msg.codecId)
        assertEquals(0, msg.reserved)
        assertArrayEquals(
            hexToBytes("000000016742c01fd900b43de40000000168ce3c80"),
            msg.extradata,
        )
        assertArrayEquals(expected, SbspCodec.encodeMessage(msg, seq = env.seq))
    }

    @Test
    fun `video_frame_idr bin matches byte-for-byte`() {
        val expected = readSbspFixture("video_frame_idr.bin")
        val env = SbspCodec.decodeFrameBytes(expected)
        val msg = env.message as SbspMessage.VideoFrame

        assertEquals(2L, env.seq)
        assertEquals(SbspProtocol.VIDEO_FLAG_KEYFRAME, env.flags)
        assertTrue(msg.isKeyframe)
        assertFalse(msg.hasDiscontinuity)
        assertEquals(33333L, msg.ptsUs)
        assertArrayEquals(hexToBytes("000000016588840033ff"), msg.encodedBytes)
        assertArrayEquals(expected, SbspCodec.encodeMessage(msg, seq = env.seq))
    }

    @Test
    fun `input_touch bin matches byte-for-byte`() {
        val expected = readSbspFixture("input_touch.bin")
        val env = SbspCodec.decodeFrameBytes(expected)
        val msg = env.message as SbspMessage.InputTouch

        assertEquals(10L, env.seq)
        assertEquals(0, msg.action)
        assertEquals(1L, msg.pointerId)
        assertEquals(540, msg.x)
        assertEquals(1200, msg.y)
        assertEquals(1080, msg.width)
        assertEquals(2400, msg.height)
        assertEquals(65535, msg.pressure)
        assertEquals(1, msg.buttons)
        assertArrayEquals(expected, SbspCodec.encodeMessage(msg, seq = env.seq))
    }

    @Test
    fun `input_key bin matches byte-for-byte`() {
        val expected = readSbspFixture("input_key.bin")
        val env = SbspCodec.decodeFrameBytes(expected)
        val msg = env.message as SbspMessage.InputKey

        assertEquals(11L, env.seq)
        assertEquals(0, msg.action)
        assertEquals(66, msg.androidKeycode)
        assertEquals(0, msg.repeat)
        assertEquals(1, msg.metaState)
        assertArrayEquals(expected, SbspCodec.encodeMessage(msg, seq = env.seq))
    }

    @Test
    fun `all remaining downlink and uplink message types round-trip cleanly`() {
        val messages = listOf(
            SbspMessage.DisplayState(1080, 2400, 1, screenOn = false, flags = SbspProtocol.DISPLAY_FLAG_SECURE_ACTIVE),
            SbspMessage.ClipboardEvent(sequence = 7L, text = "Hello Synkro ✓"),
            SbspMessage.KeepalivePong(1000L, 2000L, 3L, 4_000_000L),
            SbspMessage.InputAck(inputSeq = 42L, status = SbspProtocol.INPUT_ACK_UNSUPPORTED_IN_FALLBACK),
            SbspMessage.StreamError(SbspProtocol.ERR_OWNER_STOPPED, "Stopped by owner"),
            SbspMessage.InputText("Unicode text: café 🚀"),
            SbspMessage.InputScroll(540, 1200, 1080, 2400, -0.5f, 1.0f),
            SbspMessage.InputGlobalAction(SbspProtocol.GLOBAL_ACTION_HOME),
            SbspMessage.SetClipboard(pasteImmediately = true, sequence = 99L, text = "paste-me"),
            SbspMessage.RequestKeyframe,
            SbspMessage.KeepalivePing(clientTsUs = 987654321L),
        )

        messages.forEachIndexed { idx, message ->
            val seq = (idx + 1).toLong()
            val encoded = SbspCodec.encodeMessage(message, seq = seq)
            val decoded = SbspCodec.readEnvelope(ByteArrayInputStream(encoded))
            assertEquals(seq, decoded.seq)
            assertEquals(message, decoded.message)
        }
    }

    @Test
    fun `enforces 64 KiB control cap and 16 MiB video cap before allocation`() {
        // Control header claiming 65,537 bytes (exceeds 64 KiB)
        val oversizeControlHeader = SbspCodec.encodeHeader(
            SbspFrameHeader(
                msgType = SbspProtocol.MSG_SET_CLIPBOARD,
                flags = 0,
                payloadLen = SbspProtocol.MAX_CONTROL_PAYLOAD_BYTES + 1,
                seq = 1L,
            ),
        )
        assertThrows(SbspProtocolException::class.java) {
            SbspCodec.decodeHeader(oversizeControlHeader)
        }

        // Video header claiming 16 MiB + 1 byte
        val oversizeVideoHeader = SbspCodec.encodeHeader(
            SbspFrameHeader(
                msgType = SbspProtocol.MSG_VIDEO_FRAME,
                flags = 0,
                payloadLen = SbspProtocol.MAX_VIDEO_PAYLOAD_BYTES + 1,
                seq = 2L,
            ),
        )
        assertThrows(SbspProtocolException::class.java) {
            SbspCodec.decodeHeader(oversizeVideoHeader)
        }

        // INPUT_TEXT > 4096 bytes rejected
        assertThrows(SbspProtocolException::class.java) {
            SbspCodec.encodeMessage(SbspMessage.InputText("a".repeat(4097)), seq = 3L)
        }
    }

    @Test
    fun `stream JSON golden valid and invalid fixtures match StreamContractDtos`() {
        val createReq = json.decodeFromString<CreateStreamSessionRequest>(
            readJsonFixture("valid/stream-create-request.json"),
        )
        assertEquals(emptyList<String>(), createReq.validate())
        assertEquals(StreamCodec.H264, createReq.codec)
        assertEquals(60, createReq.maxFps)
        assertEquals(createReq, json.decodeFromString<CreateStreamSessionRequest>(json.encodeToString(createReq)))

        val readyResp = json.decodeFromString<StreamSessionResponse>(
            readJsonFixture("valid/stream-session-response.json"),
        )
        assertEquals(emptyList<String>(), readyResp.validate())
        assertEquals(StreamSessionState.READY, readyResp.state)
        assertEquals(StreamBackendMode.SHIZUKU_SCRCPY, readyResp.backend)
        assertEquals(43, readyResp.streamToken!!.length)

        val consentResp = json.decodeFromString<StreamSessionResponse>(
            readJsonFixture("valid/stream-awaiting-consent.json"),
        )
        assertEquals(emptyList<String>(), consentResp.validate())
        assertEquals(StreamSessionState.AWAITING_DEVICE_CONSENT, consentResp.state)
        assertNull(consentResp.streamToken)

        val badProto = json.decodeFromString<StreamSessionResponse>(
            readJsonFixture("invalid/stream-bad-protocol-const.json"),
        )
        assertTrue(badProto.validate().any { it.contains("sbsp/2") })

        val badToken = json.decodeFromString<StreamSessionResponse>(
            readJsonFixture("invalid/stream-bad-token-length.json"),
        )
        assertTrue(badToken.validate().any { it.contains("stream_token") })
    }
}
