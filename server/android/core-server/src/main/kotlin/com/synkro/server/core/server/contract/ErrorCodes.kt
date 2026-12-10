package com.synkro.server.core.server.contract

/**
 * Standard machine-readable error code catalog from shared/contracts/ERROR_HANDLING.md (v1.0.0).
 */
object ErrorCodes {
    // 2.1 Authentication & Pairing (category: "auth")
    const val AUTH_REQUIRED: String = "AUTH_REQUIRED"
    const val TOKEN_EXPIRED: String = "TOKEN_EXPIRED"
    const val TOKEN_INVALID: String = "TOKEN_INVALID"
    const val REFRESH_TOKEN_REVOKED: String = "REFRESH_TOKEN_REVOKED"
    const val CLIENT_REVOKED: String = "CLIENT_REVOKED"
    const val PAIRING_DISABLED: String = "PAIRING_DISABLED"
    const val PAIRING_CODE_INVALID: String = "PAIRING_CODE_INVALID"
    const val PAIRING_CODE_EXPIRED: String = "PAIRING_CODE_EXPIRED"
    const val PAIRING_REJECTED: String = "PAIRING_REJECTED"
    const val PAIRING_TIMEOUT: String = "PAIRING_TIMEOUT"
    const val PAIRING_LOCKED: String = "PAIRING_LOCKED"

    // 2.2 Permissions, Privileges & Policy
    const val PERMISSION_DENIED: String = "PERMISSION_DENIED"
    const val RESTRICTED_SETTING_LOCKED: String = "RESTRICTED_SETTING_LOCKED"
    const val PRIVILEGE_REQUIRED: String = "PRIVILEGE_REQUIRED"
    const val FEATURE_DISABLED_BY_OWNER: String = "FEATURE_DISABLED_BY_OWNER"
    const val COMMAND_POLICY_DISABLED: String = "COMMAND_POLICY_DISABLED"
    const val OS_PLATFORM_RESTRICTION: String = "OS_PLATFORM_RESTRICTION"

    // 2.3 Validation, Resource & Conflict Errors
    const val VALIDATION_ERROR: String = "VALIDATION_ERROR"
    const val INVALID_PROTOCOL_VERSION: String = "INVALID_PROTOCOL_VERSION"
    const val RESOURCE_NOT_FOUND: String = "RESOURCE_NOT_FOUND"
    const val PATH_OUTSIDE_ROOT: String = "PATH_OUTSIDE_ROOT"
    const val PATH_RESTRICTED_BY_OS: String = "PATH_RESTRICTED_BY_OS"
    const val FILE_ALREADY_EXISTS: String = "FILE_ALREADY_EXISTS"
    const val UPLOAD_OFFSET_MISMATCH: String = "UPLOAD_OFFSET_MISMATCH"
    const val CHECKSUM_MISMATCH: String = "CHECKSUM_MISMATCH"
    const val INSUFFICIENT_STORAGE: String = "INSUFFICIENT_STORAGE"
    const val NOTIFICATION_NOT_CLEARABLE: String = "NOTIFICATION_NOT_CLEARABLE"
    const val NOTIFICATION_ACTION_UNSUPPORTED: String = "NOTIFICATION_ACTION_UNSUPPORTED"
    const val STREAM_SESSION_ACTIVE: String = "STREAM_SESSION_ACTIVE"
    const val STREAM_CONSENT_DENIED: String = "STREAM_CONSENT_DENIED"
    const val STREAM_CONSENT_TIMEOUT: String = "STREAM_CONSENT_TIMEOUT"
    const val RADIO_SAFETY_BLOCKED: String = "RADIO_SAFETY_BLOCKED"

    // 2.4 Runtime, Execution & Transient Errors
    const val RATE_LIMITED: String = "RATE_LIMITED"
    const val COMMAND_TIMEOUT: String = "COMMAND_TIMEOUT"
    const val COMMAND_EXECUTION_FAILED: String = "COMMAND_EXECUTION_FAILED"
    const val LOCATION_DISABLED: String = "LOCATION_DISABLED"
    const val LOCATION_UNAVAILABLE: String = "LOCATION_UNAVAILABLE"
    const val SMS_SEND_FAILED: String = "SMS_SEND_FAILED"
    const val ENCODER_UNAVAILABLE: String = "ENCODER_UNAVAILABLE"
    const val INTERNAL_ERROR: String = "INTERNAL_ERROR"
}
