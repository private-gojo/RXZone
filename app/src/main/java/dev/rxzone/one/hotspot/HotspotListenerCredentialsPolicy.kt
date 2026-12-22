package dev.rxzone.one.hotspot

internal data class HotspotListenerCredentials(
    val http: HotspotProxyCredentials?,
    val socks: HotspotProxyCredentials?,
)

internal object HotspotListenerCredentialsPolicy {
    fun resolve(
        sessionActive: Boolean,
        sessionCredentials: HotspotProxyCredentials?,
        httpEnabled: Boolean,
        socksEnabled: Boolean,
        httpRequirePassword: Boolean,
        socksRequirePassword: Boolean,
    ): HotspotListenerCredentials {
        require(httpEnabled || socksEnabled) { "Select HTTP or SOCKS5." }
        require(sessionActive) { "Hotspot sharing session is not active. Start sharing again." }

        val httpNeedsCredentials = httpEnabled && httpRequirePassword
        val socksNeedsCredentials = socksEnabled && socksRequirePassword
        val credentials = if (httpNeedsCredentials || socksNeedsCredentials) {
            requireNotNull(sessionCredentials) { "Required hotspot session credentials are unavailable." }
        } else null

        return HotspotListenerCredentials(
            http = credentials.takeIf { httpNeedsCredentials },
            socks = credentials.takeIf { socksNeedsCredentials },
        )
    }
}
