package com.synkro.server.core.server.contract

import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * Canonical Remote Debugging & Command Execution DTOs strictly conforming to
 * `shared/schemas/command.schema.json` and `shared/contracts/openapi.yaml` (`contracts-v1.0.0`, Task S-20).
 */
@Serializable
enum class CommandPrivilege {
    @SerialName("standard")
    STANDARD,

    @SerialName("shizuku")
    SHIZUKU,
}

@Serializable
enum class CommandRiskTier {
    @SerialName("readonly")
    READONLY,

    @SerialName("mutating")
    MUTATING,

    @SerialName("arbitrary")
    ARBITRARY,
}

@Serializable
data class CommandTemplate(
    @SerialName("template_id")
    val templateId: String,
    val name: String,
    val description: String,
    val privilege: CommandPrivilege,
    @SerialName("risk_tier")
    val riskTier: CommandRiskTier,
    @SerialName("allowed_now")
    val allowedNow: Boolean,
    @SerialName("args_schema")
    val argsSchema: JsonObject? = null,
)

@Serializable
data class CommandPolicy(
    @SerialName("readonly_enabled")
    val readonlyEnabled: Boolean,
    @SerialName("mutating_enabled")
    val mutatingEnabled: Boolean,
    @SerialName("arbitrary_shell_enabled")
    val arbitraryShellEnabled: Boolean,
)

@Serializable
data class CommandCatalogResponse(
    val policy: CommandPolicy,
    val templates: List<CommandTemplate>,
)

@Serializable
enum class CommandExecutionMode {
    @SerialName("template")
    TEMPLATE,

    @SerialName("shell")
    SHELL,
}

@Serializable
data class ExecuteCommandRequest(
    val mode: CommandExecutionMode,
    @SerialName("template_id")
    val templateId: String? = null,
    @SerialName("template_args")
    val templateArgs: JsonObject = buildJsonObject {},
    val command: String? = null,
    @SerialName("timeout_ms")
    val timeoutMs: Long = 30_000L,
    @SerialName("max_output_bytes")
    val maxOutputBytes: Int = 1_048_576,
    @SerialName("stream_output")
    val streamOutput: Boolean = false,
) {
    fun validate() {
        val bad = mutableListOf<String>()
        if (timeoutMs !in 1_000L..300_000L) bad.add("timeout_ms")
        if (maxOutputBytes !in 1_024..4_194_304) bad.add("max_output_bytes")
        when (mode) {
            CommandExecutionMode.TEMPLATE -> {
                if (templateId.isNullOrBlank()) bad.add("template_id")
            }
            CommandExecutionMode.SHELL -> {
                if (command.isNullOrBlank() || command.length > 2048) bad.add("command")
            }
        }
        if (bad.isNotEmpty()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.BadRequest,
                code = ErrorCodes.VALIDATION_ERROR,
                category = ErrorCategory.VALIDATION,
                message = "Invalid command execution request: ${bad.joinToString(", ")}.",
                details = buildJsonObject {
                    put("fields", buildJsonArray { bad.forEach { add(JsonPrimitive(it)) } })
                },
                retryable = false,
            )
        }
    }
}

@Serializable
enum class CommandJobStatus {
    @SerialName("running")
    RUNNING,

    @SerialName("completed")
    COMPLETED,

    @SerialName("timed_out")
    TIMED_OUT,

    @SerialName("canceled")
    CANCELED,

    @SerialName("failed")
    FAILED,
}

@Serializable
data class CommandJob(
    @SerialName("command_id")
    val commandId: String,
    val status: CommandJobStatus,
    @SerialName("exit_code")
    val exitCode: Int? = null,
    val stdout: String? = null,
    val stderr: String? = null,
    val truncated: Boolean = false,
    @SerialName("duration_ms")
    val durationMs: Long? = null,
    @SerialName("started_at")
    val startedAt: String,
    @SerialName("completed_at")
    val completedAt: String? = null,
)

@Serializable
enum class CommandOutputStream {
    @SerialName("stdout")
    STDOUT,

    @SerialName("stderr")
    STDERR,
}

@Serializable
data class CommandOutputEvent(
    @SerialName("command_id")
    val commandId: String,
    val stream: CommandOutputStream,
    val chunk: String,
    @SerialName("offset_bytes")
    val offsetBytes: Long,
    val truncated: Boolean,
)

@Serializable
data class CommandCompletedEvent(
    @SerialName("command_id")
    val commandId: String,
    @SerialName("exit_code")
    val exitCode: Int? = null,
    val status: CommandJobStatus,
    @SerialName("duration_ms")
    val durationMs: Long,
    val truncated: Boolean,
)
