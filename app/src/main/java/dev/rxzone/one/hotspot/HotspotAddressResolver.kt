package dev.rxzone.one.hotspot

import android.util.Log
import dev.rxzone.one.AppConfig
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Best-effort SoftAP IPv4 discovery for Android versions where the public tethering
 * interface callback is unavailable. It prioritizes AP-named interfaces and common
 * hotspot gateway addresses because OEM interface naming varies.
 */
object HotspotAddressResolver {
    private data class Candidate(val address: String, val priority: Int)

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
                    // Prefer an AP gateway address over an ordinary Wi-Fi client
                    // address when the device uses concurrent Wi-Fi and hotspot interfaces.
                    val priority = when {
                        name.startsWith("softap") || name.startsWith("ap") || name.startsWith("swlan") ->
                            100 + if (gatewayLike) 10 else 0
                        name.matches(Regex("wlan[1-9][0-9]*")) ->
                            if (gatewayLike) 90 else 60
                        name == "wlan0" ->
                            if (gatewayLike) 80 else 0
                        else -> 0
                    }
                    if (priority == 0) continue
                    candidates += Candidate(host, priority)
                }
            }
        } catch (error: Exception) {
            Log.w(AppConfig.TAG, "Hotspot IPv4 discovery failed", error)
            return null
        }

        return candidates.maxByOrNull { it.priority }?.address
    }
    /**
     * Resolve IPv4 only from the explicitly supplied interface.
     * This deliberately does not alter the global System Hotspot P2P exclusion.
     */
    fun findIpv4ForInterface(interfaceName: String): String? {
        if (interfaceName.isBlank()) return null
        return try {
            val networkInterface = NetworkInterface.getByName(interfaceName) ?: return null
            if (!networkInterface.isUp || networkInterface.isLoopback || networkInterface.isVirtual) return null
            val addresses = networkInterface.inetAddresses
            while (addresses.hasMoreElements()) {
                val address = addresses.nextElement() as? Inet4Address ?: continue
                if (address.isAnyLocalAddress || address.isLoopbackAddress ||
                    address.isLinkLocalAddress || !address.isSiteLocalAddress
                ) continue
                return address.hostAddress
            }
            null
        } catch (error: Exception) {
            Log.w(AppConfig.TAG, "Hotspot IPv4 lookup failed for explicit interface", error)
            null
        }
    }

}
