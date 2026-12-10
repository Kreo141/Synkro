package com.synkro.server.core.events

import com.synkro.server.core.events.contract.WsEnvelope
import com.synkro.server.core.events.contract.WsTopic
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.json.JsonObject
import java.time.Clock
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Thread-safe in-memory real-time event bus with monotonic sequence numbers and a bounded
 * 500-event ring buffer for WebSocket reconnect replay (Task S-05).
 */
class InMemorySynkroEventBus(
    private val capacity: Int = DEFAULT_RING_BUFFER_CAPACITY,
    private val clock: Clock = Clock.systemUTC(),
) : SynkroEventBus {
    init {
        require(capacity > 0) { "Ring buffer capacity must be > 0" }
    }

    private val lock = Any()
    private var seqCounter: Long = 0L
    private val ringBuffer = ArrayDeque<PublishedEvent>(capacity)

    private val _events = MutableSharedFlow<PublishedEvent>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    override val events: SharedFlow<PublishedEvent> = _events.asSharedFlow()

    override suspend fun publish(
        type: String,
        topic: WsTopic?,
        payload: JsonObject,
        correlationId: String?,
    ): WsEnvelope {
        val published = synchronized(lock) {
            val nextSeq = ++seqCounter
            val envelope = WsEnvelope(
                id = "evt_${UUID.randomUUID().toString().replace("-", "")}",
                type = type,
                seq = nextSeq,
                timestamp = DateTimeFormatter.ISO_INSTANT.format(clock.instant()),
                correlationId = correlationId,
                payload = payload,
            )
            val event = PublishedEvent(topic = topic, envelope = envelope)
            if (ringBuffer.size >= capacity) {
                ringBuffer.removeFirst()
            }
            ringBuffer.addLast(event)
            event
        }
        _events.emit(published)
        return published.envelope
    }

    override fun replaySince(resumeFromSeq: Long): ReplayResult =
        replayFrom(resumeFromSeq = resumeFromSeq, topics = null)

    override fun replayFrom(
        resumeFromSeq: Long,
        topics: Set<WsTopic>?,
    ): ReplayResult {
        if (resumeFromSeq <= 0L) {
            return ReplayResult.None
        }

        return synchronized(lock) {
            val latest = seqCounter
            if (latest == 0L || resumeFromSeq > latest) {
                return@synchronized ReplayResult.GapDetected(
                    oldestAvailableSeq = ringBuffer.firstOrNull()?.envelope?.seq,
                    currentSeq = latest,
                )
            }
            if (resumeFromSeq == latest) {
                return@synchronized ReplayResult.Replayed(emptyList())
            }

            val oldestSeq = ringBuffer.firstOrNull()?.envelope?.seq
                ?: return@synchronized ReplayResult.GapDetected(
                    oldestAvailableSeq = null,
                    currentSeq = latest,
                )

            val firstNeededSeq = resumeFromSeq + 1L
            if (firstNeededSeq < oldestSeq) {
                return@synchronized ReplayResult.GapDetected(
                    oldestAvailableSeq = oldestSeq,
                    currentSeq = latest,
                )
            }

            val missed = ringBuffer.filter { event ->
                val seq = event.envelope.seq ?: return@filter false
                val topicMatches = topics == null || event.topic == null || event.topic in topics
                seq > resumeFromSeq && topicMatches
            }
            ReplayResult.Replayed(missed)
        }
    }

    override fun currentSeq(): Long = synchronized(lock) { seqCounter }

    companion object {
        const val DEFAULT_RING_BUFFER_CAPACITY: Int = 500
    }
}
