package com.synkro.server.feature.commands

import com.synkro.server.core.events.SynkroEventBus
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.events.contract.WsTopic
import com.synkro.server.core.privileges.OwnerMasterSwitchesStore
import com.synkro.server.core.privileges.ShizukuStateManager
import com.synkro.server.core.server.auth.AuditLogEntry
import com.synkro.server.core.server.auth.AuditLogRedactor
import com.synkro.server.core.server.auth.AuditLogRepository
import com.synkro.server.core.server.auth.AuditOutcome
import com.synkro.server.core.server.contract.CommandCatalogResponse
import com.synkro.server.core.server.contract.CommandCompletedEvent
import com.synkro.server.core.server.contract.CommandExecutionMode
import com.synkro.server.core.server.contract.CommandJob
import com.synkro.server.core.server.contract.CommandJobStatus
import com.synkro.server.core.server.contract.CommandOutputEvent
import com.synkro.server.core.server.contract.CommandOutputStream
import com.synkro.server.core.server.contract.CommandPolicy
import com.synkro.server.core.server.contract.CommandPrivilege
import com.synkro.server.core.server.contract.CommandRiskTier
import com.synkro.server.core.server.contract.CommandTemplate
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.ExecuteCommandRequest
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.http.CommandsController
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-JVM tiered Remote Debugging & Command Execution Engine implementing `CommandsController` (Task S-20):
 * - 3-tier owner policy (`readonly_enabled`, `mutating_enabled`, `arbitrary_shell_enabled`)
 * - Structured safe template catalog (`logcat`, `dumpsys`, `pm`, `am`, `settings`, `wm`, `getprop`) with zero shell interpolation
 * - Shizuku privilege verification (`501 PRIVILEGE_REQUIRED`)
 * - Max 4 concurrent command jobs (`429 RATE_LIMITED`)
 * - Timeout & max-output-bytes capping with live `command.output` / `command.completed` WS streaming
 * - Cancellation via REST or WS `command.cancel`
 * - Redacted audit logging of every execution attempt
 */
