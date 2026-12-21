package dev.rxzone.one.hotspot

internal data class HotspotListenerCredentials(
    val http: HotspotProxyCredentials?,
    val socks: HotspotProxyCredentials?,
)

internal object HotspotListenerCredentialsPolicy {
    fun resolve(
        sessionCredentials: HotspotProxyCredentials?,
        httpEnabled: Boolean,
        socksEnabled: Boolean,
        httpNoPassword: Boolean,
    ): HotspotListenerCredentials {
        require(httpEnabled || socksEnabled) { "Select HTTP or SOCKS5." }
        val credentials = requireNotNull(sessionCredentials) {
            "Hotspot sharing session credentials are unavailable."
        }
        return HotspotListenerCredentials(
            http = credentials.takeIf { httpEnabled && !httpNoPassword },
            socks = credentials.takeIf { socksEnabled },
        )
    }
}
