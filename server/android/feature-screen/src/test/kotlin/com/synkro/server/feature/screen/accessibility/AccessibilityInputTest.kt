package com.synkro.server.feature.screen.accessibility

import com.synkro.server.core.server.stream.SbspMessage
import com.synkro.server.core.server.stream.SbspProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityInputTest {
    private val gestures = PointerGestures()
    private val paths = mutableListOf<List<Pixel>>()
    private var duration = 0L
    private val down = SbspMessage.InputTouch(0, 1L, 100, 200, 540, 1200, 65535, 1)
    private val up = down.copy(action = 1)

    private fun dispatch(points: List<Pixel>, durationMs: Long): Boolean {
        paths.add(points)
        duration = durationMs
        return true
    }

    private fun touch(input: SbspMessage.InputTouch, nowMs: Long = 0) =
        gestures.touch(input, 1080, 2400, nowMs, ::dispatch)

    @Test
    fun unboundServiceOffersNoInput() {
        assertEquals(0, AccessibilityInput().capabilities)
    }

    @Test
    fun tapAndLongPressKeepPositionAndBoundDuration() {
        assertEquals(SbspProtocol.INPUT_ACK_OK, touch(down))
        assertTrue(paths.isEmpty())
        assertEquals(SbspProtocol.INPUT_ACK_OK, touch(up))
        assertEquals(20L, duration)
        val point = paths.single().single()
        assertEquals(200f, point.x, 1f)
        assertEquals(400f, point.y, 1f)

        touch(down)
        touch(up, 800)
        assertEquals(800L, duration)
        touch(down)
        touch(up, 30000)
        assertEquals(1500L, duration)
    }

    @Test
    fun dragPreservesEndpointsUnderMoveFlood() {
        touch(down.copy(x = 0, y = 0))
        repeat(10000) { touch(down.copy(action = 2, x = it % 540)) }
        assertEquals(SbspProtocol.INPUT_ACK_OK, touch(up.copy(x = 539, y = 1199), 400))
        val points = paths.single()
        assertTrue(points.size in 2..256)
        assertEquals(Pixel(0f, 0f), points.first())
        assertEquals(Pixel(1079f, 2399f), points.last())
    }

    @Test
    fun cancelledRotatedOutOfRangeAndOverlappingPointersNeverInject() {
        touch(down)
        touch(down.copy(action = 3))
        assertEquals(SbspProtocol.INPUT_ACK_INJECT_FAILED, touch(up))
        touch(down)
        assertEquals(SbspProtocol.INPUT_ACK_INJECT_FAILED, touch(up.copy(width = 1200, height = 540)))
        touch(down)
        assertEquals(SbspProtocol.INPUT_ACK_INJECT_FAILED, touch(up.copy(x = 540)))
        touch(down)
        assertEquals(SbspProtocol.INPUT_ACK_UNSUPPORTED_IN_FALLBACK, touch(down.copy(pointerId = 2)))
        assertEquals(SbspProtocol.INPUT_ACK_INJECT_FAILED, touch(up))
        touch(down)
        gestures.reset()
        assertEquals(SbspProtocol.INPUT_ACK_INJECT_FAILED, touch(up))
        assertTrue(paths.isEmpty())
    }

    @Test
    fun wheelSwipeStaysInBoundsAndRejectsMalformedStepsAndDispatchFailure() {
        val wheel = SbspMessage.InputScroll(1199, 0, 1200, 540, 1f, -1f)
        assertEquals(SbspProtocol.INPUT_ACK_OK, gestures.scroll(wheel, 2400, 1080, ::dispatch))
        val points = paths.single()
        assertTrue(points.all { it.x in 0f..2399f && it.y in 0f..1079f })
        assertTrue(points.first().x < points.last().x && points.first().y > points.last().y)
        assertEquals(SbspProtocol.INPUT_ACK_INJECT_FAILED, gestures.scroll(wheel, 2400, 1080) { _, _ -> false })
        assertEquals(
            SbspProtocol.INPUT_ACK_INJECT_FAILED,
            gestures.scroll(wheel.copy(vScroll = Float.NaN), 2400, 1080, ::dispatch),
        )
        assertEquals(1, paths.size)
    }

    @Test
    fun insertsUtf8AtCaretOrSelectionWithoutErasingUnselectedText() {
        assertEquals(TextEdit("aβc", 2), insertAtSelection("abc", 2, 1, "β"))
        assertEquals(TextEdit("a🌻b", 3), insertAtSelection("ab", 1, 1, "🌻"))
        assertEquals(TextEdit("abc", 3), insertAtSelection("ab", -1, -1, "c"))
    }
}
