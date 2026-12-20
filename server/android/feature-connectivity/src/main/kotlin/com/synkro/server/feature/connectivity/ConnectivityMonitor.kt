package com.synkro.server.feature.connectivity

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo as AndroidWifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.synkro.server.core.server.contract.ActiveTransport
import com.synkro.server.core.server.contract.CellularInfo
import com.synkro.server.core.server.contract.CellularNetworkType
import com.synkro.server.core.server.contract.ConnectivityStatus
import com.synkro.server.core.server.contract.WifiInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.time.Clock
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android [ConnectivityManager.NetworkCallback] monitor tracking Wi-Fi, Cellular, Ethernet,
 * and VPN/Tailscale transports across API 29-35, with debounced snapshot updates so noisy
 * OS callbacks do not flood WebSocket clients (Task S-14).
 */
class ConnectivityMonitor(
    private val context: Context,
    private val clock: Clock = Clock.systemUTC(),
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
) {
    private val registered = AtomicBoolean(false)
    private val trackedCapabilities = ConcurrentHashMap<Network, NetworkCapabilities>()
    private val trackedLinkProps = ConcurrentHashMap<Network, LinkProperties>()

    @Volatile
    private var scope: CoroutineScope? = null

    @Volatile
    private var onSnapshot: (suspend (ConnectivityStatus) -> Unit)? = null

    @Volatile
    private var pendingDebounceJob: Job? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            refreshNetworkEntry(network)
            scheduleDebouncedPublish()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            trackedCapabilities[network] = networkCapabilities
            scheduleDebouncedPublish()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            trackedLinkProps[network] = linkProperties
            scheduleDebouncedPublish()
        }

        override fun onLost(network: Network) {
            trackedCapabilities.remove(network)
            trackedLinkProps.remove(network)
            scheduleDebouncedPublish()
        }
    }

    fun start(
        coroutineScope: CoroutineScope,
        listener: suspend (ConnectivityStatus) -> Unit,
    ) {
        scope = coroutineScope
        onSnapshot = listener
        if (!registered.compareAndSet(false, true)) return

        val cm = context.getSystemService(ConnectivityManager::class.java)
        if (cm == null) {
            registered.set(false)
            return
        }

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        runCatching {
            cm.registerNetworkCallback(request, networkCallback)
        }.onFailure { ex ->
            registered.set(false)
            Log.w(TAG, "Failed to register ConnectivityManager NetworkCallback", ex)
        }

        cm.activeNetwork?.let { refreshNetworkEntry(it) }
        coroutineScope.launch {
            runCatching { listener(probeCurrentStatus()) }
        }
    }

    fun stop() {
        pendingDebounceJob?.cancel()
        pendingDebounceJob = null
        if (registered.compareAndSet(true, false)) {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            runCatching { cm?.unregisterNetworkCallback(networkCallback) }
        }
        trackedCapabilities.clear()
        trackedLinkProps.clear()
        scope = null
        onSnapshot = null
    }

    fun probeCurrentStatus(): ConnectivityStatus {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val activeNetwork = cm?.activeNetwork
        val activeCaps = activeNetwork?.let { cm.getNetworkCapabilities(it) }
        if (activeNetwork != null && activeCaps != null) {
            trackedCapabilities[activeNetwork] = activeCaps
            cm.getLinkProperties(activeNetwork)?.let { trackedLinkProps[activeNetwork] = it }
        }

        val snapshotCaps = trackedCapabilities.entries.toList()
        val wifiEntry = snapshotCaps.firstOrNull { (_, caps) ->
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
        val cellularEntry = snapshotCaps.firstOrNull { (_, caps) ->
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        }
        val ethernetConnected = snapshotCaps.any { (_, caps) ->
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        }
        val vpnActive = snapshotCaps.any { (_, caps) ->
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } || (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)

        val wifiConnected = wifiEntry != null ||
            (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)
        val cellularConnected = cellularEntry != null ||
            (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true)

        val online = activeCaps != null &&
            activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

        val activeTransport = when {
            activeCaps == null -> ActiveTransport.NONE
            activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> ActiveTransport.ETHERNET
            activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> ActiveTransport.WIFI
            activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> ActiveTransport.CELLULAR
            // When VPN is the active network, fall back to the underlying physical transport.
            ethernetConnected -> ActiveTransport.ETHERNET
            wifiConnected -> ActiveTransport.WIFI
            cellularConnected -> ActiveTransport.CELLULAR
            else -> ActiveTransport.NONE
        }

        val wifiInfo = buildWifiInfo(
            connected = wifiConnected,
            caps = wifiEntry?.value ?: activeCaps,
            linkProps = wifiEntry?.key?.let { trackedLinkProps[it] } ?: activeNetwork?.let { trackedLinkProps[it] },
        )
        val cellularInfo = buildCellularInfo(
            connected = cellularConnected,
            caps = cellularEntry?.value ?: activeCaps,
        )
        val tailscaleInfo = TailscaleDetector.detectLive(vpnTransportActive = vpnActive)

        val batteryExempt = runCatching {
            val pm = context.getSystemService(PowerManager::class.java)
            pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        }.getOrDefault(false)

        return ConnectivityStatus(
            online = online,
            activeTransport = activeTransport,
            wifi = wifiInfo,
            cellular = cellularInfo,
            tailscale = tailscaleInfo,
            batteryOptimizationExempt = batteryExempt,
            updatedAt = DateTimeFormatter.ISO_INSTANT.format(clock.instant()),
        )
    }

    private fun buildWifiInfo(
        connected: Boolean,
        caps: NetworkCapabilities?,
        linkProps: LinkProperties?,
    ): WifiInfo {
        if (!connected) {
            return WifiInfo(connected = false)
        }

        val androidWifiInfo: AndroidWifiInfo? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (caps?.transportInfo as? AndroidWifiInfo) ?: readLegacyWifiInfo()
        } else {
            readLegacyWifiInfo()
        }

        val rawSsid = androidWifiInfo?.ssid?.trim()
        val ssid = rawSsid
            ?.removePrefix("\"")
            ?.removeSuffix("\"")
            ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }

        val rssi = androidWifiInfo?.rssi?.takeIf { it > -127 && it < 0 }
        val linkSpeed = androidWifiInfo?.linkSpeed?.takeIf { it > 0 }
        val localIp = linkProps?.linkAddresses
            ?.mapNotNull { it.address as? Inet4Address }
            ?.firstOrNull { !it.isLoopbackAddress }
            ?.hostAddress

        return WifiInfo(
            connected = true,
            ssid = ssid,
            rssiDbm = rssi,
            linkSpeedMbps = linkSpeed,
            localIp = localIp,
        )
    }

    @Suppress("DEPRECATION")
    private fun readLegacyWifiInfo(): AndroidWifiInfo? = runCatching {
        val wm = context.applicationContext.getSystemService(WifiManager::class.java)
        wm?.connectionInfo
    }.getOrNull()

    private fun buildCellularInfo(
        connected: Boolean,
        caps: NetworkCapabilities?,
    ): CellularInfo {
        if (!connected) {
            return CellularInfo(connected = false, networkType = null, carrierName = null, isMetered = true)
        }
        val tm = context.getSystemService(TelephonyManager::class.java)
        val carrier = runCatching {
            tm?.networkOperatorName?.takeIf { it.isNotBlank() }
        }.getOrNull()

        val hasPhoneState = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE,
        ) == PackageManager.PERMISSION_GRANTED

        val networkType = if (hasPhoneState && tm != null) {
            runCatching { mapDataNetworkType(tm.dataNetworkType) }.getOrDefault(CellularNetworkType.UNKNOWN)
        } else {
            CellularNetworkType.UNKNOWN
        }

        val isMetered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true

        return CellularInfo(
            connected = true,
            networkType = networkType,
            carrierName = carrier,
            isMetered = isMetered,
        )
    }

    private fun refreshNetworkEntry(network: Network) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.getNetworkCapabilities(network) }.getOrNull()?.let {
            trackedCapabilities[network] = it
        }
        runCatching { cm.getLinkProperties(network) }.getOrNull()?.let {
            trackedLinkProps[network] = it
        }
    }

    private fun scheduleDebouncedPublish() {
        val activeScope = scope ?: return
        val listener = onSnapshot ?: return
        pendingDebounceJob?.cancel()
        pendingDebounceJob = activeScope.launch {
            delay(debounceMs)
            runCatching { listener(probeCurrentStatus()) }
                .onFailure { ex -> Log.w(TAG, "Failed to publish connectivity status", ex) }
        }
    }

    companion object {
        private const val TAG: String = "SynkroConnectivity"
        const val DEFAULT_DEBOUNCE_MS: Long = 300L

        internal fun mapDataNetworkType(type: Int): CellularNetworkType = when (type) {
            TelephonyManager.NETWORK_TYPE_NR -> CellularNetworkType.FIVE_G
            TelephonyManager.NETWORK_TYPE_LTE -> CellularNetworkType.LTE
            TelephonyManager.NETWORK_TYPE_UMTS,
            TelephonyManager.NETWORK_TYPE_EVDO_0,
            TelephonyManager.NETWORK_TYPE_EVDO_A,
            TelephonyManager.NETWORK_TYPE_HSDPA,
            TelephonyManager.NETWORK_TYPE_HSUPA,
            TelephonyManager.NETWORK_TYPE_HSPA,
            TelephonyManager.NETWORK_TYPE_EVDO_B,
            TelephonyManager.NETWORK_TYPE_EHRPD,
            TelephonyManager.NETWORK_TYPE_HSPAP,
            TelephonyManager.NETWORK_TYPE_TD_SCDMA,
            -> CellularNetworkType.THREE_G
            TelephonyManager.NETWORK_TYPE_GPRS,
            TelephonyManager.NETWORK_TYPE_EDGE,
            TelephonyManager.NETWORK_TYPE_CDMA,
            TelephonyManager.NETWORK_TYPE_1xRTT,
            TelephonyManager.NETWORK_TYPE_IDEN,
            TelephonyManager.NETWORK_TYPE_GSM,
            -> CellularNetworkType.TWO_G
            else -> CellularNetworkType.UNKNOWN
        }
    }
}
