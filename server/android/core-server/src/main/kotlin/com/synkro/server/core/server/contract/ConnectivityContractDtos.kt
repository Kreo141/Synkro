package com.synkro.server.core.server.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Device connectivity contract DTOs matching
 * shared/schemas/connectivity.schema.json (contracts-v1.0.0).
 */
@Serializable
data class WifiInfo(
    val connected: Boolean,
    val ssid: String? = null,
    @SerialName("rssi_dbm") val rssiDbm: Int? = null,
    @SerialName("link_speed_mbps") val linkSpeedMbps: Int? = null,
    @SerialName("local_ip") val localIp: String? = null,
)

@Serializable
enum class CellularNetworkType {
    @SerialName("5g")
    FIVE_G,

    @SerialName("lte")
    LTE,

    @SerialName("3g")
    THREE_G,

    @SerialName("2g")
    TWO_G,

    @SerialName("unknown")
    UNKNOWN,
}

@Serializable
data class CellularInfo(
    val connected: Boolean,
    @SerialName("network_type") val networkType: CellularNetworkType? = null,
    @SerialName("carrier_name") val carrierName: String? = null,
    @SerialName("is_metered") val isMetered: Boolean = true,
)

@Serializable
data class TailscaleInfo(
    @SerialName("vpn_active") val vpnActive: Boolean,
    @SerialName("tailscale_ip") val tailscaleIp: String? = null,
    @SerialName("interface_name") val interfaceName: String? = null,
)

@Serializable
enum class ActiveTransport {
    @SerialName("wifi")
    WIFI,

    @SerialName("cellular")
    CELLULAR,

    @SerialName("ethernet")
    ETHERNET,

    @SerialName("none")
    NONE,
}

@Serializable
data class ConnectivityStatus(
    val online: Boolean,
    @SerialName("active_transport") val activeTransport: ActiveTransport,
    val wifi: WifiInfo,
    val cellular: CellularInfo,
    val tailscale: TailscaleInfo,
    @SerialName("battery_optimization_exempt") val batteryOptimizationExempt: Boolean,
    @SerialName("updated_at") val updatedAt: String,
)

@Serializable
enum class RadioType {
    @SerialName("wifi")
    WIFI,

    @SerialName("mobile_data")
    MOBILE_DATA,
}

@Serializable
data class RadioToggleRequest(
    val radio: RadioType,
    val enabled: Boolean,
    val force: Boolean = false,
)
