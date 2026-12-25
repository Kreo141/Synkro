package com.synkro.server.feature.commands

import com.synkro.server.core.events.InMemorySynkroEventBus
import com.synkro.server.core.events.contract.WsEnvelope
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.privileges.InMemoryOwnerMasterSwitchesStore
import com.synkro.server.core.privileges.OwnerSwitchesSnapshot
import com.synkro.server.core.privileges.ShizukuState
import com.synkro.server.core.privileges.ShizukuStateManager
import com.synkro.server.core.server.auth.AuditLogEntry
import com.synkro.server.core.server.auth.AuditLogRepository
import com.synkro.server.core.server.contract.CommandCompletedEvent
import com.synkro.server.core.server.contract.CommandExecutionMode
import com.synkro.server.core.server.contract.CommandJobStatus
import com.synkro.server.core.server.contract.CommandOutputEvent
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.ExecuteCommandRequest
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Pure-JVM unit tests for `:feature-commands` (Task S-20):
 * - 3-tier CommandPolicy enforcement (`readonly`, `mutating`, `arbitrary`)
 * - Shizuku privilege check (`501 PRIVILEGE_REQUIRED`)
 * - Structured template argument injection rejection
 * - Live WS `command.output` + `command.completed` streaming, truncation, cancellation & audit log redaction
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteCommandEngineTest {

    private class FakeShizuku(initial: ShizukuState) : ShizukuStateManager {
        private val mutable = MutableStateFlow(initial)
        override val state: StateFlow<ShizukuState> = mutable
        override fun startMonitoring() = Unit
        override fun stopMonitoring() = Unit
        override fun refresh(): ShizukuState = mutable.value
        override fun requestPermission(requestCode: Int): Boolean = true
        fun set(next: ShizukuState) {
            mutable.value = next
        }
    }

    private class FakeAuditRepo : AuditLogRepository {
        val entries = mutableListOf<AuditLogEntry>()
        override suspend fun record(entry: AuditLogEntry) {
            entries.add(entry)
        }

        override suspend fun recent(limit: Int): List<AuditLogEntry> = entries.takeLast(limit)
        override suspend fun pruneOlderThan(cutoffEpochMs: Long): Int = 0
    }

    @Test
    fun policyTiersShizukuPrivilegeAndArgInjectionAreStrictlyEnforced() = runTest {
        val switches = InMemoryOwnerMasterSwitchesStore(
            OwnerSwitchesSnapshot(
                commandsReadonly = true,
                commandsMutating = false,
                commandsArbitraryShell = false,
            ),
        )
        val shizuku = FakeShizuku(ShizukuState(binderActive = false, authorized = false))
        val audit = FakeAuditRepo()

        val engine = RemoteCommandEngine(
            processRunner = { _, _ ->
                object : RunningCommandProcess {
                    override val stdout: InputStream = ByteArrayInputStream("ok\n".toByteArray())
                    override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
                    override fun waitForExit(timeoutMs: Long): Int = 0
                    override fun destroyForcibly() = Unit
                }
            },
            ownerSwitches = switches,
            shizukuStateManager = shizuku,
            eventBus = InMemorySynkroEventBus(),
            auditLogRepository = audit,
        )

        // 1. Arbitrary shell blocked by default -> 403 COMMAND_POLICY_DISABLED
        try {
            engine.executeCommand(
                "cli_1",
                ExecuteCommandRequest(mode = CommandExecutionMode.SHELL, command = "id"),
            )
            fail("Expected COMMAND_POLICY_DISABLED")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.Forbidden, ex.httpStatus)
            assertEquals(ErrorCodes.COMMAND_POLICY_DISABLED, ex.code)
        }

        // 2. Shizuku readonly template while Shizuku is down -> 501 PRIVILEGE_REQUIRED
        try {
            engine.executeCommand(
                "cli_1",
                ExecuteCommandRequest(mode = CommandExecutionMode.TEMPLATE, templateId = "logcat_tail"),
            )
            fail("Expected PRIVILEGE_REQUIRED")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.NotImplemented, ex.httpStatus)
            assertEquals(ErrorCodes.PRIVILEGE_REQUIRED, ex.code)
        }

        // 3. Standard readonly template (getprop_list) works even without Shizuku!
        val standardJob = engine.executeCommand(
            "cli_1",
            ExecuteCommandRequest(mode = CommandExecutionMode.TEMPLATE, templateId = "getprop_list"),
        )
        assertEquals(CommandJobStatus.COMPLETED, standardJob.status)
        assertEquals("ok\n", standardJob.stdout)

        // 4. Enable Shizuku + mutating tier, verify injection payload is rejected by template validator
        shizuku.set(ShizukuState(binderActive = true, authorized = true))
        switches.update { it.copy(commandsMutating = true) }
        try {
            engine.executeCommand(
                "cli_1",
                ExecuteCommandRequest(
                    mode = CommandExecutionMode.TEMPLATE,
                    templateId = "am_force_stop",
                    templateArgs = buildJsonObject { put("package", JsonPrimitive("com.foo; rm -rf /")) },
                ),
            )
            fail("Expected VALIDATION_ERROR on shell metacharacters")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.BadRequest, ex.httpStatus)
            assertEquals(ErrorCodes.VALIDATION_ERROR, ex.code)
        }

        // 5. Audit log redacts sensitive tokens when arbitrary shell is enabled
        switches.update { it.copy(commandsArbitraryShell = true) }
        engine.executeCommand(
            "cli_1",
            ExecuteCommandRequest(
                mode = CommandExecutionMode.SHELL,
                command = "echo token=supersecret123",
            ),
        )
        assertFalse(audit.entries.last().targetSummary.contains("supersecret123"))
        assertTrue(audit.entries.last().targetSummary.contains("[REDACTED]"))
    }

    @Test
    fun streamingCommandEmitsOutputCompletedAndSupportsCancellation() = kotlinx.coroutines.runBlocking {
        val eventBus = InMemorySynkroEventBus()
        val wsEvents = java.util.Collections.synchronizedList(mutableListOf<WsEnvelope>())
        val firstOutputLatch = CountDownLatch(1)
        val completedLatch = CountDownLatch(1)
        val collectorJob = launch(kotlinx.coroutines.Dispatchers.Default) {
            eventBus.events.collect { published ->
                wsEvents.add(published.envelope)
                if (published.envelope.type == WsEventTypes.COMMAND_OUTPUT) {
                    firstOutputLatch.countDown()
                }
                if (published.envelope.type == WsEventTypes.COMMAND_COMPLETED) {
                    completedLatch.countDown()
                }
            }
        }
        val switches = InMemoryOwnerMasterSwitchesStore(OwnerSwitchesSnapshot(commandsReadonly = true))
        val shizuku = FakeShizuku(ShizukuState(binderActive = true, authorized = true))

        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut)
        val destroyed = CountDownLatch(1)

        val engine = RemoteCommandEngine(
            processRunner = { _, _ ->
                object : RunningCommandProcess {
                    override val stdout: InputStream = pipeIn
                    override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
                    override fun waitForExit(timeoutMs: Long): Int? {
                        destroyed.await(timeoutMs, TimeUnit.MILLISECONDS)
                        return 143
                    }

                    override fun destroyForcibly() {
                        runCatching { pipeOut.close() }
                        destroyed.countDown()
                    }
                }
            },
            ownerSwitches = switches,
            shizukuStateManager = shizuku,
            eventBus = eventBus,
        )

        try {
            val job = engine.executeCommand(
                "cli_1",
                ExecuteCommandRequest(
                    mode = CommandExecutionMode.TEMPLATE,
                    templateId = "logcat_tail",
                    streamOutput = true,
                ),
            )
            assertEquals(CommandJobStatus.RUNNING, job.status)

            pipeOut.write("I/Synkro: streaming line 1\n".toByteArray())
            pipeOut.flush()
            assertTrue("Expected command.output event", firstOutputLatch.await(5, TimeUnit.SECONDS))

            engine.cancelCommandJob("cli_1", job.commandId)
            assertTrue("Expected command.completed event", completedLatch.await(5, TimeUnit.SECONDS))

            val finalJob = engine.getCommandJob(job.commandId)
            assertEquals(CommandJobStatus.CANCELED, finalJob.status)

            val snapshot = wsEvents.toList()
            val outputEvts = snapshot
                .filter { it.type == WsEventTypes.COMMAND_OUTPUT }
                .map { SynkroJson.instance.decodeFromJsonElement<CommandOutputEvent>(it.payload) }
            assertTrue(outputEvts.any { it.chunk.contains("streaming line 1") })

            val completedEvts = snapshot
                .filter { it.type == WsEventTypes.COMMAND_COMPLETED }
                .map { SynkroJson.instance.decodeFromJsonElement<CommandCompletedEvent>(it.payload) }
            assertEquals(1, completedEvts.size)
            assertEquals(CommandJobStatus.CANCELED, completedEvts[0].status)
        } finally {
            collectorJob.cancel()
        }
    }

    @Test
    fun concurrentCommandSlotLimitAndMaxOutputBytesAreStrictlyEnforced() = runTest {
        val switches = InMemoryOwnerMasterSwitchesStore(
            OwnerSwitchesSnapshot(commandsReadonly = true),
        )
        val shizuku = FakeShizuku(ShizukuState(binderActive = true, authorized = true))
        val release = CountDownLatch(1)
        val started = CountDownLatch(2)

        val engine = RemoteCommandEngine(
            processRunner = { _, _ ->
                object : RunningCommandProcess {
                    override val stdout: InputStream = ByteArrayInputStream("A".repeat(400).toByteArray())
                    override val stderr: InputStream = ByteArrayInputStream("B".repeat(400).toByteArray())
                    override fun waitForExit(timeoutMs: Long): Int {
                        started.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        return 0
                    }
                    override fun destroyForcibly() {
                        release.countDown()
                    }
                }
            },
            ownerSwitches = switches,
            shizukuStateManager = shizuku,
            eventBus = InMemorySynkroEventBus(),
            maxConcurrentCommands = 2,
        )

        val jobs = (1..4).map {
            async(Dispatchers.IO) {
                runCatching {
                    engine.executeCommand(
                        "cli_1",
                        ExecuteCommandRequest(
                            mode = CommandExecutionMode.TEMPLATE,
                            templateId = "getprop_list",
                            maxOutputBytes = 256,
                            streamOutput = false,
                        ),
                    )
                }
            }
        }
        assertTrue("Expected 2 slots to start", started.await(5, TimeUnit.SECONDS))
        release.countDown()
        val outcomes = jobs.awaitAll()

        val succeeded = outcomes.mapNotNull { it.getOrNull() }
        val rejected = outcomes.mapNotNull { it.exceptionOrNull() as? SynkroApiException }
        assertTrue("Expected at least 1 rate-limited command", rejected.isNotEmpty())
        assertTrue(rejected.all { it.httpStatus == HttpStatusCode.TooManyRequests && it.code == ErrorCodes.RATE_LIMITED })
        for (job in succeeded) {
            val totalLen = (job.stdout?.length ?: 0) + (job.stderr?.length ?: 0)
            assertTrue("Total captured output ($totalLen) must not exceed maxOutputBytes (256)", totalLen <= 256)
            assertTrue(job.truncated)
        }
    }
}
