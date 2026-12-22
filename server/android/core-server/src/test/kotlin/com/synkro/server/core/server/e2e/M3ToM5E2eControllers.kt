package com.synkro.server.core.server.e2e

import com.synkro.server.core.events.SynkroEventBus
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.events.contract.WsTopic
import com.synkro.server.core.server.contract.*
import com.synkro.server.core.server.http.*
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Test-only M3, M4, and M5 controller implementations mounted inside [M1IntegrationServerHarness]
 * so the live Kotlin <-> Rust pinned TLS 1.3 E2E suite verifies wire compatibility end-to-end
 * across Notifications, Battery, Connectivity, SMS, Location, Resumable Files, and Remote Commands.
 */
class M3ToM5E2eControllers(
    private val eventBus: SynkroEventBus,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tempStorageDir: Path = Files.createTempDirectory("synkro-e2e-storage-")
    private val tempStagingDir: Path = Files.createTempDirectory("synkro-e2e-staging-")

    val notifications: NotificationsController = E2eNotificationsController()
    val battery: BatteryController = E2eBatteryController()
    val connectivity: ConnectivityController = E2eConnectivityController()
    val sms: SmsController = E2eSmsController()
    val location: LocationController = E2eLocationController()
    val files: FilesController = E2eFilesController()
    val commands: CommandsController = E2eCommandsController()

    init {
        val seedFile = tempStorageDir.resolve("readme.txt").toFile()
        seedFile.writeText("Synkro E2E Storage Root Seed\n")
        val restrictedDir = tempStorageDir.resolve("Android/data").toFile()
        restrictedDir.mkdirs()
    }

    fun close() {
        scope.cancel()
        tempStorageDir.toFile().deleteRecursively()
        tempStagingDir.toFile().deleteRecursively()
    }

    private fun nowIso(): String = DateTimeFormatter.ISO_INSTANT.format(clock.instant())

    private inner class E2eNotificationsController : NotificationsController {
        private val items = ConcurrentHashMap<String, NotificationItem>()
        private val tinyPng = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        )

        init {
            val n = NotificationItem(
                key = "0|com.synkro.chat|42|null|10001",
                packageName = "com.synkro.chat",
                appName = "Synkro Chat",
                title = "Alice",
                text = "Ready for E2E?",
                postedAt = nowIso(),
                isClearable = true,
                isOngoing = false,
                actions = listOf(
                    NotificationAction(
                        actionId = "reply_0",
                        title = "Reply",
                        supportsReply = true,
                        replyPlaceholder = "Write a reply",
                    ),
                ),
            )
            items[n.key] = n
        }

        override suspend fun listNotifications(includeOngoing: Boolean): NotificationListResponse {
            val filtered = items.values
                .filter { includeOngoing || !it.isOngoing }
                .sortedBy { it.key }
            return NotificationListResponse(items = filtered)
        }

        override suspend fun getAppIcon(packageName: String): NotificationIcon =
            NotificationIcon(bytes = tinyPng, etag = "\"e2e-icon-$packageName\"")

        override suspend fun dismissNotification(notificationKey: String) {
            val removed = items.remove(notificationKey) ?: throw SynkroApiException(
                httpStatus = HttpStatusCode.NotFound,
                code = ErrorCodes.RESOURCE_NOT_FOUND,
                category = ErrorCategory.NOT_FOUND,
                message = "Notification not found: $notificationKey",
            )
            val payload = SynkroJson.instance.encodeToJsonElement(
                NotificationRemovedEvent(
                    key = removed.key,
                    reason = NotificationRemovedReason.REMOTE_DISMISSED,
                ),
            ).jsonObject
            eventBus.publish(
                type = WsEventTypes.NOTIFICATION_REMOVED,
                topic = WsTopic.NOTIFICATIONS,
                payload = payload,
            )
        }

        override suspend fun dismissAllNotifications() {
            items.values.filter { it.isClearable }.forEach { items.remove(it.key) }
        }

        override suspend fun invokeAction(
            notificationKey: String,
            actionId: String,
            request: NotificationActionRequest,
        ) {
            val item = items[notificationKey] ?: throw SynkroApiException(
                httpStatus = HttpStatusCode.NotFound,
                code = ErrorCodes.RESOURCE_NOT_FOUND,
                category = ErrorCategory.NOT_FOUND,
                message = "Notification not found: $notificationKey",
            )
            if (item.actions.none { it.actionId == actionId }) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.BadRequest,
                    code = ErrorCodes.NOTIFICATION_ACTION_UNSUPPORTED,
                    category = ErrorCategory.VALIDATION,
                    message = "Action not found: $actionId",
                )
            }
        }
    }

    private inner class E2eBatteryController : BatteryController {
        private val config = AtomicReference(BatteryConfig())

        override suspend fun getBatteryStatus(): BatteryStatus = BatteryStatus(
            levelPercent = 82,
            isCharging = true,
            plugSource = BatteryPlugSource.USB,
            health = BatteryHealth.GOOD,
            temperatureC = 31.4,
            voltageMv = 4210,
            powerSaveMode = false,
            updatedAt = nowIso(),
        )

        override suspend fun getBatteryConfig(): BatteryConfig = config.get()

        override suspend fun updateBatteryConfig(config: BatteryConfig): BatteryConfig {
            this.config.set(config)
            return config
        }
    }

    private inner class E2eConnectivityController : ConnectivityController {
        private val wifiEnabled = AtomicBoolean(true)
        private val mobileEnabled = AtomicBoolean(true)

        override suspend fun getConnectivity(): ConnectivityStatus = ConnectivityStatus(
            online = wifiEnabled.get() || mobileEnabled.get(),
            activeTransport = when {
                wifiEnabled.get() -> ActiveTransport.WIFI
                mobileEnabled.get() -> ActiveTransport.CELLULAR
                else -> ActiveTransport.NONE
            },
            wifi = WifiInfo(
                connected = wifiEnabled.get(),
                ssid = if (wifiEnabled.get()) "Synkro-Lab" else null,
                rssiDbm = if (wifiEnabled.get()) -52 else null,
                linkSpeedMbps = if (wifiEnabled.get()) 866 else null,
                localIp = if (wifiEnabled.get()) "192.168.1.42" else null,
            ),
            cellular = CellularInfo(
                connected = mobileEnabled.get(),
                networkType = CellularNetworkType.FIVE_G,
                carrierName = "SynkroTel",
                isMetered = true,
            ),
            tailscale = TailscaleInfo(
                vpnActive = true,
                tailscaleIp = "100.64.0.10",
                interfaceName = "tun0",
            ),
            batteryOptimizationExempt = true,
            updatedAt = nowIso(),
        )

        override suspend fun toggleRadio(request: RadioToggleRequest): ConnectivityStatus {
            when (request.radio) {
                RadioType.WIFI -> wifiEnabled.set(request.enabled)
                RadioType.MOBILE_DATA -> mobileEnabled.set(request.enabled)
            }
            return getConnectivity()
        }
    }

    private inner class E2eSmsController : SmsController {
        private val idempotencyCache = ConcurrentHashMap<String, SendSmsResponse>()
        private val sentMessages = mutableListOf(
            SmsMessage(
                messageId = "msg_seed_1",
                threadId = "17",
                direction = SmsDirection.INBOUND,
                address = "+15550109988",
                body = "Welcome to Synkro SMS E2E",
                status = SmsMessageStatus.RECEIVED,
                read = true,
                subscriptionId = 1,
                timestamp = nowIso(),
            ),
        )

        override suspend fun listConversations(limit: Int, cursor: String?): SmsConversationListResponse =
            SmsConversationListResponse(
                items = listOf(
                    SmsConversation(
                        threadId = "17",
                        addresses = listOf("+15550109988"),
                        contactName = "Alice",
                        snippet = sentMessages.last().body,
                        unreadCount = 0,
                        messageCount = sentMessages.size,
                        lastMessageAt = sentMessages.last().timestamp,
                    ),
                ),
                nextCursor = null,
                hasMore = false,
            )

        override suspend fun listMessages(threadId: String, limit: Int, cursor: String?): SmsMessageListResponse =
            SmsMessageListResponse(
                items = sentMessages.filter { it.threadId == threadId },
                nextCursor = null,
                hasMore = false,
            )

        override suspend fun sendSms(clientId: String, request: SendSmsRequest): SendSmsResponse {
            idempotencyCache[request.clientMessageId]?.let { return it }
            val resp = SendSmsResponse(
                messageId = "msg_${UUID.randomUUID().toString().replace("-", "").take(12)}",
                clientMessageId = request.clientMessageId,
                status = SmsMessageStatus.QUEUED,
                partsCount = 1,
                acceptedAt = nowIso(),
            )
            idempotencyCache[request.clientMessageId] = resp
            sentMessages.add(
                SmsMessage(
                    messageId = resp.messageId,
                    threadId = "17",
                    direction = SmsDirection.OUTBOUND,
                    address = request.recipient,
                    body = request.body,
                    status = SmsMessageStatus.SENT,
                    read = true,
                    subscriptionId = request.subscriptionId ?: 1,
                    timestamp = resp.acceptedAt,
                ),
            )
            return resp
        }

        override suspend fun listSubscriptions(): SmsSubscriptionListResponse =
            SmsSubscriptionListResponse(
                items = listOf(
                    SmsSubscription(
                        subscriptionId = 1,
                        slotIndex = 0,
                        displayName = "SIM 1",
                        carrierName = "SynkroTel",
                        phoneNumber = "***9988",
                        isDefault = true,
                    ),
                ),
            )
    }

    private inner class E2eLocationController : LocationController {
        private val config = AtomicReference(
            LocationConfig(
                enabled = false,
                intervalSeconds = 300,
                accuracy = LocationAccuracyMode.BALANCED,
                activeEngine = LocationEngineType.FRAMEWORK_LOCATION_MANAGER,
                pausedByOwner = false,
            ),
        )
        private val history = mutableListOf(
            LocationFix(
                latitude = 14.5995,
                longitude = 120.9842,
                accuracyMeters = 12.5,
                altitudeMeters = 16.0,
                speedMps = 0.0,
                bearingDeg = 0.0,
                provider = LocationProvider.GPS,
                isMock = false,
                acquiredAt = nowIso(),
            ),
        )

        override suspend fun getCurrentLocation(
            accuracy: LocationAccuracyMode,
            timeoutMs: Long,
            maxAgeMs: Long,
        ): LocationFix = history.last()

        override suspend fun getLocationConfig(): LocationConfig = config.get()

        override suspend fun updateLocationConfig(request: UpdateLocationConfigRequest): LocationConfig {
            val updated = LocationConfig(
                enabled = request.enabled,
                intervalSeconds = request.intervalSeconds,
                accuracy = request.accuracy,
                activeEngine = LocationEngineType.FRAMEWORK_LOCATION_MANAGER,
                pausedByOwner = false,
            )
            config.set(updated)
            return updated
        }

        override suspend fun getLocationHistory(
            since: Instant?,
            limit: Int,
            cursor: String?,
        ): LocationHistoryResponse = LocationHistoryResponse(
            items = history.toList(),
            nextCursor = null,
            hasMore = false,
        )
    }

    private data class StagedUpload(
        val uploadId: String,
        val rootId: String,
        val normalizedPath: String,
        val totalSize: Long,
        val expectedSha256: String,
        val overwrite: Boolean,
        val stagingFile: File,
        var offset: Long = 0L,
        val expiresAt: String,
    )

    private inner class E2eFilesController : FilesController {
        private val rootCanonical: Path = tempStorageDir.toRealPath()
        private val uploads = ConcurrentHashMap<String, StagedUpload>()

        private fun normalizeRelPath(raw: String): String {
            val cleaned = raw.replace('\\', '/').trim()
            if (cleaned.isEmpty() || cleaned == "/") return "/"
            val withLead = if (cleaned.startsWith("/")) cleaned else "/$cleaned"
            return if (withLead.length > 1 && withLead.endsWith("/")) withLead.dropLast(1) else withLead
        }

        private fun isOsRestricted(normPath: String): Boolean {
            val lower = normPath.lowercase()
            return lower == "/android/data" ||
                lower.startsWith("/android/data/") ||
                lower == "/android/obb" ||
                lower.startsWith("/android/obb/")
        }

        private fun resolveSafe(rootId: String, rawPath: String, allowMissing: Boolean = false): Pair<String, File> {
            if (rootId != "primary") {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.NotFound,
                    code = ErrorCodes.RESOURCE_NOT_FOUND,
                    category = ErrorCategory.NOT_FOUND,
                    message = "Unknown storage root: $rootId",
                )
            }
            val norm = normalizeRelPath(rawPath)
            val segments = norm.split('/').filter { it.isNotEmpty() }
            if (segments.any { it == ".." || it == "." || it.contains('\u0000') }) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.Forbidden,
                    code = ErrorCodes.PATH_OUTSIDE_ROOT,
                    category = ErrorCategory.PERMISSION,
                    message = "Path traversal outside storage root is forbidden: $rawPath",
                )
            }
            if (isOsRestricted(norm)) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.Forbidden,
                    code = ErrorCodes.PATH_RESTRICTED_BY_OS,
                    category = ErrorCategory.PERMISSION,
                    message = "Path is restricted by Android OS Scoped Storage: $norm",
                )
            }
            val candidate = if (norm == "/") rootCanonical else rootCanonical.resolve(norm.removePrefix("/")).normalize()
            if (!candidate.startsWith(rootCanonical)) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.Forbidden,
                    code = ErrorCodes.PATH_OUTSIDE_ROOT,
                    category = ErrorCategory.PERMISSION,
                    message = "Resolved path escapes storage root: $rawPath",
                )
            }
            if (!allowMissing && !Files.exists(candidate)) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.NotFound,
                    code = ErrorCodes.RESOURCE_NOT_FOUND,
                    category = ErrorCategory.NOT_FOUND,
                    message = "File not found: $norm",
                )
            }
            if (Files.exists(candidate)) {
                val real = candidate.toRealPath()
                if (!real.startsWith(rootCanonical)) {
                    throw SynkroApiException(
                        httpStatus = HttpStatusCode.Forbidden,
                        code = ErrorCodes.PATH_OUTSIDE_ROOT,
                        category = ErrorCategory.PERMISSION,
                        message = "Symlink escapes storage root: $rawPath",
                    )
                }
            }
            return norm to candidate.toFile()
        }

        private fun toEntry(normPath: String, file: File, computeSha: Boolean = false): FileEntry {
            val restricted = isOsRestricted(normPath)
            return FileEntry(
                rootId = "primary",
                path = normPath,
                name = if (normPath == "/") "/" else file.name,
                type = if (file.isDirectory) FileEntryType.DIRECTORY else FileEntryType.FILE,
                sizeBytes = if (file.isDirectory) 0L else file.length(),
                mimeType = if (file.isDirectory) null else "application/octet-stream",
                modifiedAt = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(file.lastModified())),
                readable = !restricted,
                writable = !restricted,
                osRestricted = restricted,
                sha256 = if (computeSha && file.isFile) sha256Hex(file) else null,
            )
        }

        private fun sha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { inp ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = inp.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        override suspend fun listRoots(): StorageRootListResponse = StorageRootListResponse(
            items = listOf(
                StorageRoot(
                    rootId = "primary",
                    label = "Internal Storage",
                    accessMode = StorageAccessMode.ALL_FILES,
                    writable = true,
                    totalBytes = 64_000_000_000L,
                    freeBytes = 32_000_000_000L,
                    restrictedPaths = listOf("/Android/data", "/Android/obb"),
                ),
            ),
        )

        override suspend fun listFiles(
            rootId: String,
            path: String,
            limit: Int,
            cursor: String?,
            sort: String,
        ): FileListResponse {
            val (norm, dir) = resolveSafe(rootId, path)
            val children = dir.listFiles()?.map { child ->
                val childPath = if (norm == "/") "/${child.name}" else "$norm/${child.name}"
                toEntry(childPath, child, computeSha = false)
            }?.sortedBy { it.name.lowercase() } ?: emptyList()
            return FileListResponse(
                rootId = rootId,
                path = norm,
                items = children.take(limit),
                nextCursor = null,
                hasMore = false,
            )
        }

        override suspend fun statFile(rootId: String, path: String, computeSha256: Boolean): FileEntry {
            val (norm, file) = resolveSafe(rootId, path)
            return toEntry(norm, file, computeSha = computeSha256)
        }

        override suspend fun createDirectory(request: MkdirRequest): FileEntry {
            val (norm, file) = resolveSafe(request.rootId, request.path, allowMissing = true)
            if (!file.exists() && !file.mkdirs()) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.InternalServerError,
                    code = ErrorCodes.INTERNAL_ERROR,
                    category = ErrorCategory.INTERNAL,
                    message = "Failed to create directory: $norm",
                )
            }
            return toEntry(norm, file)
        }

        override suspend fun moveFile(request: MoveFileRequest): FileEntry {
            val (_, src) = resolveSafe(request.rootId, request.sourcePath)
            val (destNorm, dest) = resolveSafe(request.rootId, request.destinationPath, allowMissing = true)
            if (dest.exists() && !request.overwrite) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.Conflict,
                    code = ErrorCodes.FILE_ALREADY_EXISTS,
                    category = ErrorCategory.CONFLICT,
                    message = "Destination already exists: $destNorm",
                )
            }
            dest.parentFile?.mkdirs()
            Files.move(src.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return toEntry(destNorm, dest)
        }

        override suspend fun deleteFile(rootId: String, path: String, recursive: Boolean) {
            val (_, target) = resolveSafe(rootId, path)
            if (target.isDirectory && !recursive && (target.listFiles()?.isNotEmpty() == true)) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.Conflict,
                    code = ErrorCodes.VALIDATION_ERROR,
                    category = ErrorCategory.CONFLICT,
                    message = "Directory is not empty; pass recursive=true",
                )
            }
            if (recursive) target.deleteRecursively() else target.delete()
        }

        override suspend fun openDownload(rootId: String, path: String): FileDownloadHandle {
            val (_, file) = resolveSafe(rootId, path)
            return object : FileDownloadHandle {
                override val fileName: String = file.name
                override val totalSizeBytes: Long = file.length()
                override val mimeType: String = "application/octet-stream"
                override val etag: String = "\"${file.length()}-${file.lastModified()}\""

                override fun streamRange(startInclusive: Long, endInclusive: Long, out: OutputStream) {
                    RandomAccessFile(file, "r").use { raf ->
                        raf.seek(startInclusive)
                        var remaining = (endInclusive - startInclusive) + 1L
                        val buf = ByteArray(64 * 1024)
                        while (remaining > 0L) {
                            val toRead = minOf(buf.size.toLong(), remaining).toInt()
                            val n = raf.read(buf, 0, toRead)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                }
            }
        }

        override suspend fun initUpload(request: InitUploadRequest): UploadSession {
            val (norm, dest) = resolveSafe(request.rootId, request.path, allowMissing = true)
            if (dest.exists() && !request.overwrite) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.Conflict,
                    code = ErrorCodes.FILE_ALREADY_EXISTS,
                    category = ErrorCategory.CONFLICT,
                    message = "Target file already exists: $norm",
                )
            }
            val uploadId = "upl_${UUID.randomUUID().toString().replace("-", "").take(16)}"
            val stagingFile = tempStagingDir.resolve("$uploadId.part").toFile()
            stagingFile.createNewFile()
            val staged = StagedUpload(
                uploadId = uploadId,
                rootId = request.rootId,
                normalizedPath = norm,
                totalSize = request.totalSize,
                expectedSha256 = request.sha256.lowercase(),
                overwrite = request.overwrite,
                stagingFile = stagingFile,
                offset = 0L,
                expiresAt = DateTimeFormatter.ISO_INSTANT.format(clock.instant().plusSeconds(3600)),
            )
            uploads[uploadId] = staged
            return staged.toSession()
        }

        override suspend fun getUploadStatus(uploadId: String): UploadSession {
            val staged = uploads[uploadId] ?: throw SynkroApiException(
                httpStatus = HttpStatusCode.NotFound,
                code = ErrorCodes.RESOURCE_NOT_FOUND,
                category = ErrorCategory.NOT_FOUND,
                message = "Upload session not found: $uploadId",
            )
            return staged.toSession()
        }

        override suspend fun uploadChunk(
            uploadId: String,
            offset: Long,
            chunkSha256: String?,
            body: InputStream,
        ): UploadSession {
            val staged = uploads[uploadId] ?: throw SynkroApiException(
                httpStatus = HttpStatusCode.NotFound,
                code = ErrorCodes.RESOURCE_NOT_FOUND,
                category = ErrorCategory.NOT_FOUND,
                message = "Upload session not found: $uploadId",
            )
            synchronized(staged) {
                if (offset != staged.offset) {
                    throw SynkroApiException(
                        httpStatus = HttpStatusCode.Conflict,
                        code = ErrorCodes.UPLOAD_OFFSET_MISMATCH,
                        category = ErrorCategory.CONFLICT,
                        message = "Expected offset ${staged.offset}, got $offset",
                    )
                }
                val bytes = body.readBytes()
                if (chunkSha256 != null) {
                    val actual = MessageDigest.getInstance("SHA-256").digest(bytes)
                        .joinToString("") { "%02x".format(it) }
                    if (!actual.equals(chunkSha256, ignoreCase = true)) {
                        throw SynkroApiException(
                            httpStatus = HttpStatusCode.BadRequest,
                            code = ErrorCodes.CHECKSUM_MISMATCH,
                            category = ErrorCategory.VALIDATION,
                            message = "Chunk SHA-256 mismatch",
                        )
                    }
                }
                RandomAccessFile(staged.stagingFile, "rw").use { raf ->
                    raf.seek(offset)
                    raf.write(bytes)
                }
                staged.offset += bytes.size.toLong()
                return staged.toSession()
            }
        }

        override suspend fun completeUpload(uploadId: String): CompleteUploadResponse {
            val staged = uploads.remove(uploadId) ?: throw SynkroApiException(
                httpStatus = HttpStatusCode.NotFound,
                code = ErrorCodes.RESOURCE_NOT_FOUND,
                category = ErrorCategory.NOT_FOUND,
                message = "Upload session not found: $uploadId",
            )
            val actualSha = sha256Hex(staged.stagingFile)
            if (staged.offset != staged.totalSize || actualSha != staged.expectedSha256) {
                staged.stagingFile.delete()
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.BadRequest,
                    code = ErrorCodes.CHECKSUM_MISMATCH,
                    category = ErrorCategory.VALIDATION,
                    message = "Final upload checksum or size mismatch",
                )
            }
            val (norm, dest) = resolveSafe(staged.rootId, staged.normalizedPath, allowMissing = true)
            dest.parentFile?.mkdirs()
            Files.move(staged.stagingFile.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return CompleteUploadResponse(
                uploadId = uploadId,
                file = toEntry(norm, dest, computeSha = false).copy(sha256 = actualSha),
                verifiedSha256 = actualSha,
            )
        }

        override suspend fun abortUpload(uploadId: String) {
            uploads.remove(uploadId)?.stagingFile?.delete()
        }

        private fun StagedUpload.toSession(): UploadSession = UploadSession(
            uploadId = uploadId,
            rootId = rootId,
            path = normalizedPath,
            totalSize = totalSize,
            offset = offset,
            remainingBytes = (totalSize - offset).coerceAtLeast(0L),
            chunkSizeBytes = 65_536,
            expiresAt = expiresAt,
        )
    }

    private inner class E2eCommandsController : CommandsController {
        private val jobs = ConcurrentHashMap<String, CommandJob>()
        private val runningCoroutines = ConcurrentHashMap<String, Job>()
        private val policy = CommandPolicy(
            readonlyEnabled = true,
            mutatingEnabled = false,
            arbitraryShellEnabled = false,
        )

        override suspend fun getCatalog(): CommandCatalogResponse = CommandCatalogResponse(
            policy = policy,
            templates = listOf(
                CommandTemplate(
                    templateId = "getprop_list",
                    name = "System Properties",
                    description = "Read Android build properties",
                    privilege = CommandPrivilege.STANDARD,
                    riskTier = CommandRiskTier.READONLY,
                    allowedNow = true,
                ),
                CommandTemplate(
                    templateId = "logcat_tail",
                    name = "Logcat Tail",
                    description = "Stream recent logcat lines",
                    privilege = CommandPrivilege.SHIZUKU,
                    riskTier = CommandRiskTier.READONLY,
                    allowedNow = true,
                ),
                CommandTemplate(
                    templateId = "am_force_stop",
                    name = "Force-Stop Package",
                    description = "Force-stop an application package",
                    privilege = CommandPrivilege.SHIZUKU,
                    riskTier = CommandRiskTier.MUTATING,
                    allowedNow = false,
                ),
            ),
        )

        override suspend fun executeCommand(clientId: String, request: ExecuteCommandRequest): CommandJob {
            if (request.mode == CommandExecutionMode.SHELL && !policy.arbitraryShellEnabled) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.Forbidden,
                    code = ErrorCodes.COMMAND_POLICY_DISABLED,
                    category = ErrorCategory.PERMISSION,
                    message = "Arbitrary shell execution is disabled by device security policy.",
                )
            }
            val templateId = request.templateId ?: ""
            if (templateId == "am_force_stop") {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.Forbidden,
                    code = ErrorCodes.COMMAND_POLICY_DISABLED,
                    category = ErrorCategory.PERMISSION,
                    message = "Mutating commands are disabled by device security policy.",
                )
            }
            if (templateId !in setOf("getprop_list", "logcat_tail")) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.BadRequest,
                    code = ErrorCodes.VALIDATION_ERROR,
                    category = ErrorCategory.VALIDATION,
                    message = "Unknown command template: $templateId",
                )
            }
            val prefixArg = (request.templateArgs?.get("prefix") as? JsonPrimitive)?.content
            if (prefixArg != null && !Regex("^[A-Za-z0-9._-]{1,64}$").matches(prefixArg)) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.BadRequest,
                    code = ErrorCodes.VALIDATION_ERROR,
                    category = ErrorCategory.VALIDATION,
                    message = "Invalid template argument 'prefix': shell metacharacters rejected.",
                )
            }

            val commandId = "cmd_${UUID.randomUUID().toString().replace("-", "").take(16)}"
            val startedAt = nowIso()

            if (!request.streamOutput) {
                val job = CommandJob(
                    commandId = commandId,
                    status = CommandJobStatus.COMPLETED,
                    exitCode = 0,
                    stdout = "[ro.build.version.release]: [15]\n",
                    stderr = "",
                    truncated = false,
                    durationMs = 12L,
                    startedAt = startedAt,
                    completedAt = nowIso(),
                )
                jobs[commandId] = job
                return job
            }

            val runningJob = CommandJob(
                commandId = commandId,
                status = CommandJobStatus.RUNNING,
                truncated = false,
                startedAt = startedAt,
            )
            jobs[commandId] = runningJob

            val isLongStream = templateId == "logcat_tail" &&
                (request.templateArgs?.get("tag") as? JsonPrimitive)?.content == "LONG_STREAM"

            val runnerJob = scope.launch {
                try {
                    val line1 = "I/SynkroE2E: stream started ($templateId)\n"
                    eventBus.publish(
                        type = WsEventTypes.COMMAND_OUTPUT,
                        topic = WsTopic.COMMANDS,
                        payload = buildJsonObject {
                            put("command_id", JsonPrimitive(commandId))
                            put("stream", JsonPrimitive("stdout"))
                            put("chunk", JsonPrimitive(line1))
                            put("offset_bytes", JsonPrimitive(0))
                            put("truncated", JsonPrimitive(false))
                        },
                    )
                    if (isLongStream) {
                        delay(10_000L)
                    } else {
                        delay(50L)
                    }
                    val finished = runningJob.copy(
                        status = CommandJobStatus.COMPLETED,
                        exitCode = 0,
                        durationMs = 55L,
                        completedAt = nowIso(),
                    )
                    jobs[commandId] = finished
                    eventBus.publish(
                        type = WsEventTypes.COMMAND_COMPLETED,
                        topic = WsTopic.COMMANDS,
                        payload = buildJsonObject {
                            put("command_id", JsonPrimitive(commandId))
                            put("exit_code", JsonPrimitive(0))
                            put("status", JsonPrimitive("completed"))
                            put("duration_ms", JsonPrimitive(55))
                            put("truncated", JsonPrimitive(false))
                        },
                    )
                } finally {
                    runningCoroutines.remove(commandId)
                }
            }
            runningCoroutines[commandId] = runnerJob
            return runningJob
        }

        override suspend fun getCommandJob(commandId: String): CommandJob =
            jobs[commandId] ?: throw SynkroApiException(
                httpStatus = HttpStatusCode.NotFound,
                code = ErrorCodes.RESOURCE_NOT_FOUND,
                category = ErrorCategory.NOT_FOUND,
                message = "Unknown command job: $commandId",
            )

        override suspend fun cancelCommandJob(clientId: String, commandId: String) {
            runningCoroutines.remove(commandId)?.cancel()
            val current = jobs[commandId]
            if (current != null && current.status == CommandJobStatus.RUNNING) {
                jobs[commandId] = current.copy(
                    status = CommandJobStatus.CANCELED,
                    exitCode = -15,
                    durationMs = 20L,
                    completedAt = nowIso(),
                )
                eventBus.publish(
                    type = WsEventTypes.COMMAND_COMPLETED,
                    topic = WsTopic.COMMANDS,
                    payload = buildJsonObject {
                        put("command_id", JsonPrimitive(commandId))
                        put("exit_code", JsonPrimitive(-15))
                        put("status", JsonPrimitive("canceled"))
                        put("duration_ms", JsonPrimitive(20))
                        put("truncated", JsonPrimitive(false))
                    },
                )
            }
        }
    }
}
