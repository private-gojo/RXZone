package dev.rxzone.one.hotspot

import dev.rxzone.one.handler.SettingsManager

/** Xray's local SOCKS inbound is the upstream for non-root hotspot clients. */
object XrayHotspotBackend : HotspotBackend {
    override fun getUpstream(): HotspotUpstream {
        val username = SettingsManager.getSocksUsername()
        val password = SettingsManager.getSocksPassword()
        val hasCredentials = username != null && password != null
        return HotspotUpstream(
            host = "127.0.0.1",
            port = SettingsManager.getSocksPort(),
            username = if (hasCredentials) username else null,
            password = if (hasCredentials) password else null,
        )
    }
}
