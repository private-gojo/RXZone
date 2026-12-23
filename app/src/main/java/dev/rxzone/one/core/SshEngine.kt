package dev.rxzone.one.core

import dev.rxzone.one.dto.entities.ProfileItem
import dev.rxzone.one.hotspot.HotspotUpstream
import dev.rxzone.one.service.CoreVpnService

object SshEngine {
    @Volatile
    private var socksPort: Int = 0

    fun start(profile: ProfileItem, service: CoreVpnService): Int {
        val port = SshNativeBridge.start(profile, service)
        check(port in 1..65535) { "SSH core returned an invalid SOCKS5 port: $port" }
        socksPort = port
        return port
    }

    fun stop() {
        SshNativeBridge.stop()
        socksPort = 0
    }

    fun rebind() = SshNativeBridge.rebind()

    fun isRunning(): Boolean = socksPort in 1..65535

    fun upstream(): HotspotUpstream? =
        socksPort.takeIf { it in 1..65535 }?.let {
            HotspotUpstream(host = "127.0.0.1", port = it)
        }

    fun statsSummary(): String = SshNativeBridge.statsSummary()
}
