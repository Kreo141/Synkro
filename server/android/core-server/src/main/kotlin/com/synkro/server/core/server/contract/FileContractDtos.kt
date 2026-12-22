package com.synkro.server.core.server.contract

import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * Canonical Remote File Management DTOs strictly conforming to
 * `shared/schemas/file.schema.json` and `shared/contracts/openapi.yaml` (`contracts-v1.0.0`, Tasks S-18 & S-19).
 */
@Serializable
enum class StorageAccessMode {
    @SerialName("all_files")
    ALL_FILES,

    @SerialName("saf")
    SAF,

    @SerialName("legacy")
    LEGACY,
}

@Serializable
data class StorageRoot(
    @SerialName("root_id")
    val rootId: String,
    val label: String,
    @SerialName("access_mode")
    val accessMode: StorageAccessMode,
    val writable: Boolean,
    @SerialName("total_bytes")
    val totalBytes: Long,
    @SerialName("free_bytes")
    val freeBytes: Long,
    @SerialName("restricted_paths")
    val restrictedPaths: List<String> = emptyList(),
)

@Serializable
data class StorageRootListResponse(
    val items: List<StorageRoot>,
)

@Serializable
enum class FileEntryType {
    @SerialName("file")
    FILE,

    @SerialName("directory")
    DIRECTORY,

    @SerialName("symlink")
    SYMLINK,
}

@Serializable
data class FileEntry(
    @SerialName("root_id")
    val rootId: String,
    val path: String,
    val name: String,
    val type: FileEntryType,
    @SerialName("size_bytes")
    val sizeBytes: Long,
    @SerialName("mime_type")
    val mimeType: String? = null,
    @SerialName("modified_at")
    val modifiedAt: String,
    val readable: Boolean,
    val writable: Boolean,
    @SerialName("os_restricted")
    val osRestricted: Boolean,
    val sha256: String? = null,
)

@Serializable
data class FileListResponse(
    @SerialName("root_id")
    val rootId: String,
    val path: String,
    val items: List<FileEntry>,
    @SerialName("next_cursor")
    val nextCursor: String? = null,
    @SerialName("has_more")
    val hasMore: Boolean,
)

@Serializable
data class MkdirRequest(
    @SerialName("root_id")
    val rootId: String,
    val path: String,
) {
    fun validate() {
        val bad = mutableListOf<String>()
        if (rootId.isBlank()) bad.add("root_id")
        if (path.isBlank()) bad.add("path")
        if (bad.isNotEmpty()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.BadRequest,
                code = ErrorCodes.VALIDATION_ERROR,
                category = ErrorCategory.VALIDATION,
                message = "Invalid mkdir request: ${bad.joinToString(", ")}.",
                details = buildJsonObject {
                    put("fields", buildJsonArray { bad.forEach { add(JsonPrimitive(it)) } })
                },
                retryable = false,
            )
        }
    }
}

@Serializable
data class MoveFileRequest(
    @SerialName("root_id")
    val rootId: String,
    @SerialName("source_path")
    val sourcePath: String,
    @SerialName("destination_path")
    val destinationPath: String,
    val overwrite: Boolean = false,
) {
    fun validate() {
        val bad = mutableListOf<String>()
        if (rootId.isBlank()) bad.add("root_id")
        if (sourcePath.isBlank()) bad.add("source_path")
        if (destinationPath.isBlank()) bad.add("destination_path")
        if (bad.isNotEmpty()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.BadRequest,
                code = ErrorCodes.VALIDATION_ERROR,
                category = ErrorCategory.VALIDATION,
                message = "Invalid move request: ${bad.joinToString(", ")}.",
                details = buildJsonObject {
                    put("fields", buildJsonArray { bad.forEach { add(JsonPrimitive(it)) } })
                },
                retryable = false,
            )
        }
    }
}

@Serializable
data class InitUploadRequest(
    @SerialName("root_id")
    val rootId: String,
    val path: String,
    @SerialName("total_size")
    val totalSize: Long,
    val sha256: String,
    val overwrite: Boolean = false,
) {
    fun validate() {
        val bad = mutableListOf<String>()
        if (rootId.isBlank()) bad.add("root_id")
        if (path.isBlank()) bad.add("path")
        if (totalSize < 0L) bad.add("total_size")
        if (!SHA256_REGEX.matches(sha256)) bad.add("sha256")
        if (bad.isNotEmpty()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.BadRequest,
                code = ErrorCodes.VALIDATION_ERROR,
                category = ErrorCategory.VALIDATION,
                message = "Invalid upload init request: ${bad.joinToString(", ")}.",
                details = buildJsonObject {
                    put("fields", buildJsonArray { bad.forEach { add(JsonPrimitive(it)) } })
                },
                retryable = false,
            )
        }
    }

    companion object {
        val SHA256_REGEX: Regex = Regex("^[0-9a-f]{64}$")
    }
}

@Serializable
data class UploadSession(
    @SerialName("upload_id")
    val uploadId: String,
    @SerialName("root_id")
    val rootId: String,
    val path: String,
    @SerialName("total_size")
    val totalSize: Long,
    val offset: Long,
    @SerialName("remaining_bytes")
    val remainingBytes: Long,
    @SerialName("chunk_size_bytes")
    val chunkSizeBytes: Int,
    @SerialName("expires_at")
    val expiresAt: String,
)

@Serializable
data class CompleteUploadResponse(
    @SerialName("upload_id")
    val uploadId: String,
    val file: FileEntry,
    @SerialName("verified_sha256")
    val verifiedSha256: String,
)