class RemoteCommandEngine(
    private val processRunner: CommandProcessRunner,
    private val ownerSwitches: OwnerMasterSwitchesStore,
    private val shizukuStateManager: ShizukuStateManager,
    private val eventBus: SynkroEventBus,
    private val auditLogRepository: AuditLogRepository? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val maxConcurrentCommands: Int = MAX_CONCURRENT_COMMANDS,
    private val clock: Clock = Clock.systemUTC(),
) : CommandsController {

    private data class TemplateDefinition(
        val templateId: String,
        val name: String,
        val description: String,
        val privilege: CommandPrivilege,
        val riskTier: CommandRiskTier,
        val argsSchema: JsonObject,
        val buildArgv: (args: JsonObject, streamOutput: Boolean) -> List<String>,
    )

    private class ActiveJobHandle(
        val commandId: String,
        val process: RunningCommandProcess,
        val canceled: AtomicBoolean = AtomicBoolean(false),
    )

    private val jobs = ConcurrentHashMap<String, CommandJob>()
    private val activeHandles = ConcurrentHashMap<String, ActiveJobHandle>()
    private val slotLock = Any()
    private val reservedCommandIds = HashSet<String>()

    private val templates: List<TemplateDefinition> = listOf(
        TemplateDefinition(
            templateId = "logcat_tail",
            name = "Stream Logcat",
            description = "Read or live-stream Android system logs via Shizuku uid 2000.",
            privilege = CommandPrivilege.SHIZUKU,
            riskTier = CommandRiskTier.READONLY,
            argsSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put(
                            "lines",
                            buildJsonObject {
                                put("type", "integer")
                                put("minimum", 1)
                                put("maximum", 5000)
                            },
                        )
                        put(
                            "tag",
                            buildJsonObject {
                                put("type", "string")
                            },
                        )
                    },
                )
            },
            buildArgv = { args, streamOutput ->
                val lines = (args["lines"]?.jsonPrimitive?.intOrNull ?: 200).coerceIn(1, 5000)
                val tag = args["tag"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                if (tag != null && !SAFE_TOKEN_REGEX.matches(tag)) {
                    throw invalidTemplateArg("tag", "Logcat tag must contain only alphanumeric, '.', '_', '-', or ':' characters.")
                }
                buildList {
                    add("/system/bin/logcat")
                    if (streamOutput) {
                        add("-T")
                        add(lines.toString())
                    } else {
                        add("-d")
                        add("-t")
                        add(lines.toString())
                    }
                    if (tag != null) {
                        add("-s")
                        add("$tag:V")
                    }
                }
            },
        ),
        TemplateDefinition(
            templateId = "dumpsys_battery",
            name = "Dumpsys Battery",
            description = "Inspect Android battery service diagnostics.",
            privilege = CommandPrivilege.SHIZUKU,
            riskTier = CommandRiskTier.READONLY,
            argsSchema = buildJsonObject { put("type", "object") },
            buildArgv = { _, _ -> listOf("/system/bin/dumpsys", "battery") },
        ),
        TemplateDefinition(
            templateId = "dumpsys_meminfo",
            name = "Dumpsys Memory",
            description = "Inspect overall or package memory footprint.",
            privilege = CommandPrivilege.SHIZUKU,
            riskTier = CommandRiskTier.READONLY,
            argsSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put("package", buildJsonObject { put("type", "string") })
                    },
                )
            },
            buildArgv = { args, _ ->
                val pkg = args["package"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                if (pkg != null && !PACKAGE_NAME_REGEX.matches(pkg)) {
                    throw invalidTemplateArg("package", "Invalid Android package name.")
                }
                buildList {
                    add("/system/bin/dumpsys")
                    add("meminfo")
                    if (pkg != null) add(pkg)
                }
            },
        ),
        TemplateDefinition(
            templateId = "pm_list_packages",
            name = "List Installed Packages",
            description = "List installed Android packages (third-party by default).",
            privilege = CommandPrivilege.SHIZUKU,
            riskTier = CommandRiskTier.READONLY,
            argsSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put("filter", buildJsonObject { put("type", "string") })
                    },
                )
            },
            buildArgv = { args, _ ->
                val filter = args["filter"]?.jsonPrimitive?.content?.trim()?.lowercase()
                when (filter) {
                    "all" -> listOf("/system/bin/pm", "list", "packages")
                    "system" -> listOf("/system/bin/pm", "list", "packages", "-s")
                    else -> listOf("/system/bin/pm", "list", "packages", "-3")
                }
            },
        ),
        TemplateDefinition(
            templateId = "getprop_list",
            name = "Read System Properties",
            description = "Read Android build and system properties via getprop.",
            privilege = CommandPrivilege.STANDARD,
            riskTier = CommandRiskTier.READONLY,
            argsSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put("key", buildJsonObject { put("type", "string") })
                    },
                )
            },
            buildArgv = { args, _ ->
                val key = args["key"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                if (key != null && !SAFE_PROP_KEY_REGEX.matches(key)) {
                    throw invalidTemplateArg("key", "Invalid system property key.")
                }
                buildList {
                    add("/system/bin/getprop")
                    if (key != null) add(key)
                }
            },
        ),
        TemplateDefinition(
            templateId = "wm_display_info",
            name = "Window Manager Display Info",
            description = "Query physical/override display size and density.",
            privilege = CommandPrivilege.SHIZUKU,
            riskTier = CommandRiskTier.READONLY,
            argsSchema = buildJsonObject { put("type", "object") },
            buildArgv = { _, _ -> listOf("/system/bin/wm", "size") },
        ),
        TemplateDefinition(
            templateId = "settings_get",
            name = "Read Android Setting",
            description = "Query a single key from system, secure, or global settings.",
            privilege = CommandPrivilege.SHIZUKU,
            riskTier = CommandRiskTier.READONLY,
            argsSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put("namespace", buildJsonObject { put("type", "string") })
                        put("key", buildJsonObject { put("type", "string") })
                    },
                )
            },
            buildArgv = { args, _ ->
                val ns = args["namespace"]?.jsonPrimitive?.content?.trim()?.lowercase().orEmpty()
                val key = args["key"]?.jsonPrimitive?.content?.trim().orEmpty()
                if (ns !in setOf("system", "secure", "global")) {
                    throw invalidTemplateArg("namespace", "Namespace must be system, secure, or global.")
                }
                if (!SAFE_PROP_KEY_REGEX.matches(key)) {
                    throw invalidTemplateArg("key", "Invalid setting key.")
                }
                listOf("/system/bin/settings", "get", ns, key)
            },
        ),
        TemplateDefinition(
            templateId = "am_force_stop",
            name = "Force-Stop Package",
            description = "Stop a misbehaving package cleanly via ActivityManager (Mutating).",
            privilege = CommandPrivilege.SHIZUKU,
            riskTier = CommandRiskTier.MUTATING,
            argsSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put("package", buildJsonObject { put("type", "string") })
                    },
                )
            },
            buildArgv = { args, _ ->
                val pkg = args["package"]?.jsonPrimitive?.content?.trim().orEmpty()
                if (!PACKAGE_NAME_REGEX.matches(pkg)) {
                    throw invalidTemplateArg("package", "Valid Android package name is required.")
                }
                listOf("/system/bin/am", "force-stop", pkg)
            },
        ),
    )

    override suspend fun getCatalog(): CommandCatalogResponse {
        val policy = currentPolicy()
        val shizukuReady = isShizukuReady()
        val mapped = templates.map { def ->
            val tierAllowed = isTierAllowed(policy, def.riskTier)
            val privAllowed = def.privilege == CommandPrivilege.STANDARD || shizukuReady
            CommandTemplate(
                templateId = def.templateId,
                name = def.name,
                description = def.description,
                privilege = def.privilege,
                riskTier = def.riskTier,
                allowedNow = tierAllowed && privAllowed,
                argsSchema = def.argsSchema,
            )
        }
        return CommandCatalogResponse(policy = policy, templates = mapped)
    }

    override suspend fun executeCommand(
        clientId: String,
        request: ExecuteCommandRequest,
    ): CommandJob {
        request.validate()
        val policy = currentPolicy()
        val shizukuReady = isShizukuReady()

        val (argv, privilege, riskTier, auditSummary) = when (request.mode) {
            CommandExecutionMode.TEMPLATE -> {
                val templateId = request.templateId!!
                val def = templates.firstOrNull { it.templateId == templateId }
                    ?: throw SynkroApiException(
                        httpStatus = HttpStatusCode.NotFound,
                        code = ErrorCodes.RESOURCE_NOT_FOUND,
                        category = ErrorCategory.NOT_FOUND,
                        message = "Unknown command template '$templateId'.",
                        retryable = false,
                    )
                enforcePolicyAndPrivilege(
                    clientId = clientId,
                    policy = policy,
                    riskTier = def.riskTier,
                    privilege = def.privilege,
                    shizukuReady = shizukuReady,
                    targetSummary = "template:$templateId",
                )
                val builtArgv = def.buildArgv(request.templateArgs, request.streamOutput)
                Quad(builtArgv, def.privilege, def.riskTier, "template:$templateId")
            }
            CommandExecutionMode.SHELL -> {
                val rawCmd = request.command!!.trim()
                enforcePolicyAndPrivilege(
                    clientId = clientId,
                    policy = policy,
                    riskTier = CommandRiskTier.ARBITRARY,
                    privilege = CommandPrivilege.SHIZUKU,
                    shizukuReady = shizukuReady,
                    targetSummary = "shell:$rawCmd",
                )
                Quad(
                    listOf("/system/bin/sh", "-c", rawCmd),
                    CommandPrivilege.SHIZUKU,
                    CommandRiskTier.ARBITRARY,
                    "shell:$rawCmd",
                )
            }
        }

        val commandId = "cmd_${UUID.randomUUID().toString().replace("-", "").take(20)}"
        synchronized(slotLock) {
            if (reservedCommandIds.size >= maxConcurrentCommands) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.TooManyRequests,
                    code = ErrorCodes.RATE_LIMITED,
                    category = ErrorCategory.RATE_LIMIT,
                    message = "Maximum concurrent command limit ($maxConcurrentCommands) reached.",
                    retryable = true,
                    retryAfterMs = 2_000L,
                )
            }
            reservedCommandIds.add(commandId)
        }

        val startedInstant = clock.instant()
        val startedAt = DateTimeFormatter.ISO_INSTANT.format(startedInstant)

        val handle = try {
            recordAudit(
                clientId = clientId,
                action = "command.execute.${riskTier.name.lowercase()}",
                targetSummary = auditSummary,
                outcome = AuditOutcome.ALLOWED,
            )

            val process = processRunner.start(argv = argv, privilege = privilege)
            ActiveJobHandle(commandId = commandId, process = process).also {
                activeHandles[commandId] = it
            }
        } catch (t: Throwable) {
            activeHandles.remove(commandId)
            synchronized(slotLock) {
                reservedCommandIds.remove(commandId)
            }
            throw t
        }

        val initialJob = CommandJob(
            commandId = commandId,
            status = CommandJobStatus.RUNNING,
            exitCode = null,
            stdout = if (request.streamOutput) null else "",
            stderr = if (request.streamOutput) null else "",
            truncated = false,
            durationMs = null,
            startedAt = startedAt,
            completedAt = null,
        )
        jobs[commandId] = initialJob

        if (request.streamOutput) {
            scope.launch {
                runProcessAndFinalize(
                    handle = handle,
                    startedInstant = startedInstant,
                    startedAt = startedAt,
                    timeoutMs = request.timeoutMs,
                    maxOutputBytes = request.maxOutputBytes,
                    emitStreamEvents = true,
                )
            }
            return initialJob
        }

        val finished = runProcessAndFinalize(
            handle = handle,
            startedInstant = startedInstant,
            startedAt = startedAt,
            timeoutMs = request.timeoutMs,
            maxOutputBytes = request.maxOutputBytes,
            emitStreamEvents = false,
        )
        if (finished.status == CommandJobStatus.TIMED_OUT) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.GatewayTimeout,
                code = ErrorCodes.COMMAND_TIMEOUT,
                category = ErrorCategory.INTERNAL,
                message = "Command '$commandId' timed out after ${request.timeoutMs}ms.",
                details = buildJsonObject {
                    put("command_id", JsonPrimitive(commandId))
                },
                retryable = true,
            )
        }
        return finished
    }

    override suspend fun getCommandJob(commandId: String): CommandJob =
        jobs[commandId] ?: throw SynkroApiException(
            httpStatus = HttpStatusCode.NotFound,
            code = ErrorCodes.RESOURCE_NOT_FOUND,
            category = ErrorCategory.NOT_FOUND,
            message = "Command job '$commandId' not found.",
            retryable = false,
        )

    override suspend fun cancelCommandJob(clientId: String, commandId: String) {
        val handle = activeHandles[commandId]
        if (handle == null) {
            if (!jobs.containsKey(commandId)) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.NotFound,
                    code = ErrorCodes.RESOURCE_NOT_FOUND,
                    category = ErrorCategory.NOT_FOUND,
                    message = "Command job '$commandId' not found.",
                    retryable = false,
                )
            }
            return
        }
        if (handle.canceled.compareAndSet(false, true)) {
            handle.process.destroyForcibly()
            recordAudit(
                clientId = clientId,
                action = "command.cancel",
                targetSummary = "command_id=$commandId",
                outcome = AuditOutcome.ALLOWED,
            )
        }
    }

    /**
     * Stops all active command jobs (e.g., on Kill Switch or service shutdown).
     */
    fun cancelAllActive() {
        for ((_, handle) in activeHandles) {
            handle.canceled.set(true)
            runCatching { handle.process.destroyForcibly() }
        }
        activeHandles.clear()
    }

    private suspend fun runProcessAndFinalize(
        handle: ActiveJobHandle,
        startedInstant: Instant,
        startedAt: String,
        timeoutMs: Long,
        maxOutputBytes: Int,
        emitStreamEvents: Boolean,
    ): CommandJob = withContext(Dispatchers.IO) {
        val totalOutputBytes = AtomicInteger(0)
        val truncatedFlag = AtomicBoolean(false)
        val stdoutBuf = ByteArrayOutputStream()
        val stderrBuf = ByteArrayOutputStream()

        var exitCode: Int? = null
        var timedOut = false
        var failed = false

        try {
            coroutineScope {
                val stdoutJob = async(Dispatchers.IO) {
                    drainStream(
                        commandId = handle.commandId,
                        streamType = CommandOutputStream.STDOUT,
                        input = handle.process.stdout,
                        buffer = stdoutBuf,
                        totalBytes = totalOutputBytes,
                        maxBytes = maxOutputBytes,
                        truncatedFlag = truncatedFlag,
                        emitWs = emitStreamEvents,
                    )
                }
                val stderrJob = async(Dispatchers.IO) {
                    drainStream(
                        commandId = handle.commandId,
                        streamType = CommandOutputStream.STDERR,
                        input = handle.process.stderr,
                        buffer = stderrBuf,
                        totalBytes = totalOutputBytes,
                        maxBytes = maxOutputBytes,
                        truncatedFlag = truncatedFlag,
                        emitWs = emitStreamEvents,
                    )
                }

                exitCode = handle.process.waitForExit(timeoutMs)
                if (exitCode == null && !handle.canceled.get()) {
                    timedOut = true
                    handle.process.destroyForcibly()
                }
                stdoutJob.await()
                stderrJob.await()
            }
        } catch (_: Throwable) {
            if (!handle.canceled.get()) {
                failed = true
            }
            runCatching { handle.process.destroyForcibly() }
        } finally {
            activeHandles.remove(handle.commandId)
            synchronized(slotLock) {
                reservedCommandIds.remove(handle.commandId)
            }
        }

        val completedInstant = clock.instant()
        val durationMs = Duration.between(startedInstant, completedInstant).toMillis().coerceAtLeast(0L)
        val status = when {
            handle.canceled.get() -> CommandJobStatus.CANCELED
            timedOut -> CommandJobStatus.TIMED_OUT
            failed -> CommandJobStatus.FAILED
            else -> CommandJobStatus.COMPLETED
        }

        val finalJob = CommandJob(
            commandId = handle.commandId,
            status = status,
            exitCode = if (status == CommandJobStatus.COMPLETED) exitCode else null,
            stdout = stdoutBuf.toString(Charsets.UTF_8.name()),
            stderr = stderrBuf.toString(Charsets.UTF_8.name()),
            truncated = truncatedFlag.get(),
            durationMs = durationMs,
            startedAt = startedAt,
            completedAt = DateTimeFormatter.ISO_INSTANT.format(completedInstant),
        )
        jobs[handle.commandId] = finalJob
        pruneJobHistory()

        if (emitStreamEvents) {
            val completedEvent = CommandCompletedEvent(
                commandId = handle.commandId,
                exitCode = finalJob.exitCode,
                status = status,
                durationMs = durationMs,
                truncated = finalJob.truncated,
            )
            eventBus.publish(
                type = WsEventTypes.COMMAND_COMPLETED,
                topic = WsTopic.COMMANDS,
                payload = SynkroJson.instance.encodeToJsonElement(completedEvent).jsonObject,
                correlationId = handle.commandId,
            )
        }
        finalJob
    }

    private suspend fun drainStream(
        commandId: String,
        streamType: CommandOutputStream,
        input: InputStream,
        buffer: ByteArrayOutputStream,
        totalBytes: AtomicInteger,
        maxBytes: Int,
        truncatedFlag: AtomicBoolean,
        emitWs: Boolean,
    ) {
        val buf = ByteArray(4096)
        var streamOffset = 0L
        runCatching {
            input.use { stream ->
                while (true) {
                    val read = stream.read(buf)
                    if (read <= 0) break
                    var toKeep = 0
                    while (true) {
                        val prevTotal = totalBytes.get()
                        val remaining = (maxBytes - prevTotal).coerceAtLeast(0)
                        if (remaining <= 0) {
                            truncatedFlag.set(true)
                            toKeep = 0
                            break
                        }
                        val candidate = minOf(read, remaining)
                        if (totalBytes.compareAndSet(prevTotal, prevTotal + candidate)) {
                            toKeep = candidate
                            break
                        }
                    }
                    if (toKeep == 0) continue
                    if (toKeep < read) truncatedFlag.set(true)
                    buffer.write(buf, 0, toKeep)

                    if (emitWs) {
                        val chunkStr = String(buf, 0, toKeep, Charsets.UTF_8)
                        val event = CommandOutputEvent(
                            commandId = commandId,
                            stream = streamType,
                            chunk = chunkStr,
                            offsetBytes = streamOffset,
                            truncated = truncatedFlag.get(),
                        )
                        eventBus.publish(
                            type = WsEventTypes.COMMAND_OUTPUT,
                            topic = WsTopic.COMMANDS,
                            payload = SynkroJson.instance.encodeToJsonElement(event).jsonObject,
                            correlationId = commandId,
                        )
                    }
                    streamOffset += toKeep
                }
            }
        }
    }

    private suspend fun enforcePolicyAndPrivilege(
        clientId: String,
        policy: CommandPolicy,
        riskTier: CommandRiskTier,
        privilege: CommandPrivilege,
        shizukuReady: Boolean,
        targetSummary: String,
    ) {
        if (!isTierAllowed(policy, riskTier)) {
            recordAudit(
                clientId = clientId,
                action = "command.execute.${riskTier.name.lowercase()}",
                targetSummary = targetSummary,
                outcome = AuditOutcome.DENIED,
            )
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.COMMAND_POLICY_DISABLED,
                category = ErrorCategory.PERMISSION,
                message = "Command tier '${riskTier.name.lowercase()}' is disabled by the on-device Command Policy.",
                retryable = false,
                remediation = when (riskTier) {
                    CommandRiskTier.ARBITRARY ->
                        "Enable 'Arbitrary Shell Commands' explicitly in Synkro settings on Android."
                    CommandRiskTier.MUTATING ->
                        "Enable 'Mutating Admin Commands' in Synkro settings on Android."
                    CommandRiskTier.READONLY ->
                        "Enable 'Read-Only Diagnostics' in Synkro settings on Android."
                },
            )
        }
        if (privilege == CommandPrivilege.SHIZUKU && !shizukuReady) {
            recordAudit(
                clientId = clientId,
                action = "command.execute.${riskTier.name.lowercase()}",
                targetSummary = targetSummary,
                outcome = AuditOutcome.DENIED,
            )
            throw SynkroApiException(
                httpStatus = HttpStatusCode.NotImplemented,
                code = ErrorCodes.PRIVILEGE_REQUIRED,
                category = ErrorCategory.PRIVILEGE,
                message = "This command requires active authorized Shizuku (uid 2000) privilege.",
                retryable = false,
                remediation = "Start Shizuku via Wireless Debugging and authorize Synkro on Android.",
            )
        }
    }

    private fun currentPolicy(): CommandPolicy {
        val switches = ownerSwitches.current()
        return CommandPolicy(
            readonlyEnabled = switches.commandsReadonly,
            mutatingEnabled = switches.commandsMutating,
            arbitraryShellEnabled = switches.commandsArbitraryShell,
        )
    }

    private fun isTierAllowed(policy: CommandPolicy, tier: CommandRiskTier): Boolean = when (tier) {
        CommandRiskTier.READONLY -> policy.readonlyEnabled
        CommandRiskTier.MUTATING -> policy.mutatingEnabled
        CommandRiskTier.ARBITRARY -> policy.arbitraryShellEnabled
    }

    private fun isShizukuReady(): Boolean {
        val state = shizukuStateManager.state.value
        return state.binderActive && state.authorized
    }

    private suspend fun recordAudit(
        clientId: String,
        action: String,
        targetSummary: String,
        outcome: AuditOutcome,
    ) {
        val now = clock.instant()
        auditLogRepository?.record(
            AuditLogEntry(
                timestampUtc = DateTimeFormatter.ISO_INSTANT.format(now),
                timestampEpochMs = now.toEpochMilli(),
                clientId = clientId,
                clientName = null,
                sourceIp = null,
                category = "commands",
                action = action,
                targetSummary = AuditLogRedactor.sanitize(targetSummary),
                outcome = outcome,
            ),
        )
    }

    private fun pruneJobHistory() {
        if (jobs.size > MAX_RETAINED_JOBS) {
            val completedIds = jobs.entries
                .filter { it.value.status != CommandJobStatus.RUNNING }
                .sortedBy { it.value.startedAt }
                .take(jobs.size - MAX_RETAINED_JOBS)
                .map { it.key }
            completedIds.forEach { jobs.remove(it) }
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun invalidTemplateArg(field: String, message: String): SynkroApiException = SynkroApiException(
        httpStatus = HttpStatusCode.BadRequest,
        code = ErrorCodes.VALIDATION_ERROR,
        category = ErrorCategory.VALIDATION,
        message = message,
        details = buildJsonObject { put("field", JsonPrimitive(field)) },
        retryable = false,
    )

    companion object {
        const val MAX_CONCURRENT_COMMANDS: Int = 4
        private const val MAX_RETAINED_JOBS: Int = 128
        private val PACKAGE_NAME_REGEX: Regex = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")
        private val SAFE_PROP_KEY_REGEX: Regex = Regex("^[a-zA-Z0-9._-]{1,128}$")
        private val SAFE_TOKEN_REGEX: Regex = Regex("^[a-zA-Z0-9._:-]{1,128}$")
    }
}
