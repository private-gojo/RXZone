package dev.rxzone.one.hotspot

import dev.rxzone.one.core.SshEngine

/** The SSH core's local SOCKS5 listener is the hotspot upstream. */
object SshHotspotBackend : HotspotBackend {
    override fun getUpstream(): HotspotUpstream? = SshEngine.upstream()
}
