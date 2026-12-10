package com.synkro.server.core.events

import com.synkro.server.core.events.contract.WsEnvelope
import com.synkro.server.core.events.contract.WsTopic
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.serialization.json.JsonObject

/**
 * Contract interface for the Synkro real-time event bus and 500-event replay ring buffer.
 * Full implementation is scheduled for Task S-05.
 */
interface SynkroEventBus {
    val events: SharedFlow<PublishedEvent>

    suspend fun publish(
        type: String,
        topic: WsTopic?,
        payload: JsonObject,
        correlationId: String? = null,
    ): WsEnvelope

    fun replaySince(resumeFromSeq: Long): ReplayResult

    fun replayFrom(
        resumeFromSeq: Long,
        topics: Set<WsTopic>? = null,
    ): ReplayResult

    fun currentSeq(): Long
}

data class PublishedEvent(
    val topic: WsTopic?,
    val envelope: WsEnvelope,
)

sealed interface ReplayResult {
    data object None : ReplayResult

    data class Replayed(
        val events: List<PublishedEvent>,
    ) : ReplayResult

    data class GapDetected(
        val oldestAvailableSeq: Long?,
        val currentSeq: Long,
    ) : ReplayResult
}
