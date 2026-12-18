package dev.rxzone.one.hotspot

import dev.rxzone.one.handler.MmkvManager
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * Configuration and lifecycle state for the non-root VPN hotspot proxy listeners.
 *
 * The active flag is runtime state. Port preferences survive app restarts.
 */
object VpnHotspotSharingManager {
    const val DEFAULT_HTTP_PORT = 10822
    const val DEFAULT_SOCKS_PORT = 10833
    const val MIN_PORT = 1024
    const val MAX_PORT = 65535

    const val TAG_HTTP = "vpn-hotspot-http"
    const val TAG_SOCKS = "vpn-hotspot-socks"

    private const val PREF_ENABLED = "pref_vpn_hotspot_sharing_enabled"
    private const val PREF_HTTP_PORT = "pref_vpn_hotspot_http_port"
    private const val PREF_SOCKS_PORT = "pref_vpn_hotspot_socks_port"
    private const val PREF_HOTSPOT_IP = "pref_vpn_hotspot_ip"

    fun isEnabled(): Boolean =
        MmkvManager.decodeSettingsBool(PREF_ENABLED, false)

    fun httpPort(): Int =
        MmkvManager.decodeSettingsInt(PREF_HTTP_PORT, DEFAULT_HTTP_PORT)
            .coerceIn(MIN_PORT, MAX_PORT)

    fun socksPort(): Int =
        MmkvManager.decodeSettingsInt(PREF_SOCKS_PORT, DEFAULT_SOCKS_PORT)
            .coerceIn(MIN_PORT, MAX_PORT)

    fun hotspotIp(): String? =
        MmkvManager.decodeSettingsString(PREF_HOTSPOT_IP)
            ?.takeIf { it.isNotBlank() && isIpv4(it) }

    fun validatePorts(httpPort: Int, socksPort: Int): String? {
        if (httpPort !in MIN_PORT..MAX_PORT) {
            return "HTTP port must be between $MIN_PORT and $MAX_PORT."
        }
        if (socksPort !in MIN_PORT..MAX_PORT) {
            return "SOCKS5 port must be between $MIN_PORT and $MAX_PORT."
        }
        if (httpPort == socksPort) {
            return "HTTP and SOCKS5 ports must be different."
        }
        return null
    }

    /**
     * Verifies that each listener can bind to the selected hotspot address.
     * The actual Xray bind remains authoritative; this catches common collisions early.
     */
    fun validateBindings(
        ip: String,
        httpPort: Int,
        socksPort: Int,
        ignoredPorts: Set<Int> = emptySet(),
    ): String? {
        validatePorts(httpPort, socksPort)?.let { return it }
        if (!isIpv4(ip)) return "Hotspot IPv4 address is unavailable."

        listOf("HTTP" to httpPort, "SOCKS5" to socksPort).forEach { (name, port) ->
            if (port in ignoredPorts) return@forEach
            try {
                ServerSocket().use { socket ->
                    // Match the address-reuse behavior used by Go-based core listeners.
                    socket.reuseAddress = true
                    socket.bind(InetSocketAddress(ip, port))
                }
            } catch (error: Exception) {
                return "$name port $port is unavailable: ${error.message ?: error.javaClass.simpleName}"
            }
        }
        return null
    }

    fun savePorts(httpPort: Int, socksPort: Int) {
        require(validatePorts(httpPort, socksPort) == null)
        MmkvManager.encodeSettings(PREF_HTTP_PORT, httpPort)
        MmkvManager.encodeSettings(PREF_SOCKS_PORT, socksPort)
    }

    fun enable(ip: String, httpPort: Int, socksPort: Int) {
        require(validateBindings(ip, httpPort, socksPort) == null)
        savePorts(httpPort, socksPort)
        MmkvManager.encodeSettings(PREF_HOTSPOT_IP, ip)
        MmkvManager.encodeSettings(PREF_ENABLED, true)
    }

    /** Returns true only when the stored address actually changes. */
    fun updateHotspotIp(ip: String?): Boolean {
        if (!isEnabled()) return false
        val normalized = ip?.takeIf(::isIpv4).orEmpty()
        if (hotspotIp().orEmpty() == normalized) return false
        MmkvManager.encodeSettings(PREF_HOTSPOT_IP, normalized)
        return true
    }

    fun disable() {
        MmkvManager.encodeSettings(PREF_ENABLED, false)
        MmkvManager.encodeSettings(PREF_HOTSPOT_IP, "")
    }

    private fun isIpv4(value: String): Boolean {
        val address = runCatching {
            java.net.InetAddress.getByName(value) as? Inet4Address
        }.getOrNull() ?: return false
        return address.isSiteLocalAddress && !address.isLoopbackAddress &&
            !address.isLinkLocalAddress && !address.isAnyLocalAddress
    }
}
