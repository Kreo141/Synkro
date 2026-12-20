package com.synkro.server.feature.screen.accessibility

import com.synkro.server.core.server.stream.SbspMessage
import com.synkro.server.core.server.stream.SbspProtocol

internal data class Pixel(val x: Float, val y: Float)

/**
 * Android consumes a complete stroke, not individual mouse samples. Keep one bounded path until
 * UP. A cancelled or stale path must never tap a different target after rotation or reconnection.
 */
internal class PointerGestures {
    private data class Stroke(
        val down: SbspMessage.InputTouch,
        val startedMs: Long,
        val points: MutableList<Pixel>,
    )

    private var active: Stroke? = null

    fun reset() {
        active = null
    }

    fun touch(
        event: SbspMessage.InputTouch,
        width: Int,
        height: Int,
        nowMs: Long,
        dispatch: (List<Pixel>, Long) -> Boolean,
    ): Int {
        if (event.action == CANCEL) {
            reset()
            return SbspProtocol.INPUT_ACK_OK
        }
        val stroke = active
        if (stroke != null && stroke.down.pointerId != event.pointerId) {
            reset()
            return SbspProtocol.INPUT_ACK_UNSUPPORTED_IN_FALLBACK
        }
        val point = map(event.x, event.y, event.width, event.height, width, height)
        if (point == null || event.action != DOWN && event.action != UP && event.action != MOVE) {
            reset()
            return SbspProtocol.INPUT_ACK_INJECT_FAILED
        }
        if (event.action == DOWN) {
            active = Stroke(event, nowMs, mutableListOf(point))
            return SbspProtocol.INPUT_ACK_OK
        }
        if (stroke == null || stroke.down.width != event.width || stroke.down.height != event.height) {
            reset()
            return SbspProtocol.INPUT_ACK_INJECT_FAILED
        }
        if (point != stroke.points.last()) {
            if (stroke.points.size >= MAX_POINTS) {
                // Decimate older moves, retaining the origin and room for the final release.
                var index = 0
                stroke.points.removeAll { index++ % 2 == 1 }
            }
            stroke.points.add(point)
        }
        if (event.action == MOVE) return SbspProtocol.INPUT_ACK_OK

        reset()
        val duration = (nowMs - stroke.startedMs).coerceIn(20L, 1_500L)
        return if (dispatch(stroke.points, duration)) SbspProtocol.INPUT_ACK_OK else SbspProtocol.INPUT_ACK_INJECT_FAILED
    }

    fun scroll(
        event: SbspMessage.InputScroll,
        width: Int,
        height: Int,
        dispatch: (List<Pixel>, Long) -> Boolean,
    ): Int {
        val cursor = map(event.x, event.y, event.width, event.height, width, height)
            ?: return SbspProtocol.INPUT_ACK_INJECT_FAILED
        if (event.hScroll !in -1f..1f || event.vScroll !in -1f..1f) return SbspProtocol.INPUT_ACK_INJECT_FAILED
        if (event.hScroll == 0f && event.vScroll == 0f) return SbspProtocol.INPUT_ACK_OK

        // Shift the entire swipe inwards at display edges to keep the requested distance.
        val dx = event.hScroll * (width - 1) * 0.15f
        val dy = event.vScroll * (height - 1) * 0.15f
        val start = Pixel(
            cursor.x.coerceIn(maxOf(0f, -dx), minOf(width - 1f, width - 1f - dx)),
            cursor.y.coerceIn(maxOf(0f, -dy), minOf(height - 1f, height - 1f - dy)),
        )
        val end = Pixel(start.x + dx, start.y + dy)
        return if (dispatch(listOf(start, end), 100L)) SbspProtocol.INPUT_ACK_OK else SbspProtocol.INPUT_ACK_INJECT_FAILED
    }

    private fun map(x: Int, y: Int, videoW: Int, videoH: Int, width: Int, height: Int): Pixel? {
        if (x !in 0 until videoW || y !in 0 until videoH || videoW < 2 || videoH < 2 || width < 2 || height < 2) {
            return null
        }
        return Pixel(x * (width - 1f) / (videoW - 1), y * (height - 1f) / (videoH - 1))
    }

    private companion object {
        const val DOWN = 0
        const val UP = 1
        const val MOVE = 2
        const val CANCEL = 3
        const val MAX_POINTS = 256
    }
}
