package com.synkro.server.core.server.contract

/**
 * Immutable protocol and contract constants aligned with contracts-v1.0.0
 * (shared/contracts/VERSIONING.md, shared/contracts/openapi.yaml).
 */
object ContractConstants {
    const val CONTRACT_VERSION: String = "1.0.0"
    const val SUPPORTED_MAJOR_VERSION: Int = 1
    val SUPPORTED_MAJOR_VERSIONS: List<Int> = listOf(SUPPORTED_MAJOR_VERSION)

    const val DEFAULT_HTTPS_PORT: Int = 8443
    const val DEFAULT_STREAM_PORT: Int = 8444

    const val API_V1_PREFIX: String = "/api/v1"
    const val WS_V1_EVENTS_PATH: String = "/ws/v1/events"

    const val HEADER_PROTOCOL_VERSION: String = "X-Synkro-Protocol-Version"
    const val HEADER_CONTRACT_VERSION: String = "X-Synkro-Contract-Version"
    const val HEADER_SERVER_VERSION: String = "X-Synkro-Server-Version"
    const val HEADER_CLIENT_VERSION: String = "X-Synkro-Client-Version"
    const val HEADER_REQUEST_ID: String = "X-Request-Id"
}
