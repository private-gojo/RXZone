package com.v2ray.ang.hotspot

import android.util.Log
import com.v2ray.ang.AppConfig
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Best-effort SoftAP IPv4 discovery for Android versions where the public tethering
 * interface callback is unavailable. Never falls back to cellular, VPN, or Wi-Fi client
 * interfaces with an ordinary DHCP client address.
 */
object HotspotAddressResolver {
    private data class Candidate(val address: String, val priority: Int, val interfaceName: String)

    fun findHotspotIpv4(): String? {
        val candidates = mutableListOf<Candidate>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                val name = networkInterface.name.lowercase()
                if (!networkInterface.isUp || networkInterface.isLoopback || networkInterface.isVirtual) continue
                if (name.startsWith("tun") || name.startsWith("rmnet") ||
                    name.startsWith("ccmni") || name.startsWith("dummy") ||
                    name.startsWith("p2p") || name.startsWith("lo")
                ) continue

                val interfacePriority = when {
                    name.startsWith("softap") || name.startsWith("ap") || name.startsWith("swlan") -> 4
                    name.matches(Regex("wlan[1-9][0-9]*")) -> 3
                    name.matches(Regex("wlan[0-9]+")) -> 2
                    else -> 0
                }
                if (interfacePriority == 0) continue

                val addresses = networkInterface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement() as? Inet4Address ?: continue
                    if (address.isAnyLocalAddress || address.isLoopbackAddress ||
                        address.isLinkLocalAddress || !address.isSiteLocalAddress
                    ) continue

                    val host = address.hostAddress ?: continue
                    val gatewayLike = host.substringAfterLast('.').toIntOrNull() == 1
                    val priority = interfacePriority * 10 + if (gatewayLike) 5 else 0
                    // wlan0 is also commonly the Wi-Fi client interface. Accept it only
                    // when it has the usual SoftAP gateway address.
                    if (name == "wlan0" && !gatewayLike) continue
                    candidates += Candidate(host, priority, name)
                }
            }
        } catch (error: Exception) {
            Log.w(AppConfig.TAG, "Hotspot IPv4 discovery failed", error)
            return null
        }

        return candidates.maxByOrNull { it.priority }?.address
    }
}
