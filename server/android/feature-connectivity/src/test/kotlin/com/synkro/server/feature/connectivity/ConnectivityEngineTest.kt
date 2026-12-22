package com.synkro.server.feature.connectivity

import com.synkro.server.core.events.InMemorySynkroEventBus
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.privileges.InMemoryOwnerMasterSwitchesStore
import com.synkro.server.core.privileges.OwnerSwitchesSnapshot
import com.synkro.server.core.privileges.ShizukuState
import com.synkro.server.core.privileges.ShizukuStateManager
import com.synkro.server.core.server.contract.ActiveTransport
import com.synkro.server.core.server.contract.CellularInfo
import com.synkro.server.core.server.contract.CellularNetworkType
import com.synkro.server.core.server.contract.ConnectivityStatus
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.RadioToggleRequest
import com.synkro.server.core.server.contract.RadioType
import com.synkro.server.core.server.contract.TailscaleInfo
import com.synkro.server.core.server.contract.WifiInfo
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pure-JVM unit tests for `:feature-connectivity` (Task S-14):
 * - Tailscale CGNAT (`100.64.0.0/10`) & TUN interface detection
 * - Deduplicated `connectivity.changed` WS event emission
 * - Owner master switch (`403 FEATURE_DISABLED_BY_OWNER`) & Shizuku (`501 PRIVILEGE_REQUIRED`) guards
 * - Sole-radio safety guard (`409 RADIO_SAFETY_BLOCKED`) & `force: true` override
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectivityEngineTest {

    private class FakeShizukuManager(initial: ShizukuState) : ShizukuStateManager {
        private val mutable = MutableStateFlow(initial)
        override val state: StateFlow<ShizukuState> = mutable
        override fun startMonitoring() = Unit
        override fun stopMonitoring() = Unit
        override fun refresh(): ShizukuState = mutable.value
        override fun requestPermission(requestCode: Int): Boolean = true
        fun setState(next: ShizukuState) {
            mutable.value = next
        }
    }

    private fun status(
        wifiConnected: Boolean,
        cellularConnected: Boolean,
        activeTransport: ActiveTransport = when {
            wifiConnected -> ActiveTransport.WIFI
            cellularConnected -> ActiveTransport.CELLULAR
            else -> ActiveTransport.NONE
        },
        updatedAt: String = "2026-12-10T10:20:00Z",
    ): ConnectivityStatus = ConnectivityStatus(
        online = wifiConnected || cellularConnected,
        activeTransport = activeTransport,
        wifi = WifiInfo(connected = wifiConnected, ssid = if (wifiConnected) "HomeWiFi" else null),
        cellular = CellularInfo(
            connected = cellularConnected,
            networkType = if (cellularConnected) CellularNetworkType.FIVE_G else null,
            carrierName = if (cellularConnected) "Carrier" else null,
            isMetered = true,
        ),
        tailscale = TailscaleInfo(vpnActive = true, tailscaleIp = "100.88.12.34", interfaceName = "tun0"),
        batteryOptimizationExempt = true,
        updatedAt = updatedAt,
    )

    @Test
    fun tailscaleDetector_identifiesCgnatRangeAndTunInterface() {
        assertTrue(TailscaleDetector.isTailscaleCgnatIpv4("100.64.0.1"))
        assertTrue(TailscaleDetector.isTailscaleCgnatIpv4("100.88.12.34"))
        assertTrue(TailscaleDetector.isTailscaleCgnatIpv4("100.127.255.254"))
        assertFalse(TailscaleDetector.isTailscaleCgnatIpv4("100.63.255.255"))
        assertFalse(TailscaleDetector.isTailscaleCgnatIpv4("100.128.0.0"))
        assertFalse(TailscaleDetector.isTailscaleCgnatIpv4("192.168.1.42"))

        val detected = TailscaleDetector.detectFromInterfaces(
            interfaces = listOf(
                TailscaleDetector.InterfaceSnapshot("wlan0", true, listOf("192.168.1.42")),
                TailscaleDetector.InterfaceSnapshot("tailscale0", true, listOf("100.101.5.9")),
            ),
            vpnTransportActive = true,
        )
        assertTrue(detected.vpnActive)
        assertEquals("100.101.5.9", detected.tailscaleIp)
        assertEquals("tailscale0", detected.interfaceName)
    }

    @Test
    fun connectivitySnapshot_deduplicatesIdenticalSemanticUpdates() = runTest {
        val eventBus = InMemorySynkroEventBus()
        val events = mutableListOf<com.synkro.server.core.events.contract.WsEnvelope>()
        backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
            eventBus.events.collect { events.add(it.envelope) }
        }
        val engine = ConnectivityEngine(
            snapshotProvider = { status(wifiConnected = true, cellularConnected = false) },
            radioExecutor = { _, _ -> },
            ownerSwitches = InMemoryOwnerMasterSwitchesStore(),
            shizukuStateManager = FakeShizukuManager(ShizukuState(binderActive = true, authorized = true)),
            eventBus = eventBus,
        )

        assertTrue(engine.onConnectivitySnapshot(status(wifiConnected = true, cellularConnected = false, updatedAt = "2026-12-10T10:20:00Z")))
        assertFalse(engine.onConnectivitySnapshot(status(wifiConnected = true, cellularConnected = false, updatedAt = "2026-12-10T10:20:05Z")))
        assertTrue(engine.onConnectivitySnapshot(status(wifiConnected = false, cellularConnected = true, updatedAt = "2026-12-10T10:20:10Z")))

        assertEquals(2, events.size)
        assertTrue(events.all { it.type == WsEventTypes.CONNECTIVITY_CHANGED })
    }

    @Test
    fun toggleRadio_enforcesOwnerSwitchShizukuAndSoleRadioSafetyGuard() = runTest {
        var currentStatus = status(wifiConnected = true, cellularConnected = false)
        val executed = mutableListOf<Pair<RadioType, Boolean>>()
        val switches = InMemoryOwnerMasterSwitchesStore(OwnerSwitchesSnapshot(connectivityRadioToggle = false))
        val shizuku = FakeShizukuManager(ShizukuState(binderActive = false, authorized = false))
        val engine = ConnectivityEngine(
            snapshotProvider = { currentStatus },
            radioExecutor = { radio, enabled -> executed.add(radio to enabled) },
            ownerSwitches = switches,
            shizukuStateManager = shizuku,
            eventBus = InMemorySynkroEventBus(),
        )

        // 1. Default owner switch OFF -> 403 FEATURE_DISABLED_BY_OWNER
        try {
            engine.toggleRadio(RadioToggleRequest(RadioType.WIFI, enabled = false, force = false))
            fail("Expected FEATURE_DISABLED_BY_OWNER")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.Forbidden, ex.httpStatus)
            assertEquals(ErrorCodes.FEATURE_DISABLED_BY_OWNER, ex.code)
        }

        // 2. Owner switch ON, Shizuku inactive -> 501 PRIVILEGE_REQUIRED
        switches.update { it.copy(connectivityRadioToggle = true) }
        try {
            engine.toggleRadio(RadioToggleRequest(RadioType.WIFI, enabled = false, force = false))
            fail("Expected PRIVILEGE_REQUIRED")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.NotImplemented, ex.httpStatus)
            assertEquals(ErrorCodes.PRIVILEGE_REQUIRED, ex.code)
        }

        // 3. Shizuku authorized, Wi-Fi is sole active radio -> 409 RADIO_SAFETY_BLOCKED
        shizuku.setState(ShizukuState(binderActive = true, authorized = true))
        try {
            engine.toggleRadio(RadioToggleRequest(RadioType.WIFI, enabled = false, force = false))
            fail("Expected RADIO_SAFETY_BLOCKED")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.Conflict, ex.httpStatus)
            assertEquals(ErrorCodes.RADIO_SAFETY_BLOCKED, ex.code)
        }
        assertTrue(executed.isEmpty())

        // 4. force=true overrides sole-radio safety guard
        engine.toggleRadio(RadioToggleRequest(RadioType.WIFI, enabled = false, force = true))
        assertEquals(listOf(RadioType.WIFI to false), executed)

        // 5. When both Wi-Fi and Cellular are connected, disabling Wi-Fi without force succeeds
        currentStatus = status(wifiConnected = true, cellularConnected = true)
        engine.toggleRadio(RadioToggleRequest(RadioType.WIFI, enabled = false, force = false))
        assertEquals(listOf(RadioType.WIFI to false, RadioType.WIFI to false), executed)
    }
}
