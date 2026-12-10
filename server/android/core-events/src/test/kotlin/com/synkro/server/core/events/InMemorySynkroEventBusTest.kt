package com.synkro.server.core.events

import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.events.contract.WsTopic
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Unit tests for Task S-05: monotonic seq, 500-event ring buffer, topic filtering,
 * and gap detection on buffer overflow or server restart.
 */
class InMemorySynkroEventBusTest {

    @Test
    fun `publishes monotonically increasing seq and replays missed events in order`() = runTest {
        val bus = InMemorySynkroEventBus(capacity = 500)
        repeat(5) { idx ->
            val env = bus.publish(
                type = WsEventTypes.BATTERY_CHANGED,
                topic = WsTopic.BATTERY,
                payload = buildJsonObject { put("level_percent", 90 - idx) },
            )
            assertEquals((idx + 1).toLong(), env.seq)
        }

        val replay = bus.replayFrom(resumeFromSeq = 2L)
        assertTrue(replay is ReplayResult.Replayed)
        val events = (replay as ReplayResult.Replayed).events
        assertEquals(listOf(3L, 4L, 5L), events.map { it.envelope.seq })
    }

    @Test
    fun `applies topic filtering during replay while preserving system events`() = runTest {
        val bus = InMemorySynkroEventBus(capacity = 10)
        bus.publish(WsEventTypes.BATTERY_CHANGED, WsTopic.BATTERY, buildJsonObject {})
        bus.publish(WsEventTypes.SMS_RECEIVED, WsTopic.SMS, buildJsonObject {})
        bus.publish(WsEventTypes.CAPABILITY_CHANGED, WsTopic.CAPABILITIES, buildJsonObject {})
        bus.publish(WsEventTypes.NOTIFICATION_POSTED, WsTopic.NOTIFICATIONS, buildJsonObject {})

        val replay = bus.replayFrom(
            resumeFromSeq = 1L,
            topics = setOf(WsTopic.SMS, WsTopic.NOTIFICATIONS),
        )
        assertTrue(replay is ReplayResult.Replayed)
        val events = (replay as ReplayResult.Replayed).events
        assertEquals(listOf(2L, 4L), events.map { it.envelope.seq })
        assertEquals(listOf(WsEventTypes.SMS_RECEIVED, WsEventTypes.NOTIFICATION_POSTED), events.map { it.envelope.type })
    }

    @Test
    fun `detects gap when ring buffer overflows past resumeFromSeq`() = runTest {
        val bus = InMemorySynkroEventBus(capacity = 5)
        repeat(8) { idx ->
            bus.publish(
                type = WsEventTypes.BATTERY_CHANGED,
                topic = WsTopic.BATTERY,
                payload = buildJsonObject { put("seq_hint", idx + 1) },
            )
        }
        // Buffer holds seq 4, 5, 6, 7, 8.
        // Resuming from 3 needs seq 4 -> available!
        val exactEdge = bus.replayFrom(resumeFromSeq = 3L)
        assertTrue(exactEdge is ReplayResult.Replayed)
        assertEquals(listOf(4L, 5L, 6L, 7L, 8L), (exactEdge as ReplayResult.Replayed).events.map { it.envelope.seq })

        // Resuming from 2 needs seq 3 -> evicted -> gap!
        val gap = bus.replayFrom(resumeFromSeq = 2L)
        assertTrue(gap is ReplayResult.GapDetected)
        gap as ReplayResult.GapDetected
        assertEquals(4L, gap.oldestAvailableSeq)
        assertEquals(8L, gap.currentSeq)
    }

    @Test
    fun `detects gap when resumeFromSeq exceeds currentSeq after server restart`() = runTest {
        val bus = InMemorySynkroEventBus(capacity = 500)
        val gapEmpty = bus.replayFrom(resumeFromSeq = 42L)
        assertTrue(gapEmpty is ReplayResult.GapDetected)

        bus.publish(WsEventTypes.BATTERY_CHANGED, WsTopic.BATTERY, buildJsonObject {})
        val gapAhead = bus.replayFrom(resumeFromSeq = 10L)
        assertTrue(gapAhead is ReplayResult.GapDetected)
    }

    @Test
    fun `returns None for resumeFromSeq 0 or negative`() = runTest {
        val bus = InMemorySynkroEventBus(capacity = 500)
        bus.publish(WsEventTypes.BATTERY_CHANGED, WsTopic.BATTERY, buildJsonObject {})
        assertEquals(ReplayResult.None, bus.replayFrom(0L))
        assertEquals(ReplayResult.None, bus.replayFrom(-1L))
    }
}
