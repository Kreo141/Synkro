package com.synkro.server.core.privileges

import com.synkro.server.core.events.InMemorySynkroEventBus
import com.synkro.server.core.events.PublishedEvent
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.events.contract.WsTopic
import com.synkro.server.core.server.contract.CapabilitiesSnapshot
import com.synkro.server.core.server.contract.FeatureStatus
import com.synkro.server.core.server.contract.SynkroJson
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * Unit tests for Task S-06 CapabilityRegistry, Shizuku transitions, owner switches,
 * deduplication, and capability.changed WebSocket event publishing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CapabilityRegistryTest {

    private class FakeShizukuStateManager(
        initial: ShizukuState = ShizukuState(),
    ) : ShizukuStateManager {
        private val _state = MutableStateFlow(initial)
        override val state: StateFlow<ShizukuState> = _state.asStateFlow()

        override fun startMonitoring() = Unit
        override fun stopMonitoring() = Unit
        override fun refresh(): ShizukuState = _state.value
        override fun requestPermission(requestCode: Int): Boolean = true

        fun emit(next: ShizukuState) {
            _state.value = next
        }
    }

    private class FakePermissionProbe(
        var snapshot: PermissionSnapshot,
    ) : PermissionProbe {
        override fun probe(): PermissionSnapshot = snapshot
    }

    private fun fullPermissions(apiLevel: Int = 35): PermissionSnapshot = PermissionSnapshot(
        apiLevel = apiLevel,
        postNotificationsGranted = true,
        notificationListenerEnabled = true,
        accessibilityServiceEnabled = false,
        smsReadGranted = true,
        smsSendGranted = true,
        smsReceiveGranted = true,
        isDefaultSmsApp = false,
        fineLocationGranted = true,
        backgroundLocationGranted = true,
        allFilesAccessGranted = true,
        legacyStorageGranted = false,
        batteryOptimizationIgnored = true,
        projectionCodecs = setOf("h264", "h265"),
        canNotifyScreenConsent = true,
    )

    @Test
    fun snapshot_withAuthorizedShizukuAndPermissions_matchesCanonicalContractInvariants() {
        val shizuku = FakeShizukuStateManager(ShizukuState(binderActive = true, authorized = true, version = 13, uid = 2000))
        val probe = FakePermissionProbe(fullPermissions(apiLevel = 34))
        val switches = InMemoryOwnerMasterSwitchesStore()
        val bus = InMemorySynkroEventBus()
        val clock = Clock.fixed(Instant.parse("2026-12-10T10:20:00Z"), ZoneOffset.UTC)

        val registry = DefaultCapabilityRegistry(shizuku, probe, switches, bus, clock)
        val snap = registry.snapshot()

        assertTrue(snap.shizukuActive)
        assertTrue(snap.shizukuAuthorized)
        assertEquals(FeatureStatus.AVAILABLE, snap.features.screenStream.status)
        assertFalse(snap.features.screenStream.degraded)
        assertEquals("shizuku_scrcpy", snap.features.screenStream.details["backend"]?.jsonPrimitive?.content)

        assertEquals(FeatureStatus.AVAILABLE, snap.features.screenInput.status)
        assertEquals(true, snap.features.screenInput.details["can_inject_keycodes"]?.jsonPrimitive?.boolean)

        assertEquals(FeatureStatus.AVAILABLE, snap.features.sms.status)
        assertTrue(snap.features.sms.degraded)
        assertEquals(false, snap.features.sms.details["can_delete"]?.jsonPrimitive?.boolean)
        assertEquals(false, snap.features.sms.details["can_mark_read"]?.jsonPrimitive?.boolean)

        assertEquals(FeatureStatus.AVAILABLE, snap.features.commands.status)
        assertEquals(true, snap.features.commands.details["readonly_enabled"]?.jsonPrimitive?.boolean)
        assertEquals(false, snap.features.commands.details["mutating_enabled"]?.jsonPrimitive?.boolean)
        assertEquals(false, snap.features.commands.details["arbitrary_shell_enabled"]?.jsonPrimitive?.boolean)

        assertEquals(FeatureStatus.AVAILABLE, snap.features.files.status)
        assertEquals("all_files", snap.features.files.details["access_mode"]?.jsonPrimitive?.content)
        val restricted = snap.features.files.details["restricted_paths"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("/Android/data", "/Android/obb"), restricted)

        assertEquals(false, snap.features.connectivity.details["radio_toggle_enabled"]?.jsonPrimitive?.boolean)
        assertEquals(FeatureStatus.AVAILABLE, snap.features.battery.status)
    }

    @Test
    fun shizukuTransitionsAndOwnerSwitches_emitCapabilityChangedAndDeduplicateNoOps() = runTest {
        val shizuku = FakeShizukuStateManager(ShizukuState(binderActive = false, authorized = false))
        val probe = FakePermissionProbe(fullPermissions(apiLevel = 35))
        val switches = InMemoryOwnerMasterSwitchesStore()
        val bus = InMemorySynkroEventBus()

        val collected = mutableListOf<PublishedEvent>()
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            bus.events.collect { collected.add(it) }
        }

        val registry = DefaultCapabilityRegistry(shizuku, probe, switches, bus)
        registry.startObserving(backgroundScope)
        testScheduler.runCurrent()

        // Initial state: Shizuku inactive -> fallback media_projection + commands privilege_required
        val initial = registry.snapshot()
        assertFalse(initial.shizukuActive)
        assertEquals("media_projection", initial.features.screenStream.details["backend"]?.jsonPrimitive?.content)
        assertTrue(initial.features.screenStream.degraded)
        assertEquals(FeatureStatus.PRIVILEGE_REQUIRED, initial.features.commands.status)

        // Calling refreshAndNotify with NO semantic change must NOT emit duplicate event
        registry.refreshAndNotify()
        assertEquals(0, collected.size)

        // Shizuku becomes active & authorized -> emits capability.changed
        shizuku.emit(ShizukuState(binderActive = true, authorized = true, version = 13, uid = 2000))
        testScheduler.runCurrent()

        assertEquals(1, collected.size)
        val firstEvent = collected[0]
        assertEquals(WsEventTypes.CAPABILITY_CHANGED, firstEvent.envelope.type)
        assertEquals(WsTopic.CAPABILITIES, firstEvent.topic)
        val decodedFirst = SynkroJson.instance.decodeFromJsonElement<CapabilitiesSnapshot>(firstEvent.envelope.payload)
        assertTrue(decodedFirst.shizukuActive)
        assertTrue(decodedFirst.shizukuAuthorized)
        assertEquals(FeatureStatus.AVAILABLE, decodedFirst.features.commands.status)

        // Owner toggles off screenInput (View-Only Mode) -> emits second capability.changed
        switches.update { it.copy(screenInput = false) }
        testScheduler.runCurrent()

        assertEquals(2, collected.size)
        val decodedSecond = SynkroJson.instance.decodeFromJsonElement<CapabilitiesSnapshot>(collected[1].envelope.payload)
        assertEquals(FeatureStatus.DISABLED_BY_OWNER, decodedSecond.features.screenInput.status)

        // Shizuku dies -> emits third capability.changed reverting commands to PRIVILEGE_REQUIRED
        shizuku.emit(ShizukuState(binderActive = false, authorized = false))
        testScheduler.runCurrent()

        assertEquals(3, collected.size)
        val decodedThird = SynkroJson.instance.decodeFromJsonElement<CapabilitiesSnapshot>(collected[2].envelope.payload)
        assertFalse(decodedThird.shizukuActive)
        assertEquals(FeatureStatus.PRIVILEGE_REQUIRED, decodedThird.features.commands.status)

        collectJob.cancel()
    }

    @Test
    fun android13PlusMissingPermissions_includeRestrictedSettingsRemediationHint() {
        val shizuku = FakeShizukuStateManager(ShizukuState(binderActive = false, authorized = false))
        val probe = FakePermissionProbe(
            PermissionSnapshot(
                apiLevel = 35,
                notificationListenerEnabled = false,
                accessibilityServiceEnabled = false,
                smsReadGranted = false,
                smsSendGranted = false,
            ),
        )
        val switches = InMemoryOwnerMasterSwitchesStore()
        val bus = InMemorySynkroEventBus()

        val registry = DefaultCapabilityRegistry(shizuku, probe, switches, bus)
        val snap = registry.snapshot()

        assertEquals(FeatureStatus.PERMISSION_REQUIRED, snap.features.notifications.status)
        assertEquals(true, snap.features.notifications.details["restricted_setting_hint"]?.jsonPrimitive?.boolean)
        assertNotNull(snap.features.notifications.remediation)
        assertTrue(snap.features.notifications.remediation!!.contains("Allow restricted settings"))
        assertTrue(snap.features.notifications.remediation!!.contains("Android 13+"))
        assertFalse(snap.features.notifications.remediation!!.contains("13-15"))

        assertEquals(FeatureStatus.PERMISSION_REQUIRED, snap.features.sms.status)
        assertTrue(snap.features.sms.remediation!!.contains("Allow restricted settings"))
        assertTrue(snap.features.sms.remediation!!.contains("Android 13+"))

        assertEquals(FeatureStatus.PERMISSION_REQUIRED, snap.features.screenInput.status)
        assertTrue(snap.features.screenInput.remediation!!.contains("Allow restricted settings"))
        assertTrue(snap.features.screenInput.remediation!!.contains("Android 13+"))
    }

    @Test
    fun fallbackChecksHardwareConsentDeliveryAndLiveAccessibilityAccess() = runTest {
        val probe = FakePermissionProbe(fullPermissions().copy(projectionCodecs = setOf("h264")))
        val switches = InMemoryOwnerMasterSwitchesStore()
        val registry = DefaultCapabilityRegistry(FakeShizukuStateManager(), probe, switches, InMemorySynkroEventBus())

        val initial = registry.snapshot().features
        assertEquals(FeatureStatus.AVAILABLE, initial.screenStream.status)
        assertEquals("h264", initial.screenStream.details["supported_codecs"]!!.jsonArray.single().jsonPrimitive.content)
        assertTrue(initial.screenStream.details["requires_consent_each_session"]!!.jsonPrimitive.boolean)
        assertEquals(FeatureStatus.PERMISSION_REQUIRED, initial.screenInput.status)

        probe.snapshot = probe.snapshot.copy(accessibilityServiceEnabled = true, canNotifyScreenConsent = false)
        val bound = registry.refreshAndNotify().features
        assertEquals(FeatureStatus.PERMISSION_REQUIRED, bound.screenStream.status)
        assertEquals(FeatureStatus.AVAILABLE, bound.screenInput.status)
        assertTrue(bound.screenInput.degraded)
        assertTrue(bound.screenInput.details["can_inject_touch"]!!.jsonPrimitive.boolean)
        assertFalse(bound.screenInput.details["can_inject_keycodes"]!!.jsonPrimitive.boolean)

        switches.update { it.copy(screenInput = false) }
        assertEquals(FeatureStatus.DISABLED_BY_OWNER, registry.snapshot().features.screenInput.status)
        switches.update { it.copy(screenInput = true) }
        probe.snapshot = probe.snapshot.copy(accessibilityServiceEnabled = false, projectionCodecs = emptySet())
        val revoked = registry.refreshAndNotify().features
        assertEquals(FeatureStatus.UNSUPPORTED_ON_OS, revoked.screenStream.status)
        assertEquals(FeatureStatus.PERMISSION_REQUIRED, revoked.screenInput.status)
    }

    @Test
    fun displayRotationMapper_onlyEmitsCanonicalSchemaDegrees() {
        assertEquals(0, DisplayRotationMapper.surfaceRotationToDegrees(0))
        assertEquals(90, DisplayRotationMapper.surfaceRotationToDegrees(1))
        assertEquals(180, DisplayRotationMapper.surfaceRotationToDegrees(2))
        assertEquals(270, DisplayRotationMapper.surfaceRotationToDegrees(3))
        assertEquals(0, DisplayRotationMapper.surfaceRotationToDegrees(99))
    }
}
