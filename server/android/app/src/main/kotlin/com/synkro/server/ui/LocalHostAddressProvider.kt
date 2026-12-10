package com.synkro.server.ui

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.synkro.server.service.SynkroCoreService
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.Inet4Address
import java.net.NetworkInterface
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Resolves the preferred reachable host address for pairing QR display
 * (preferring Tailscale CGNAT 100.64.0.0/10, then local LAN IPv4).
 */
fun interface HostAddressProvider {
    fun resolvePreferredHost(): String
}

@Singleton
class LocalHostAddressProvider @Inject constructor() : HostAddressProvider {
    override fun resolvePreferredHost(): String = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        var lanCandidate: String? = null

        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            for (addr in iface.inetAddresses.toList()) {
                if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                val bytes = addr.address
                val first = bytes[0].toInt() and 0xFF
                val second = bytes[1].toInt() and 0xFF
                // Tailscale CGNAT range: 100.64.0.0/10 (100.64.0.0 - 100.127.255.255)
                if (first == 100 && second in 64..127) {
                    return@runCatching addr.hostAddress ?: continue
                }
                if (lanCandidate == null && addr.isSiteLocalAddress) {
                    lanCandidate = addr.hostAddress
                }
            }
        }
        lanCandidate ?: FALLBACK_HOST
    }.getOrDefault(FALLBACK_HOST)

    companion object {
        private const val FALLBACK_HOST: String = "127.0.0.1"
    }
}

/**
 * Testable abstraction for starting/stopping SynkroCoreService from CompanionViewModel.
 */
interface ServerControlActions {
    fun startServer()
    fun stopServerKillSwitch()
}

@Singleton
class AndroidServerControlActions @Inject constructor(
    @ApplicationContext private val context: Context,
) : ServerControlActions {
    override fun startServer() {
        val intent = Intent(context, SynkroCoreService::class.java).apply {
            action = SynkroCoreService.ACTION_START_SERVER
        }
        ContextCompat.startForegroundService(context, intent)
    }

    override fun stopServerKillSwitch() {
        val intent = Intent(context, SynkroCoreService::class.java).apply {
            action = SynkroCoreService.ACTION_STOP_SERVER
        }
        context.startService(intent)
    }
}
