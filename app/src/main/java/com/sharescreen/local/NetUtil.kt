package com.sharescreen.local

import java.net.Inet4Address
import java.net.NetworkInterface

object NetUtil {
    data class LocalAddress(val label: String, val ip: String, val priority: Int)

    /** Local IPv4 addresses other devices can reach, best first (Wi-Fi, then hotspot, ...). */
    fun localAddresses(): List<LocalAddress> {
        val result = mutableListOf<LocalAddress>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (iface in ifaces.toList()) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                // Mobile data and VPN interfaces are not useful (and would cost data).
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun") ||
                    name.startsWith("dummy") || name.startsWith("ppp") || name.startsWith("v4-") ||
                    name.startsWith("clat") || name.startsWith("ipsec") || name.startsWith("r_rmnet")
                ) continue
                val (label, prio) = when {
                    name == "wlan0" -> "Wi-Fi" to 0
                    name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") ||
                        name.startsWith("wlan") -> "Hotspot" to 1
                    name.startsWith("p2p") -> "Wi-Fi Direct" to 3
                    name.startsWith("rndis") || name.startsWith("usb") || name.startsWith("ncm") -> "USB tethering" to 2
                    name.startsWith("eth") -> "Ethernet" to 2
                    name.startsWith("bt-pan") || name.startsWith("bt") -> "Bluetooth tethering" to 4
                    else -> "Network ($name)" to 5
                }
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        result.add(LocalAddress(label, ip, prio))
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result.sortedBy { it.priority }.distinctBy { it.ip }
    }
}
