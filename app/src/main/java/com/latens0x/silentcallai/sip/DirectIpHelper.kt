package com.latens0x.silentcallai.sip

import java.net.Inet4Address
import java.net.NetworkInterface

data class DirectSipEndpoint(
    val interfaceLabel: String,
    val ipv4: String,
    val sipUri: String,
    val priority: Int
)

object DirectIpHelper {

    fun getActiveDirectSipEndpoints(port: Int = 5060): List<DirectSipEndpoint> {
        val results = mutableListOf<DirectSipEndpoint>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue

                val ifaceName = iface.name.orEmpty().lowercase()
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val (label, priority) = classifyInterface(ifaceName, ip)
                        results.add(
                            DirectSipEndpoint(
                                interfaceLabel = label,
                                ipv4 = ip,
                                sipUri = "sip:ai@$ip:$port",
                                priority = priority
                            )
                        )
                    }
                }
            }
        }
        return results.sortedWith(compareBy<DirectSipEndpoint> { it.priority }.thenBy { it.ipv4 })
    }

    private fun classifyInterface(ifaceName: String, ip: String): Pair<String, Int> {
        val octets = ip.split('.').mapNotNull { it.toIntOrNull() }
        val isTailscaleCgnat = octets.size == 4 && octets[0] == 100 && octets[1] in 64..127
        if (isTailscaleCgnat || ifaceName.contains("tailscale")) {
            return "Tailscale" to 0
        }
        if (ifaceName.startsWith("wlan") || ip.startsWith("192.168.") || ip.startsWith("10.")) {
            return "Wi-Fi / LAN" to 1
        }
        if (octets.size == 4 && octets[0] == 172 && octets[1] in 16..31) {
            return "Private LAN" to 2
        }
        if (ifaceName.startsWith("tun") || ifaceName.startsWith("wg")) {
            return "VPN ($ifaceName)" to 3
        }
        return "Network ($ifaceName)" to 4
    }
}
