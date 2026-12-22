package com.synkro.server.core.server.http

import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.auth.authenticateBearer
import com.synkro.server.core.server.contract.CompleteUploadResponse
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.FileEntry
import com.synkro.server.core.server.contract.FileListResponse
import com.synkro.server.core.server.contract.InitUploadRequest
import com.synkro.server.core.server.contract.MkdirRequest
import com.synkro.server.core.server.contract.MoveFileRequest
import com.synkro.server.core.server.contract.StorageRootListResponse
import com.synkro.server.core.server.contract.UploadSession
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.io.InputStream
import java.io.OutputStream

/**
 * Streaming download handle returned by `FilesController.openDownload` for zero-buffering
 * RFC 9110 `Range` / `206 Partial Content` streaming (Task S-19).
 */
interface FileDownloadHandle {
    val fileName: String
    val totalSizeBytes: Long
    val mimeType: String
    val etag: String

    fun streamRange(startInclusive: Long, endInclusive: Long, out: OutputStream)
}

/**
 * Pure-JVM controller interface for `/api/v1/files*` routes (Tasks S-18 & S-19).
 */
interface FilesController {
    suspend fun listRoots(): StorageRootListResponse

    suspend fun listFiles(
        rootId: String,
        path: String,
        limit: Int,
        cursor: String?,
        sort: String,
    ): FileListResponse

    suspend fun statFile(
        rootId: String,
        path: String,
        computeSha256: Boolean,
    ): FileEntry

    suspend fun createDirectory(request: MkdirRequest): FileEntry

    suspend fun moveFile(request: MoveFileRequest): FileEntry

    suspend fun deleteFile(rootId: String, path: String, recursive: Boolean)

    suspend fun openDownload(rootId: String, path: String): FileDownloadHandle

    suspend fun initUpload(request: InitUploadRequest): UploadSession

    suspend fun getUploadStatus(uploadId: String): UploadSession

    suspend fun uploadChunk(
        uploadId: String,
        offset: Long,
        chunkSha256: String?,
        body: InputStream,
    ): UploadSession

    suspend fun completeUpload(uploadId: String): CompleteUploadResponse

    suspend fun abortUpload(uploadId: String)
}

/**
 * Parses a single RFC 9110 `Range: bytes=<start>-<end>` header against `totalSize`.
 * Returns `null` if no Range header was supplied, or throws `416` if unsatisfiable/malformed.
 */
internal fun parseHttpByteRange(rawHeader: String?, totalSize: Long): LongRange? {
    if (rawHeader.isNullOrBlank()) return null
    val trimmed = rawHeader.trim()
    if (!trimmed.startsWith("bytes=", ignoreCase = true)) {
        throw rangeNotSatisfiable(totalSize)
    }
    val spec = trimmed.substring(6).trim()
    if (spec.contains(',') || !spec.contains('-')) {
        throw rangeNotSatisfiable(totalSize)
    }
    if (totalSize <= 0L) {
        throw rangeNotSatisfiable(0L)
    }
    val dashIdx = spec.indexOf('-')
    val startStr = spec.substring(0, dashIdx).trim()
    val endStr = spec.substring(dashIdx + 1).trim()

    val (start, end) = when {
        startStr.isEmpty() && endStr.isNotEmpty() -> {
            // Suffix range: bytes=-N
            val suffix = endStr.toLongOrNull()?.takeIf { it > 0L } ?: throw rangeNotSatisfiable(totalSize)
            val s = (totalSize - suffix).coerceAtLeast(0L)
            s to (totalSize - 1L)
        }
        startStr.isNotEmpty() && endStr.isEmpty() -> {
            val s = startStr.toLongOrNull() ?: throw rangeNotSatisfiable(totalSize)
            if (s < 0L || s >= totalSize) throw rangeNotSatisfiable(totalSize)
            s to (totalSize - 1L)
        }
        startStr.isNotEmpty() && endStr.isNotEmpty() -> {
            val s = startStr.toLongOrNull() ?: throw rangeNotSatisfiable(totalSize)
            val e = endStr.toLongOrNull() ?: throw rangeNotSatisfiable(totalSize)
            if (s < 0L || e < s || s >= totalSize) throw rangeNotSatisfiable(totalSize)
            s to e.coerceAtMost(totalSize - 1L)
        }
        else -> throw rangeNotSatisfiable(totalSize)
    }
    return start..end
}

