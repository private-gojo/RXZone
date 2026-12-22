package dev.rxzone.one.hotspot

import dev.rxzone.one.AppConfig
import dev.rxzone.one.handler.MmkvManager
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.SecureRandom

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
    private const val PREF_PROVIDER_MODE = "pref_vpn_hotspot_provider_mode"
    private const val PREF_WIFI_DIRECT_SSID = "pref_vpn_hotspot_wifi_direct_ssid"
    private const val PREF_WIFI_DIRECT_PASSPHRASE = "pref_vpn_hotspot_wifi_direct_passphrase"
    private const val PREF_WIFI_DIRECT_BAND = "pref_vpn_hotspot_wifi_direct_band"
    private const val PREF_WIFI_DIRECT_OWNED_GROUP = "pref_vpn_hotspot_wifi_direct_owned_group"
    private const val PREF_HTTP_CREDENTIALS = "pref_vpn_hotspot_http_credentials_v1"
    private const val PREF_SOCKS_CREDENTIALS = "pref_vpn_hotspot_socks_credentials_v1"
    private const val PREF_PROXY_AUTH_ENABLED = "pref_vpn_hotspot_proxy_auth_enabled"
    private const val PREF_HTTP_SELECTED = "pref_vpn_hotspot_http_selected"
    private const val PREF_SOCKS_SELECTED = "pref_vpn_hotspot_socks_selected"
    private const val PREF_SESSION_CREDENTIALS = "pref_vpn_hotspot_session_credentials_v1"
    private const val PREF_SESSION_ACTIVE = "pref_vpn_hotspot_session_active"
    private const val PREF_HTTP_REQUIRE_PASSWORD = "pref_vpn_hotspot_http_require_password"
    private const val PREF_SOCKS_REQUIRE_PASSWORD = "pref_vpn_hotspot_socks_require_password"
    const val MODE_SYSTEM = "system"
    const val MODE_WIFI_DIRECT = "wifi_direct"
    const val WIFI_DIRECT_BAND_24GHZ = "2.4"
    const val WIFI_DIRECT_BAND_5GHZ = "5"
    const val DEFAULT_WIFI_DIRECT_BAND = WIFI_DIRECT_BAND_24GHZ
    const val DEFAULT_WIFI_DIRECT_SSID = "DIRECT-RXZone"

    fun providerMode(): String =
        MmkvManager.decodeSettingsString(PREF_PROVIDER_MODE)?.takeIf {
            it == MODE_WIFI_DIRECT
        } ?: MODE_SYSTEM

    fun saveProviderMode(mode: String) {
        require(mode == MODE_SYSTEM || mode == MODE_WIFI_DIRECT)
        MmkvManager.encodeSettings(PREF_PROVIDER_MODE, mode)
    }

    fun hasOwnedWifiDirectGroup(): Boolean =
        MmkvManager.decodeSettingsBool(PREF_WIFI_DIRECT_OWNED_GROUP, false)

    fun markWifiDirectGroupOwned(owned: Boolean) {
        MmkvManager.encodeSettings(PREF_WIFI_DIRECT_OWNED_GROUP, owned)
    }

    fun wifiDirectBand(): String =
        MmkvManager.decodeSettingsString(PREF_WIFI_DIRECT_BAND)?.takeIf {
            it == WIFI_DIRECT_BAND_24GHZ || it == WIFI_DIRECT_BAND_5GHZ
        } ?: DEFAULT_WIFI_DIRECT_BAND

    fun saveWifiDirectBand(band: String) {
        require(band == WIFI_DIRECT_BAND_24GHZ || band == WIFI_DIRECT_BAND_5GHZ)
        MmkvManager.encodeSettings(PREF_WIFI_DIRECT_BAND, band)
    }

    fun wifiDirectSsid(): String =
        MmkvManager.decodeSettingsString(PREF_WIFI_DIRECT_SSID) ?: DEFAULT_WIFI_DIRECT_SSID

    fun wifiDirectPassphrase(): String {
        val storedSecret = HotspotCredentialStore.loadSecret(PREF_WIFI_DIRECT_PASSPHRASE)
        val legacyValue = MmkvManager.decodeSettingsString(PREF_WIFI_DIRECT_PASSPHRASE)
        return resolveWifiDirectPassphrase(
            storedSecret = storedSecret,
            legacyValue = legacyValue,
            generate = ::generateWifiDirectPassphrase,
            save = { HotspotCredentialStore.saveSecret(PREF_WIFI_DIRECT_PASSPHRASE, it) },
        )
    }

    private fun generateWifiDirectPassphrase(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        val random = SecureRandom()
        return buildString(16) {
            repeat(16) { append(alphabet[random.nextInt(alphabet.length)]) }
        }
    }

    fun saveWifiDirectCredentials(ssid: String, passphrase: String): String? {
        if (!ssid.matches(Regex("DIRECT-[A-Za-z0-9]{2}[A-Za-z0-9_-]{0,23}"))) {
            return "Wi-Fi Direct network name must start with DIRECT-xy."
        }
        if (passphrase.length !in 8..63 || !passphrase.all { it.code in 32..126 }) {
            return "Passphrase must contain 8 to 63 printable ASCII characters."
        }
        MmkvManager.encodeSettings(PREF_WIFI_DIRECT_SSID, ssid)
        HotspotCredentialStore.saveSecret(PREF_WIFI_DIRECT_PASSPHRASE, passphrase)
        return null
    }

    fun proxyAuthenticationEnabled(): Boolean =
        MmkvManager.decodeSettingsBool(
            PREF_PROXY_AUTH_ENABLED,
            runCatching {
                HotspotCredentialStore.loadPair(PREF_HTTP_CREDENTIALS) != null ||
                    HotspotCredentialStore.loadPair(PREF_SOCKS_CREDENTIALS) != null
            }.getOrDefault(false)
        )

    fun storedHttpCredentials(): HotspotProxyCredentials? =
        HotspotCredentialStore.loadPair(PREF_HTTP_CREDENTIALS)

    fun storedSocksCredentials(): HotspotProxyCredentials? =
        HotspotCredentialStore.loadPair(PREF_SOCKS_CREDENTIALS)

    fun isHttpEnabled(): Boolean = MmkvManager.decodeSettingsBool(PREF_HTTP_SELECTED, true)
    fun isSocksEnabled(): Boolean = MmkvManager.decodeSettingsBool(PREF_SOCKS_SELECTED, false)

    fun isHttpRequirePasswordEnabled(): Boolean = MmkvManager.decodeSettingsBool(PREF_HTTP_REQUIRE_PASSWORD, false)

    fun saveHttpRequirePasswordEnabled(enabled: Boolean) {
        MmkvManager.encodeSettings(PREF_HTTP_REQUIRE_PASSWORD, enabled)
    }

    fun isSocksRequirePasswordEnabled(): Boolean = MmkvManager.decodeSettingsBool(PREF_SOCKS_REQUIRE_PASSWORD, false)

    fun saveSocksRequirePasswordEnabled(enabled: Boolean) {
        MmkvManager.encodeSettings(PREF_SOCKS_REQUIRE_PASSWORD, enabled)
    }

    fun isSessionActive(): Boolean = MmkvManager.decodeSettingsBool(PREF_SESSION_ACTIVE, false)

    fun startSession(httpEnabled: Boolean, socksEnabled: Boolean): String? {
        if (!httpEnabled && !socksEnabled) return "Select HTTP or SOCKS5."
        MmkvManager.encodeSettings(PREF_SESSION_ACTIVE, false)
        runCatching { HotspotCredentialStore.clear(PREF_SESSION_CREDENTIALS) }
        val credentialsRequired =
            (httpEnabled && isHttpRequirePasswordEnabled()) ||
                (socksEnabled && isSocksRequirePasswordEnabled())
        val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789"
        val random = SecureRandom()
        fun token(length: Int) = buildString(length) {
            repeat(length) { append(alphabet[random.nextInt(alphabet.length)]) }
        }
        val credentialError = runCatching {
            HotspotCredentialStore.savePair(PREF_SESSION_CREDENTIALS, token(5), token(8))
        }.getOrElse { it.message ?: "Unable to generate proxy credentials." }
        if (credentialsRequired && credentialError != null) return credentialError
        MmkvManager.encodeSettings(PREF_HTTP_SELECTED, httpEnabled)
        MmkvManager.encodeSettings(PREF_SOCKS_SELECTED, socksEnabled)
        MmkvManager.encodeSettings(PREF_SESSION_ACTIVE, true)
        return null
    }

    fun httpCredentials(): HotspotProxyCredentials? =
        if (isHttpEnabled()) HotspotCredentialStore.loadPair(PREF_SESSION_CREDENTIALS) else null

    fun socksCredentials(): HotspotProxyCredentials? =
        if (isSocksEnabled()) HotspotCredentialStore.loadPair(PREF_SESSION_CREDENTIALS) else null

    fun sessionCredentials(): HotspotProxyCredentials? =
        if (isSessionActive()) HotspotCredentialStore.loadPair(PREF_SESSION_CREDENTIALS) else null

    fun saveProxyAuthentication(
        enabled: Boolean,
        httpUsername: String,
        httpPassword: String,
        socksUsername: String,
        socksPassword: String,
    ): String? {
        if (!enabled) {
            MmkvManager.encodeSettings(PREF_PROXY_AUTH_ENABLED, false)
            return null
        }
        if (':' in httpUsername) return "HTTP username can't contain ':'."
        validateProxyCredentialPair("HTTP", httpUsername, httpPassword)?.let { return it }
        validateProxyCredentialPair("SOCKS5", socksUsername, socksPassword)?.let { return it }
        HotspotCredentialStore.savePair(PREF_HTTP_CREDENTIALS, httpUsername, httpPassword)?.let { return it }
        HotspotCredentialStore.savePair(PREF_SOCKS_CREDENTIALS, socksUsername, socksPassword)?.let { return it }
        MmkvManager.encodeSettings(PREF_PROXY_AUTH_ENABLED, true)
        return null
    }

    private fun validateProxyCredentialPair(protocol: String, username: String, password: String): String? {
        if (username.isBlank() && password.isBlank()) return null
        if (username.isBlank() || password.isBlank()) {
            return "$protocol: enter both username and password, or leave both blank."
        }
        if (username.toByteArray(Charsets.UTF_8).size !in 1..255 ||
            password.toByteArray(Charsets.UTF_8).size !in 1..255
        ) {
            return "$protocol: username and password must each be 1 to 255 UTF-8 bytes."
        }
        return null
    }

    fun saveHttpCredentials(username: String, password: String): String? {
        if (':' in username) return "HTTP username can't contain ':'."
        return HotspotCredentialStore.savePair(PREF_HTTP_CREDENTIALS, username, password)
    }

    fun saveSocksCredentials(username: String, password: String): String? =
        HotspotCredentialStore.savePair(PREF_SOCKS_CREDENTIALS, username, password)

    fun clearHttpCredentials() = HotspotCredentialStore.clear(PREF_HTTP_CREDENTIALS)

    fun clearSocksCredentials() = HotspotCredentialStore.clear(PREF_SOCKS_CREDENTIALS)

    fun isEnabled(): Boolean =
        MmkvManager.decodeSettingsBool(PREF_ENABLED, false)

    fun shouldAllowCoreInboundFromLan(): Boolean =
        MmkvManager.decodeSettingsBool(AppConfig.PREF_PROXY_SHARING) == true && !isEnabled()

    fun httpPort(): Int =
        MmkvManager.decodeSettingsInt(PREF_HTTP_PORT, DEFAULT_HTTP_PORT)

    fun socksPort(): Int =
        MmkvManager.decodeSettingsInt(PREF_SOCKS_PORT, DEFAULT_SOCKS_PORT)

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
        httpEnabled: Boolean = isHttpEnabled(),
        socksEnabled: Boolean = isSocksEnabled(),
    ): String? {
        validatePorts(httpPort, socksPort)?.let { return it }
        if (!isIpv4(ip)) return "Hotspot IPv4 address is unavailable."

        buildList {
            if (httpEnabled) add("HTTP" to httpPort)
            if (socksEnabled) add("SOCKS5" to socksPort)
        }.forEach { (name, port) ->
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

    fun enable(
        ip: String,
        httpPort: Int,
        socksPort: Int,
        ignoredPorts: Set<Int> = emptySet(),
    ) {
        require(validateBindings(ip, httpPort, socksPort, ignoredPorts) == null)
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
        MmkvManager.encodeSettings(PREF_SESSION_ACTIVE, false)
        runCatching { HotspotCredentialStore.clear(PREF_SESSION_CREDENTIALS) }
    }

    private fun isIpv4(value: String): Boolean {
        val address = runCatching {
            java.net.InetAddress.getByName(value) as? Inet4Address
        }.getOrNull() ?: return false
        return address.isSiteLocalAddress && !address.isLoopbackAddress &&
            !address.isLinkLocalAddress && !address.isAnyLocalAddress
    }

internal fun resolveWifiDirectPassphrase(
    storedSecret: String?,
    legacyValue: String?,
    generate: () -> String,
    save: (String) -> Unit,
): String {
    if (!storedSecret.isNullOrBlank()) {
        if (!legacyValue.isNullOrBlank() && !legacyValue.startsWith("v1:")) {
            save(storedSecret)
        }
        return storedSecret
    }
    if (!legacyValue.isNullOrBlank()) {
        check(!legacyValue.startsWith("v1:")) {
            "Stored Wi-Fi Direct passphrase is unavailable."
        }
        return legacyValue.also(save)
    }
    return generate().also(save)
}
}
