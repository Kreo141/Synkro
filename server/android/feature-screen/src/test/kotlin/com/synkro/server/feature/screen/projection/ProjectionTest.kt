package com.synkro.server.feature.screen.projection

import com.synkro.server.core.server.contract.CreateStreamSessionRequest
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.StreamCodec
import com.synkro.server.core.server.http.SynkroApiException
import com.synkro.server.core.server.stream.SbspCodec
import com.synkro.server.core.server.stream.SbspMessage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class ProjectionTest {
    @Test
    fun alignedFrameFitsBothOrientationsWithoutUpscaling() {
        assertEquals(FrameSize(576, 1280), FrameSize(1080, 2400).fit(1280, 16, 16))
        assertEquals(FrameSize(1280, 576), FrameSize(2400, 1080).fit(1280, 16, 16))
        assertEquals(FrameSize(720, 1280), FrameSize(720, 1280).fit(1920, 2, 2))
        for (limit in listOf(360, 854, 1280, 1920, 4096)) {
            val frame = FrameSize(1080, 2436).fit(limit, 8, 16)
            assertEquals(0, frame.width % 8)
            assertEquals(0, frame.height % 16)
            assertTrue(frame.width <= minOf(limit, 1080))
            assertTrue(frame.height <= minOf(limit, 2436))
        }
    }

    @Test
    fun inputRequiresCurrentFullDisplayWithMatchingRotationAndPower() {
        val size = FrameSize(1080, 2400)
        val phone = PhoneDisplay(size, 0, 460, true)
        assertTrue(phone.matches(null, phone)) // pre-34
        assertTrue(phone.matches(size, phone))
        assertFalse(phone.matches(size, null))
        assertFalse(phone.matches(FrameSize(720, 960), phone))
        assertFalse(phone.matches(size, phone.copy(rotation = 2)))
        val off = phone.copy(screenOn = false)
        assertFalse(off.matches(size, off))
    }

    @Test
    fun screenPowerAndEncoderFailuresHaveCanonicalErrorsBeforeConsent() {
        requireScreenOn(null)
        requireScreenOn(false)
        val unavailable = assertThrows(SynkroApiException::class.java) { requireScreenOn(true) }
        assertEquals(ErrorCodes.PRIVILEGE_REQUIRED, unavailable.code)
        for (codec in StreamCodec.entries) {
            val error = assertThrows(SynkroApiException::class.java) {
                selectEncoder(emptyMap(), CreateStreamSessionRequest(codec = codec), FrameSize(720, 1280), 0)
            }
            assertEquals(ErrorCodes.ENCODER_UNAVAILABLE, error.code)
            assertTrue(error.retryable)
        }
    }

    @Test
    fun annexBCodecDataAndKeyframeSurviveSbspFraming() {
        val avcSps = byteArrayOf(0, 0, 0, 1, 103, 66, 0, 30)
        val pps = byteArrayOf(0, 0, 1, 104, 1)
        assertSame(avcSps, annexB(avcSps))
        assertSame(pps, annexB(pps))
        assertArrayEquals(avcSps, annexB(byteArrayOf(103, 66, 0, 30)))
        val data = annexB(byteArrayOf(0, 0, 0, 2, 101, 3, 0, 0, 0, 2, 101, 4))
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 101, 3, 0, 0, 0, 1, 101, 4), data)
        val config = SbspMessage.VideoConfig(1280, 720, 1, 1, extradata = avcSps + pps)
        val frame = SbspMessage.VideoFrame(1234L, data, isKeyframe = true)
        val wire = ByteArrayInputStream(SbspCodec.encodeMessage(config, 1) + SbspCodec.encodeMessage(frame, 2))
        assertEquals(config, SbspCodec.readEnvelope(wire).message)
        assertEquals(frame, SbspCodec.readEnvelope(wire).message)
    }
}
