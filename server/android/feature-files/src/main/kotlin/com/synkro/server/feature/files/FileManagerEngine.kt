package com.synkro.server.feature.files

import com.synkro.server.core.privileges.OwnerMasterSwitchesStore
import com.synkro.server.core.server.contract.CompleteUploadResponse
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.FileEntry
import com.synkro.server.core.server.contract.FileEntryType
import com.synkro.server.core.server.contract.FileListResponse
import com.synkro.server.core.server.contract.InitUploadRequest
import com.synkro.server.core.server.contract.MkdirRequest
import com.synkro.server.core.server.contract.MoveFileRequest
import com.synkro.server.core.server.contract.StorageRoot
import com.synkro.server.core.server.contract.StorageRootListResponse
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.contract.UploadSession
import com.synkro.server.core.server.http.CursorCodec
import com.synkro.server.core.server.http.FileDownloadHandle
import com.synkro.server.core.server.http.FilesController
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.URLConnection
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/**
 * Pure-JVM resumable file management engine implementing `FilesController` (Tasks S-18 & S-19):
 * - Canonical path traversal & symlink escape guard (`403 PATH_OUTSIDE_ROOT`)
 * - OS-sealed `Android/data` & `Android/obb` restriction detection (`os_restricted: true` + `403 PATH_RESTRICTED_BY_OS`)
 * - Cursor-paginated, sortable (`name`, `modified`, `size`) listings & optional streaming SHA-256 `stat`
 * - Streaming zero-buffering RFC 9110 `Range` downloads (`FileDownloadHandle`)
 * - Persistent chunked resumable upload store with `X-Upload-Offset`, optional `X-Chunk-Sha256`,
 *   full-file SHA-256 verification on `/complete`, atomic commit, and MediaStore scan trigger
 */