private fun rangeNotSatisfiable(totalSize: Long): SynkroApiException = SynkroApiException(
    httpStatus = HttpStatusCode.RequestedRangeNotSatisfiable,
    code = ErrorCodes.VALIDATION_ERROR,
    category = ErrorCategory.VALIDATION,
    message = "Requested byte range is not satisfiable for file size $totalSize.",
    details = buildJsonObject {
        put("total_size", JsonPrimitive(totalSize))
    },
    retryable = false,
)

fun Route.configureFileRoutes(
    tokenService: TokenService,
    filesController: FilesController,
) {
    authenticateBearer(tokenService) {
        route("/files") {
            get("/roots") {
                call.respond(HttpStatusCode.OK, filesController.listRoots())
            }

            get {
                val rootId = call.request.queryParameters["root_id"]?.trim().orEmpty()
                val path = call.request.queryParameters["path"]?.trim().orEmpty().ifEmpty { "/" }
                if (rootId.isEmpty()) {
                    throw missingQueryField("root_id")
                }
                val limit = CursorCodec.parseLimit(call.request.queryParameters["limit"], defaultLimit = 200)
                val cursor = call.request.queryParameters["cursor"]
                val sort = call.request.queryParameters["sort"]?.trim()?.ifEmpty { "name" } ?: "name"
                if (sort !in setOf("name", "modified", "size")) {
                    throw invalidQueryField("sort", "Sort must be one of name, modified, or size.")
                }
                call.respond(
                    HttpStatusCode.OK,
                    filesController.listFiles(
                        rootId = rootId,
                        path = path,
                        limit = limit,
                        cursor = cursor,
                        sort = sort,
                    ),
                )
            }

            delete {
                val rootId = call.request.queryParameters["root_id"]?.trim().orEmpty()
                val path = call.request.queryParameters["path"]?.trim().orEmpty()
                if (rootId.isEmpty()) throw missingQueryField("root_id")
                if (path.isEmpty()) throw missingQueryField("path")
                val recursive = call.request.queryParameters["recursive"]?.equals("true", ignoreCase = true) ?: false
                filesController.deleteFile(rootId = rootId, path = path, recursive = recursive)
                call.respond(HttpStatusCode.NoContent)
            }

            get("/stat") {
                val rootId = call.request.queryParameters["root_id"]?.trim().orEmpty()
                val path = call.request.queryParameters["path"]?.trim().orEmpty()
                if (rootId.isEmpty()) throw missingQueryField("root_id")
                if (path.isEmpty()) throw missingQueryField("path")
                val computeSha256 =
                    call.request.queryParameters["compute_sha256"]?.equals("true", ignoreCase = true) ?: false
                call.respond(
                    HttpStatusCode.OK,
                    filesController.statFile(rootId = rootId, path = path, computeSha256 = computeSha256),
                )
            }

            post("/mkdir") {
                val request = call.receive<MkdirRequest>()
                request.validate()
                call.respond(HttpStatusCode.Created, filesController.createDirectory(request))
            }

            patch("/move") {
                val request = call.receive<MoveFileRequest>()
                request.validate()
                call.respond(HttpStatusCode.OK, filesController.moveFile(request))
            }

            get("/download") {
                val rootId = call.request.queryParameters["root_id"]?.trim().orEmpty()
                val path = call.request.queryParameters["path"]?.trim().orEmpty()
                if (rootId.isEmpty()) throw missingQueryField("root_id")
                if (path.isEmpty()) throw missingQueryField("path")

                val handle = filesController.openDownload(rootId = rootId, path = path)
                val rangeHeader = call.request.headers[HttpHeaders.Range]
                val byteRange = parseHttpByteRange(rangeHeader, handle.totalSizeBytes)

                call.response.header(HttpHeaders.AcceptRanges, "bytes")
                call.response.header(HttpHeaders.ETag, handle.etag)
                call.response.header("X-Synkro-File-Size", handle.totalSizeBytes.toString())

                val contentType = runCatching { ContentType.parse(handle.mimeType) }
                    .getOrDefault(ContentType.Application.OctetStream)

                if (byteRange != null) {
                    val contentLength = (byteRange.last - byteRange.first) + 1L
                    call.response.header(
                        HttpHeaders.ContentRange,
                        "bytes ${byteRange.first}-${byteRange.last}/${handle.totalSizeBytes}",
                    )
                    call.response.header(HttpHeaders.ContentLength, contentLength.toString())
                    call.respondOutputStream(
                        contentType = contentType,
                        status = HttpStatusCode.PartialContent,
                    ) {
                        handle.streamRange(byteRange.first, byteRange.last, this)
                    }
                } else {
                    call.response.header(HttpHeaders.ContentLength, handle.totalSizeBytes.toString())
                    call.respondOutputStream(
                        contentType = contentType,
                        status = HttpStatusCode.OK,
                    ) {
                        if (handle.totalSizeBytes > 0L) {
                            handle.streamRange(0L, handle.totalSizeBytes - 1L, this)
                        }
                    }
                }
            }

            route("/uploads") {
                post {
                    val request = call.receive<InitUploadRequest>()
                    request.validate()
                    call.respond(HttpStatusCode.Created, filesController.initUpload(request))
                }

                route("/{uploadId}") {
                    get {
                        val uploadId = call.parameters["uploadId"]?.trim().orEmpty()
                        if (uploadId.isEmpty()) throw missingQueryField("uploadId")
                        call.respond(HttpStatusCode.OK, filesController.getUploadStatus(uploadId))
                    }

                    patch {
                        val uploadId = call.parameters["uploadId"]?.trim().orEmpty()
                        if (uploadId.isEmpty()) throw missingQueryField("uploadId")
                        val offsetRaw = call.request.headers["X-Upload-Offset"]?.trim()
                        val offset = offsetRaw?.toLongOrNull()?.takeIf { it >= 0L }
                            ?: throw invalidQueryField("X-Upload-Offset", "Header X-Upload-Offset must be a non-negative integer.")
                        val chunkSha256 = call.request.headers["X-Chunk-Sha256"]?.trim()?.takeIf { it.isNotEmpty() }
                        if (chunkSha256 != null && !InitUploadRequest.SHA256_REGEX.matches(chunkSha256)) {
                            throw invalidQueryField("X-Chunk-Sha256", "Header X-Chunk-Sha256 must be a 64-char lowercase hex SHA-256.")
                        }
                        val channel = call.receiveChannel()
                        val updated = filesController.uploadChunk(
                            uploadId = uploadId,
                            offset = offset,
                            chunkSha256 = chunkSha256,
                            body = channel.toInputStream(),
                        )
                        call.respond(HttpStatusCode.OK, updated)
                    }

                    delete {
                        val uploadId = call.parameters["uploadId"]?.trim().orEmpty()
                        if (uploadId.isEmpty()) throw missingQueryField("uploadId")
                        filesController.abortUpload(uploadId)
                        call.respond(HttpStatusCode.NoContent)
                    }

                    post("/complete") {
                        val uploadId = call.parameters["uploadId"]?.trim().orEmpty()
                        if (uploadId.isEmpty()) throw missingQueryField("uploadId")
                        call.respond(HttpStatusCode.OK, filesController.completeUpload(uploadId))
                    }
                }
            }
        }
    }
}

private fun missingQueryField(name: String): SynkroApiException = SynkroApiException(
    httpStatus = HttpStatusCode.BadRequest,
    code = ErrorCodes.VALIDATION_ERROR,
    category = ErrorCategory.VALIDATION,
    message = "Missing required parameter '$name'.",
    details = buildJsonObject {
        put("fields", buildJsonArray { add(JsonPrimitive(name)) })
    },
    retryable = false,
)

private fun invalidQueryField(name: String, message: String): SynkroApiException = SynkroApiException(
    httpStatus = HttpStatusCode.BadRequest,
    code = ErrorCodes.VALIDATION_ERROR,
    category = ErrorCategory.VALIDATION,
    message = message,
    details = buildJsonObject {
        put("fields", buildJsonArray { add(JsonPrimitive(name)) })
    },
    retryable = false,
)
