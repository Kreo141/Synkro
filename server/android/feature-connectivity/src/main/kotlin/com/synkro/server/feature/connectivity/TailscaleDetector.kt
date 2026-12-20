package com.synkro.server.feature.connectivity

import com.synkro.server.core.server.contract.TailscaleInfo
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Pure-JVM Tailscale CGNAT (`100.64.0.0/10`) and TUN interface (`tailscale0` / `tun*`)
 * detector (Task S-14).
 */
object TailscaleDetector {

    /**
     * Returns true when [ipv4Address] lies inside RFC 6598 CGNAT `100.64.0.0/10`
     * (`100.64.0.0` - `100.127.255.255`), the address range assigned to Tailscale nodes.
     */
    fun isTailscaleCgnatIpv4(ipv4Address: String): Boolean {
        val parts = ipv4Address.trim().split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        return octets[0] == 100 && octets[1] in 64..127
    }

    fun isTailscaleInterfaceName(name: String): Boolean {
        val lower = name.lowercase()
        return lower == "tailscale0" || lower.startsWith("tailscale") || lower.startsWith("tun")
    }

    fun detectFromInterfaces(
        interfaces: List<InterfaceSnapshot>,
        vpnTransportActive: Boolean,
    ): TailscaleInfo {
        // Prefer an interface explicitly named tailscale* or tun* carrying a 100.64.0.0/10 IPv4.
        val exactMatch = interfaces
            .asSequence()
            .filter { it.isUp && isTailscaleInterfaceName(it.name) }
            .mapNotNull { iface ->
                val ip = iface.ipv4Addresses.firstOrNull { isTailscaleCgnatIpv4(it) }
                if (ip != null) iface.name to ip else null
            }
            .firstOrNull()

        if (exactMatch != null) {
            return TailscaleInfo(
                vpnActive = true,
                tailscaleIp = exactMatch.second,
                interfaceName = exactMatch.first,
            )
        }

        // Fallback: any active interface carrying a 100.64.0.0/10 IPv4 address.
        val cgnatMatch = interfaces
            .asSequence()
            .filter { it.isUp }
            .mapNotNull { iface ->
                val ip = iface.ipv4Addresses.firstOrNull { isTailscaleCgnatIpv4(it) }
                if (ip != null) iface.name to ip else null
            }
            .firstOrNull()

        if (cgnatMatch != null) {
            return TailscaleInfo(
                vpnActive = true,
                tailscaleIp = cgnatMatch.second,
                interfaceName = cgnatMatch.first,
            )
        }

        // If a VPN transport is active on a tun interface without a CGNAT IP, report VPN active with null Tailscale IP.
        val tunName = interfaces.firstOrNull { it.isUp && isTailscaleInterfaceName(it.name) }?.name
        return TailscaleInfo(
            vpnActive = vpnTransportActive && tunName != null,
            tailscaleIp = null,
            interfaceName = if (vpnTransportActive) tunName else null,
        )
    }

    fun detectLive(vpnTransportActive: Boolean): TailscaleInfo {
        val snapshots = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().map { iface ->
                val isUp = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
                val ipv4s = runCatching {
                    iface.inetAddresses.toList()
                        .filterIsInstance<Inet4Address>()
                        .mapNotNull { it.hostAddress }
                }.getOrDefault(emptyList())
                InterfaceSnapshot(
                    name = iface.name.orEmpty(),
                    isUp = isUp,
                    ipv4Addresses = ipv4s,
                )
            }
        }.getOrDefault(emptyList())

        return detectFromInterfaces(snapshots, vpnTransportActive)
    }

    data class InterfaceSnapshot(
        val name: String,
        val isUp: Boolean,
        val ipv4Addresses: List<String>,
    )
}