class FileManagerEngine(
    private val rootProvider: StorageRootProvider,
    private val stagingDir: File,
    private val ownerSwitches: OwnerMasterSwitchesStore,
    private val mediaStoreScanner: MediaStoreScanner = MediaStoreScanner { },
    private val chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE_BYTES,
    private val uploadTtl: Duration = DEFAULT_UPLOAD_TTL,
    private val clock: Clock = Clock.systemUTC(),
) : FilesController {

    @Serializable
    private data class UploadMetadata(
        val uploadId: String,
        val rootId: String,
        val path: String,
        val totalSize: Long,
        val expectedSha256: String,
        val overwrite: Boolean,
        val chunkSizeBytes: Int,
        val expiresAt: String,
    )

    private val uploadLock = Any()

    init {
        stagingDir.mkdirs()
    }

    override suspend fun listRoots(): StorageRootListResponse = withContext(Dispatchers.IO) {
        requireReadAllowed()
        val roots = rootProvider.listAuthorizedRoots().map { d ->
            StorageRoot(
                rootId = d.rootId,
                label = d.label,
                accessMode = d.accessMode,
                writable = d.writable && ownerSwitches.current().filesWrite,
                totalBytes = d.totalBytes,
                freeBytes = d.freeBytes,
                restrictedPaths = d.restrictedPaths,
            )
        }
        StorageRootListResponse(items = roots)
    }

    override suspend fun listFiles(
        rootId: String,
        path: String,
        limit: Int,
        cursor: String?,
        sort: String,
    ): FileListResponse = withContext(Dispatchers.IO) {
        requireReadAllowed()
        val root = resolveRoot(rootId)
        val normalized = normalizeRelativePath(path)
        assertNotOsRestricted(root, normalized)
        val dir = resolveSafeFile(root, normalized, checkExists = true)
        if (!dir.isDirectory) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.BadRequest,
                code = ErrorCodes.VALIDATION_ERROR,
                category = ErrorCategory.VALIDATION,
                message = "Target path '$normalized' is not a directory.",
                retryable = false,
            )
        }

        val children = dir.listFiles()?.toList().orEmpty()
        val entries = children.map { child ->
            val childRel = if (normalized == "/") "/${child.name}" else "$normalized/${child.name}"
            toFileEntry(root, child, childRel, computeSha256 = false)
        }

        val sorted = when (sort) {
            "modified" -> entries.sortedWith(
                compareByDescending<FileEntry> { it.type == FileEntryType.DIRECTORY }
                    .thenByDescending { it.modifiedAt }
                    .thenBy { it.name.lowercase(Locale.ROOT) },
            )
            "size" -> entries.sortedWith(
                compareByDescending<FileEntry> { it.type == FileEntryType.DIRECTORY }
                    .thenByDescending { it.sizeBytes }
                    .thenBy { it.name.lowercase(Locale.ROOT) },
            )
            else -> entries.sortedWith(
                compareByDescending<FileEntry> { it.type == FileEntryType.DIRECTORY }
                    .thenBy { it.name.lowercase(Locale.ROOT) },
            )
        }

        val offset = CursorCodec.decodeOffset(cursor)
        val safeOffset = offset.coerceAtLeast(0).coerceAtMost(sorted.size)
        val end = (safeOffset + limit).coerceAtMost(sorted.size)
        val page = sorted.subList(safeOffset, end)
        val hasMore = end < sorted.size
        FileListResponse(
            rootId = root.rootId,
            path = normalized,
            items = page,
            nextCursor = if (hasMore) CursorCodec.encodeOffset(end) else null,
            hasMore = hasMore,
        )
    }

    override suspend fun statFile(
        rootId: String,
        path: String,
        computeSha256: Boolean,
    ): FileEntry = withContext(Dispatchers.IO) {
        requireReadAllowed()
        val root = resolveRoot(rootId)
        val normalized = normalizeRelativePath(path)
        assertNotOsRestricted(root, normalized)
        val target = resolveSafeFile(root, normalized, checkExists = true)
        toFileEntry(root, target, normalized, computeSha256 = computeSha256 && target.isFile)
    }

    override suspend fun createDirectory(request: MkdirRequest): FileEntry = withContext(Dispatchers.IO) {
        request.validate()
        requireWriteAllowed()
        val root = resolveWritableRoot(request.rootId)
        val normalized = normalizeRelativePath(request.path)
        if (normalized == "/") {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Conflict,
                code = ErrorCodes.FILE_ALREADY_EXISTS,
                category = ErrorCategory.CONFLICT,
                message = "Root directory already exists.",
                retryable = false,
            )
        }
        assertNotOsRestricted(root, normalized)
        val target = resolveSafeFile(root, normalized, checkExists = false)
        if (target.exists()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Conflict,
                code = ErrorCodes.FILE_ALREADY_EXISTS,
                category = ErrorCategory.CONFLICT,
                message = "Path '$normalized' already exists.",
                retryable = false,
            )
        }
        if (!target.mkdirs()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.InternalServerError,
                code = ErrorCodes.INTERNAL_ERROR,
                category = ErrorCategory.INTERNAL,
                message = "Failed to create directory '$normalized'.",
                retryable = false,
            )
        }
        toFileEntry(root, target, normalized, computeSha256 = false)
    }

    override suspend fun moveFile(request: MoveFileRequest): FileEntry = withContext(Dispatchers.IO) {
        request.validate()
        requireWriteAllowed()
        val root = resolveWritableRoot(request.rootId)
        val srcNorm = normalizeRelativePath(request.sourcePath)
        val dstNorm = normalizeRelativePath(request.destinationPath)
        if (srcNorm == "/" || dstNorm == "/") {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.PATH_OUTSIDE_ROOT,
                category = ErrorCategory.PERMISSION,
                message = "Cannot move storage root itself.",
                retryable = false,
            )
        }
        assertNotOsRestricted(root, srcNorm)
        assertNotOsRestricted(root, dstNorm)
        val src = resolveSafeFile(root, srcNorm, checkExists = true)
        val dst = resolveSafeFile(root, dstNorm, checkExists = false)
        if (dst.exists()) {
            if (!request.overwrite) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.Conflict,
                    code = ErrorCodes.FILE_ALREADY_EXISTS,
                    category = ErrorCategory.CONFLICT,
                    message = "Destination '$dstNorm' already exists and overwrite is false.",
                    retryable = false,
                )
            }
            if (!deletePathRecursivelyNoFollow(dst)) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.InternalServerError,
                    code = ErrorCodes.INTERNAL_ERROR,
                    category = ErrorCategory.INTERNAL,
                    message = "Failed to replace existing destination '$dstNorm'.",
                    retryable = false,
                )
            }
        }
        dst.parentFile?.mkdirs()
        try {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            if (!src.renameTo(dst)) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.InternalServerError,
                    code = ErrorCodes.INTERNAL_ERROR,
                    category = ErrorCategory.INTERNAL,
                    message = "Failed to move '$srcNorm' to '$dstNorm'.",
                    retryable = false,
                )
            }
        }
        if (dst.isFile) mediaStoreScanner.scanFile(dst)
        toFileEntry(root, dst, dstNorm, computeSha256 = false)
    }

    override suspend fun deleteFile(rootId: String, path: String, recursive: Boolean) = withContext(Dispatchers.IO) {
        requireWriteAllowed()
        val root = resolveWritableRoot(rootId)
        val normalized = normalizeRelativePath(path)
        if (normalized == "/") {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.PATH_OUTSIDE_ROOT,
                category = ErrorCategory.PERMISSION,
                message = "Cannot delete storage root directory.",
                retryable = false,
            )
        }
        assertNotOsRestricted(root, normalized)
        val target = resolveSafeFile(root, normalized, checkExists = true)
        if (target.isDirectory && !recursive) {
            val hasChildren = target.listFiles()?.isNotEmpty() == true
            if (hasChildren) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.Conflict,
                    code = ErrorCodes.VALIDATION_ERROR,
                    category = ErrorCategory.CONFLICT,
                    message = "Directory '$normalized' is not empty; pass recursive=true to delete.",
                    retryable = false,
                )
            }
        }
        val deleted = if (recursive) deletePathRecursivelyNoFollow(target) else target.delete()
        if (!deleted) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.InternalServerError,
                code = ErrorCodes.INTERNAL_ERROR,
                category = ErrorCategory.INTERNAL,
                message = "Failed to delete '$normalized'.",
                retryable = false,
            )
        }
    }

    override suspend fun openDownload(rootId: String, path: String): FileDownloadHandle = withContext(Dispatchers.IO) {
        requireReadAllowed()
        val root = resolveRoot(rootId)
        val normalized = normalizeRelativePath(path)
        assertNotOsRestricted(root, normalized)
        val file = resolveSafeFile(root, normalized, checkExists = true)
        if (!file.isFile || !file.canRead()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.BadRequest,
                code = ErrorCodes.VALIDATION_ERROR,
                category = ErrorCategory.VALIDATION,
                message = "Target '$normalized' is not a readable file.",
                retryable = false,
            )
        }
        val total = file.length()
        val etag = "\"${total.toString(16)}-${file.lastModified().toString(16)}\""
        val mime = guessMimeType(file) ?: "application/octet-stream"
        object : FileDownloadHandle {
            override val fileName: String = file.name
            override val totalSizeBytes: Long = total
            override val mimeType: String = mime
            override val etag: String = etag

            override fun streamRange(startInclusive: Long, endInclusive: Long, out: OutputStream) {
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(startInclusive)
                    var remaining = (endInclusive - startInclusive) + 1L
                    val buf = ByteArray(64 * 1024)
                    while (remaining > 0L) {
                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val read = raf.read(buf, 0, toRead)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        remaining -= read
                    }
                    out.flush()
                }
            }
        }
    }

    override suspend fun initUpload(request: InitUploadRequest): UploadSession = withContext(Dispatchers.IO) {
        request.validate()
        requireWriteAllowed()
        val root = resolveWritableRoot(request.rootId)
        val normalized = normalizeRelativePath(request.path)
        if (normalized == "/") {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.BadRequest,
                code = ErrorCodes.VALIDATION_ERROR,
                category = ErrorCategory.VALIDATION,
                message = "Upload path must refer to a file, not '/'.",
                retryable = false,
            )
        }
        assertNotOsRestricted(root, normalized)
        val target = resolveSafeFile(root, normalized, checkExists = false)
        if (target.exists() && !request.overwrite) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Conflict,
                code = ErrorCodes.FILE_ALREADY_EXISTS,
                category = ErrorCategory.CONFLICT,
                message = "Destination '$normalized' already exists and overwrite is false.",
                retryable = false,
            )
        }
        val availableBytes = root.freeBytes.takeIf { it > 0L } ?: root.baseDir.usableSpace
        if (request.totalSize > availableBytes) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.InsufficientStorage,
                code = ErrorCodes.INSUFFICIENT_STORAGE,
                category = ErrorCategory.PLATFORM_LIMIT,
                message = "Insufficient free space on storage root '${root.rootId}'.",
                details = buildJsonObject {
                    put("required_bytes", JsonPrimitive(request.totalSize))
                    put("available_bytes", JsonPrimitive(availableBytes))
                },
                retryable = false,
            )
        }

        val uploadId = "upl_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val expiresAt = DateTimeFormatter.ISO_INSTANT.format(clock.instant().plus(uploadTtl))
        val meta = UploadMetadata(
            uploadId = uploadId,
            rootId = root.rootId,
            path = normalized,
            totalSize = request.totalSize,
            expectedSha256 = request.sha256.lowercase(Locale.ROOT),
            overwrite = request.overwrite,
            chunkSizeBytes = chunkSizeBytes,
            expiresAt = expiresAt,
        )

        synchronized(uploadLock) {
            stagingDir.mkdirs()
            partFile(uploadId).createNewFile()
            metaFile(uploadId).writeText(SynkroJson.instance.encodeToString(meta))
        }

        meta.toUploadSession(offset = 0L)
    }

    override suspend fun getUploadStatus(uploadId: String): UploadSession = withContext(Dispatchers.IO) {
        requireWriteAllowed()
        synchronized(uploadLock) {
            val meta = loadUploadMetaLocked(uploadId)
            val currentOffset = partFile(uploadId).length()
            meta.toUploadSession(offset = currentOffset)
        }
    }

    override suspend fun uploadChunk(
        uploadId: String,
        offset: Long,
        chunkSha256: String?,
        body: InputStream,
    ): UploadSession = withContext(Dispatchers.IO) {
        requireWriteAllowed()
        // Read chunk into a bounded temp buffer or stream while validating offset & SHA-256
        val meta: UploadMetadata
        val expectedOffset: Long
        synchronized(uploadLock) {
            meta = loadUploadMetaLocked(uploadId)
            expectedOffset = partFile(uploadId).length()
            if (offset != expectedOffset) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.Conflict,
                    code = ErrorCodes.UPLOAD_OFFSET_MISMATCH,
                    category = ErrorCategory.CONFLICT,
                    message = "Upload offset $offset does not match server persisted offset $expectedOffset.",
                    details = buildJsonObject {
                        put("expected_offset", JsonPrimitive(expectedOffset))
                    },
                    retryable = true,
                )
            }
        }

        stagingDir.mkdirs()
        val tempChunk = File.createTempFile("$uploadId-", ".chunk.tmp", stagingDir)
        var chunkBytes = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            FileOutputStream(tempChunk).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = body.read(buf)
                    if (read <= 0) break
                    chunkBytes += read
                    if (expectedOffset + chunkBytes > meta.totalSize) {
                        throw SynkroApiException(
                            httpStatus = HttpStatusCode.BadRequest,
                            code = ErrorCodes.VALIDATION_ERROR,
                            category = ErrorCategory.VALIDATION,
                            message = "Uploaded bytes exceed declared total_size (${meta.totalSize}).",
                            retryable = false,
                        )
                    }
                    digest.update(buf, 0, read)
                    out.write(buf, 0, read)
                }
            }

            if (chunkSha256 != null) {
                val actualHex = digest.digest().toHexLower()
                if (!actualHex.equals(chunkSha256, ignoreCase = true)) {
                    throw SynkroApiException(
                        httpStatus = HttpStatusCode.UnprocessableEntity,
                        code = ErrorCodes.CHECKSUM_MISMATCH,
                        category = ErrorCategory.VALIDATION,
                        message = "Uploaded chunk SHA-256 checksum mismatch.",
                        details = buildJsonObject {
                            put("expected_sha256", JsonPrimitive(chunkSha256))
                            put("actual_sha256", JsonPrimitive(actualHex))
                        },
                        retryable = true,
                    )
                }
            }

            synchronized(uploadLock) {
                val part = partFile(uploadId)
                if (part.length() != expectedOffset) {
                    throw SynkroApiException(
                        httpStatus = HttpStatusCode.Conflict,
                        code = ErrorCodes.UPLOAD_OFFSET_MISMATCH,
                        category = ErrorCategory.CONFLICT,
                        message = "Concurrent chunk upload changed persisted offset to ${part.length()}.",
                        details = buildJsonObject {
                            put("expected_offset", JsonPrimitive(part.length()))
                        },
                        retryable = true,
                    )
                }
                FileOutputStream(part, true).use { appendOut ->
                    FileInputStream(tempChunk).use { chunkIn ->
                        chunkIn.copyTo(appendOut, bufferSize = 64 * 1024)
                    }
                }
                meta.toUploadSession(offset = part.length())
            }
        } finally {
            tempChunk.delete()
        }
    }

    override suspend fun completeUpload(uploadId: String): CompleteUploadResponse = withContext(Dispatchers.IO) {
        requireWriteAllowed()
        val meta: UploadMetadata
        val part: File
        synchronized(uploadLock) {
            meta = loadUploadMetaLocked(uploadId)
            part = partFile(uploadId)
            if (part.length() != meta.totalSize) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.Conflict,
                    code = ErrorCodes.UPLOAD_OFFSET_MISMATCH,
                    category = ErrorCategory.CONFLICT,
                    message = "Upload incomplete: received ${part.length()} of ${meta.totalSize} bytes.",
                    details = buildJsonObject {
                        put("expected_offset", JsonPrimitive(part.length()))
                    },
                    retryable = true,
                )
            }
        }

        val actualSha256 = computeSha256Hex(part)
        if (!actualSha256.equals(meta.expectedSha256, ignoreCase = true)) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.UnprocessableEntity,
                code = ErrorCodes.CHECKSUM_MISMATCH,
                category = ErrorCategory.VALIDATION,
                message = "Completed upload SHA-256 digest does not match declared checksum.",
                details = buildJsonObject {
                    put("expected_sha256", JsonPrimitive(meta.expectedSha256))
                    put("actual_sha256", JsonPrimitive(actualSha256))
                },
                retryable = true,
            )
        }

        val root = resolveWritableRoot(meta.rootId)
        assertNotOsRestricted(root, meta.path)
        val destination = resolveSafeFile(root, meta.path, checkExists = false)
        if (destination.exists() && !meta.overwrite) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Conflict,
                code = ErrorCodes.FILE_ALREADY_EXISTS,
                category = ErrorCategory.CONFLICT,
                message = "Destination '${meta.path}' already exists.",
                retryable = false,
            )
        }
        destination.parentFile?.mkdirs()

        // Atomic rename when on same mount, else stage alongside target and atomically swap
        try {
            Files.move(
                part.toPath(),
                destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            val siblingTmp = File(destination.parentFile, ".${destination.name}.synkro-commit.tmp")
            try {
                FileInputStream(part).use { input ->
                    FileOutputStream(siblingTmp).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
                Files.move(siblingTmp.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
                part.delete()
            } catch (ex: Exception) {
                siblingTmp.delete()
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.InternalServerError,
                    code = ErrorCodes.INTERNAL_ERROR,
                    category = ErrorCategory.INTERNAL,
                    message = "Failed to commit uploaded file to '${meta.path}': ${ex.message}",
                    retryable = false,
                )
            }
        }

        synchronized(uploadLock) {
            metaFile(uploadId).delete()
        }
        mediaStoreScanner.scanFile(destination)
        val entry = toFileEntry(root, destination, meta.path, computeSha256 = false).copy(sha256 = actualSha256)
        CompleteUploadResponse(
            uploadId = uploadId,
            file = entry,
            verifiedSha256 = actualSha256,
        )
    }

    override suspend fun abortUpload(uploadId: String): Unit = withContext(Dispatchers.IO) {
        requireWriteAllowed()
        synchronized(uploadLock) {
            val metaF = metaFile(uploadId)
            val partF = partFile(uploadId)
            if (!metaF.exists() && !partF.exists()) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.NotFound,
                    code = ErrorCodes.RESOURCE_NOT_FOUND,
                    category = ErrorCategory.NOT_FOUND,
                    message = "Upload session '$uploadId' not found.",
                    retryable = false,
                )
            }
            metaF.delete()
            partF.delete()
            Unit
        }
    }

    private fun requireReadAllowed() {
        if (!ownerSwitches.current().filesRead) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.FEATURE_DISABLED_BY_OWNER,
                category = ErrorCategory.PERMISSION,
                message = "File browsing & download are disabled by the device owner.",
                retryable = false,
                remediation = "Enable 'Files Read' in Synkro on Android.",
            )
        }
    }

    private fun requireWriteAllowed() {
        if (!ownerSwitches.current().filesWrite) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.FEATURE_DISABLED_BY_OWNER,
                category = ErrorCategory.PERMISSION,
                message = "File uploads & modifications are disabled by the device owner.",
                retryable = false,
                remediation = "Enable 'Files Write' in Synkro on Android.",
            )
        }
    }

    private fun resolveRoot(rootId: String): StorageRootDescriptor =
        rootProvider.listAuthorizedRoots().firstOrNull { it.rootId == rootId }
            ?: throw SynkroApiException(
                httpStatus = HttpStatusCode.NotFound,
                code = ErrorCodes.RESOURCE_NOT_FOUND,
                category = ErrorCategory.NOT_FOUND,
                message = "Storage root '$rootId' is not found or not authorized.",
                retryable = false,
                remediation = "Grant storage access in Synkro on Android and reload storage roots.",
            )

    private fun resolveWritableRoot(rootId: String): StorageRootDescriptor {
        val root = resolveRoot(rootId)
        if (!root.writable) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.PERMISSION_DENIED,
                category = ErrorCategory.PERMISSION,
                message = "Storage root '$rootId' is read-only under current Android permissions.",
                retryable = false,
                remediation = "Grant 'All files access' in Synkro on Android for write access.",
            )
        }
        return root
    }

    /**
     * Normalizes path and rejects null bytes, Windows backslashes, and `..` traversal segments.
     */
    internal fun normalizeRelativePath(rawPath: String): String {
        if (rawPath.contains('\u0000') || rawPath.contains('\\')) {
            throw pathOutsideRoot(rawPath)
        }
        val segments = rawPath.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." }) {
            throw pathOutsideRoot(rawPath)
        }
        return if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
    }

    private fun isOsRestrictedPath(root: StorageRootDescriptor, normalizedPath: String): Boolean =
        root.restrictedPaths.any { prefix ->
            val cleanPrefix = prefix.trimEnd('/')
            normalizedPath.equals(cleanPrefix, ignoreCase = true) ||
                normalizedPath.startsWith("$cleanPrefix/", ignoreCase = true)
        }

    private fun assertNotOsRestricted(root: StorageRootDescriptor, normalizedPath: String) {
        if (isOsRestrictedPath(root, normalizedPath)) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.PATH_RESTRICTED_BY_OS,
                category = ErrorCategory.PLATFORM_LIMIT,
                message = "Path '$normalizedPath' is sealed by Android Scoped Storage (Android/data or Android/obb).",
                retryable = false,
                remediation = "Android 11–15 blocks app access to /Android/data and /Android/obb on non-rooted devices.",
            )
        }
    }

    /**
     * Recursively deletes a file or directory without following symbolic links, preventing
     * nested directory symlinks from deleting targets outside the deleted subtree.
     */
    private fun deletePathRecursivelyNoFollow(target: File): Boolean {
        val rootPath = target.toPath()
        if (!Files.exists(rootPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return true
        }
        return runCatching {
            Files.walkFileTree(
                rootPath,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        Files.deleteIfExists(file)
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                        if (exc != null) throw exc
                        Files.deleteIfExists(dir)
                        return FileVisitResult.CONTINUE
                    }
                },
            )
            !Files.exists(rootPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        }.getOrDefault(false)
    }

    private fun resolveSafeFile(
        root: StorageRootDescriptor,
        normalizedPath: String,
        checkExists: Boolean,
    ): File {
        val rootCanonical = root.baseDir.canonicalFile.toPath()
        val candidate = if (normalizedPath == "/") {
            root.baseDir
        } else {
            File(root.baseDir, normalizedPath.removePrefix("/"))
        }

        // Canonical check (catches symlink escapes outside authorized root!)
        val resolvedCanonical = candidate.canonicalFile.toPath()
        if (!resolvedCanonical.startsWith(rootCanonical)) {
            throw pathOutsideRoot(normalizedPath)
        }
        if (checkExists && !candidate.exists()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.NotFound,
                code = ErrorCodes.RESOURCE_NOT_FOUND,
                category = ErrorCategory.NOT_FOUND,
                message = "File or directory '$normalizedPath' does not exist.",
                retryable = false,
            )
        }
        return candidate
    }

    private fun toFileEntry(
        root: StorageRootDescriptor,
        file: File,
        normalizedPath: String,
        computeSha256: Boolean,
    ): FileEntry {
        val isSymlink = runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)
        val type = when {
            isSymlink -> FileEntryType.SYMLINK
            file.isDirectory -> FileEntryType.DIRECTORY
            else -> FileEntryType.FILE
        }
        val osRestricted = isOsRestrictedPath(root, normalizedPath)
        val modifiedAt = DateTimeFormatter.ISO_INSTANT.format(
            Instant.ofEpochMilli(file.lastModified().coerceAtLeast(0L)),
        )
        return FileEntry(
            rootId = root.rootId,
            path = normalizedPath,
            name = file.name.ifEmpty { "/" },
            type = type,
            sizeBytes = if (file.isFile) file.length().coerceAtLeast(0L) else 0L,
            mimeType = if (file.isFile) guessMimeType(file) else null,
            modifiedAt = modifiedAt,
            readable = !osRestricted && file.canRead(),
            writable = !osRestricted && root.writable && ownerSwitches.current().filesWrite && file.canWrite(),
            osRestricted = osRestricted,
            sha256 = if (computeSha256 && file.isFile && !osRestricted) computeSha256Hex(file) else null,
        )
    }

    private fun loadUploadMetaLocked(uploadId: String): UploadMetadata {
        if (!UPLOAD_ID_REGEX.matches(uploadId)) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.NotFound,
                code = ErrorCodes.RESOURCE_NOT_FOUND,
                category = ErrorCategory.NOT_FOUND,
                message = "Upload session '$uploadId' not found.",
                retryable = false,
            )
        }
        val file = metaFile(uploadId)
        if (!file.isFile) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.NotFound,
                code = ErrorCodes.RESOURCE_NOT_FOUND,
                category = ErrorCategory.NOT_FOUND,
                message = "Upload session '$uploadId' not found or expired.",
                retryable = false,
            )
        }
        val meta = SynkroJson.instance.decodeFromString<UploadMetadata>(file.readText())
        val expires = runCatching { Instant.parse(meta.expiresAt) }.getOrNull()
        if (expires != null && expires.isBefore(clock.instant())) {
            file.delete()
            partFile(uploadId).delete()
            throw SynkroApiException(
                httpStatus = HttpStatusCode.NotFound,
                code = ErrorCodes.RESOURCE_NOT_FOUND,
                category = ErrorCategory.NOT_FOUND,
                message = "Upload session '$uploadId' has expired.",
                retryable = false,
            )
        }
        return meta
    }

    private fun UploadMetadata.toUploadSession(offset: Long): UploadSession = UploadSession(
        uploadId = uploadId,
        rootId = rootId,
        path = path,
        totalSize = totalSize,
        offset = offset,
        remainingBytes = (totalSize - offset).coerceAtLeast(0L),
        chunkSizeBytes = chunkSizeBytes,
        expiresAt = expiresAt,
    )

    private fun metaFile(uploadId: String): File = File(stagingDir, "$uploadId.meta.json")
    private fun partFile(uploadId: String): File = File(stagingDir, "$uploadId.part")

    private fun pathOutsideRoot(rawPath: String): SynkroApiException = SynkroApiException(
        httpStatus = HttpStatusCode.Forbidden,
        code = ErrorCodes.PATH_OUTSIDE_ROOT,
        category = ErrorCategory.PERMISSION,
        message = "Path '$rawPath' attempts traversal or escapes outside the authorized storage root.",
        retryable = false,
    )

    private fun guessMimeType(file: File): String? {
        val guessed = runCatching { URLConnection.guessContentTypeFromName(file.name) }.getOrNull()
        if (guessed != null) return guessed
        return when (file.extension.lowercase(Locale.ROOT)) {
            "apk" -> "application/vnd.android.package-archive"
            "json" -> "application/json"
            "log", "txt", "md" -> "text/plain"
            "pdf" -> "application/pdf"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "mp4" -> "video/mp4"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES: Int = 1_048_576 // 1 MiB
        val DEFAULT_UPLOAD_TTL: Duration = Duration.ofHours(24)
        private val UPLOAD_ID_REGEX: Regex = Regex("^upl_[0-9a-f]{16}$")

        fun computeSha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                }
            }
            return md.digest().toHexLower()
        }

        private fun ByteArray.toHexLower(): String = joinToString("") { "%02x".format(it) }
    }
}
