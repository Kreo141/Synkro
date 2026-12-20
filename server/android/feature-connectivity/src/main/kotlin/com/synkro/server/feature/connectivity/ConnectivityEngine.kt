package com.synkro.server.feature.connectivity

import com.synkro.server.core.events.SynkroEventBus
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.events.contract.WsTopic
import com.synkro.server.core.privileges.OwnerMasterSwitchesStore
import com.synkro.server.core.privileges.ShizukuStateManager
import com.synkro.server.core.server.contract.ActiveTransport
import com.synkro.server.core.server.contract.CellularInfo
import com.synkro.server.core.server.contract.ConnectivityStatus
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.RadioToggleRequest
import com.synkro.server.core.server.contract.RadioType
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.contract.TailscaleInfo
import com.synkro.server.core.server.contract.WifiInfo
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/**
 * Abstraction for executing privileged radio toggles (`svc wifi` / `svc data`) via Shizuku.
 */
fun interface RadioCommandExecutor {
    suspend fun setRadioEnabled(radio: RadioType, enabled: Boolean)
}

/**
 * Pure-JVM connectivity snapshot manager, deduplicated `connectivity.changed` publisher,
 * and guarded Shizuku radio toggle engine with sole-radio safety guard (Task S-14).
 */
class ConnectivityEngine(
    private val snapshotProvider: () -> ConnectivityStatus,
    private val radioExecutor: RadioCommandExecutor,
    private val ownerSwitches: OwnerMasterSwitchesStore,
    private val shizukuStateManager: ShizukuStateManager,
    private val eventBus: SynkroEventBus,
) : ConnectivityFeature {

    private data class SemanticConnectivity(
        val online: Boolean,
        val activeTransport: ActiveTransport,
        val wifi: WifiInfo,
        val cellular: CellularInfo,
        val tailscale: TailscaleInfo,
        val batteryOptimizationExempt: Boolean,
    )

    private val mutex = Mutex()
    private var lastPublishedSemantic: SemanticConnectivity? = null

    override suspend fun getConnectivity(): ConnectivityStatus = snapshotProvider()

    /**
     * Publishes `connectivity.changed` only when semantic connectivity fields differ from
     * the last emitted snapshot (suppressing duplicate timestamp-only callback bursts).
     */
    suspend fun onConnectivitySnapshot(status: ConnectivityStatus): Boolean = mutex.withLock {
        val nextSemantic = status.toSemantic()
        if (nextSemantic == lastPublishedSemantic) {
            return@withLock false
        }
        lastPublishedSemantic = nextSemantic
        val payload = SynkroJson.instance.encodeToJsonElement(status).jsonObject
        eventBus.publish(
            type = WsEventTypes.CONNECTIVITY_CHANGED,
            topic = WsTopic.CONNECTIVITY,
            payload = payload,
        )
        true
    }

    override suspend fun toggleRadio(request: RadioToggleRequest): ConnectivityStatus {
        // 1. Owner master switch (default OFF)
        if (!ownerSwitches.current().connectivityRadioToggle) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.FEATURE_DISABLED_BY_OWNER,
                category = ErrorCategory.PERMISSION,
                message = "Remote radio control is disabled by the device owner.",
                details = buildJsonObject {
                    put("radio", JsonPrimitive(request.radio.wireName()))
                },
                retryable = false,
                remediation = "Enable 'Connectivity Radio Control' in the Synkro Android companion app.",
            )
        }

        // 2. Active & authorized Shizuku privilege check (501 PRIVILEGE_REQUIRED per ERROR_HANDLING.md & openapi.yaml)
        val shizuku = shizukuStateManager.refresh()
        if (!shizuku.binderActive || !shizuku.authorized) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.NotImplemented,
                code = ErrorCodes.PRIVILEGE_REQUIRED,
                category = ErrorCategory.PRIVILEGE,
                message = "Toggling Wi-Fi or mobile data requires an active, authorized Shizuku session.",
                details = buildJsonObject {
                    put("shizuku_active", JsonPrimitive(shizuku.binderActive))
                    put("shizuku_authorized", JsonPrimitive(shizuku.authorized))
                },
                retryable = false,
                remediation = "Start Shizuku via Wireless Debugging and authorize Synkro on the Android device.",
            )
        }

        // 3. Sole-radio safety guard: refuse to disable the ONLY active connectivity transport unless force=true.
        val current = snapshotProvider()
        if (!request.enabled && !request.force && isSoleActiveRadio(current, request.radio)) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Conflict,
                code = ErrorCodes.RADIO_SAFETY_BLOCKED,
                category = ErrorCategory.CONFLICT,
                message = "Refusing to disable '${request.radio.wireName()}' because it is the sole active network transport and would strand the device offline.",
                details = buildJsonObject {
                    put("radio", JsonPrimitive(request.radio.wireName()))
                    put("sole_active_radio", JsonPrimitive(true))
                    put("active_transport", JsonPrimitive(current.activeTransport.wireName()))
                },
                retryable = false,
                remediation = "Ensure another network transport is connected before disabling this radio, or pass force: true explicitly.",
            )
        }

        // 4. Execute privileged radio toggle via Shizuku
        radioExecutor.setRadioEnabled(request.radio, request.enabled)

        // 5. Return refreshed connectivity snapshot and emit change event if updated
        val updated = snapshotProvider()
        onConnectivitySnapshot(updated)
        return updated
    }

    private fun ConnectivityStatus.toSemantic(): SemanticConnectivity = SemanticConnectivity(
        online = online,
        activeTransport = activeTransport,
        wifi = wifi,
        cellular = cellular,
        tailscale = tailscale,
        batteryOptimizationExempt = batteryOptimizationExempt,
    )

    companion object {
        /**
         * Returns true if disabling [radio] would leave the device with no remaining active
         * network transport (Wi-Fi, Cellular, or Ethernet).
         */
        fun isSoleActiveRadio(status: ConnectivityStatus, radio: RadioType): Boolean {
            val hasEthernet = status.activeTransport == ActiveTransport.ETHERNET
            return when (radio) {
                RadioType.WIFI ->
                    status.wifi.connected && !status.cellular.connected && !hasEthernet
                RadioType.MOBILE_DATA ->
                    status.cellular.connected && !status.wifi.connected && !hasEthernet
            }
        }

        private fun RadioType.wireName(): String = when (this) {
            RadioType.WIFI -> "wifi"
            RadioType.MOBILE_DATA -> "mobile_data"
        }

        private fun ActiveTransport.wireName(): String = when (this) {
            ActiveTransport.WIFI -> "wifi"
            ActiveTransport.CELLULAR -> "cellular"
            ActiveTransport.ETHERNET -> "ethernet"
            ActiveTransport.NONE -> "none"
        }
    }
}
