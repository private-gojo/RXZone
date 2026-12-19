package dev.rxzone.one.hotspot

/** Adapter for existing System Hotspot discovery; it never controls the SoftAP. */
class SystemHotspotProvider : HotspotProvider {
    override val state: HotspotProviderState
        get() = if (HotspotAddressResolver.findHotspotIpv4() != null) HotspotProviderState.ACTIVE
        else HotspotProviderState.STOPPED
    override val ssid: String? = null
    override val passphrase: String? = null
    override val interfaceName: String? = null
    override val clientCount: Int = 0
    override val ipv4Address: String? get() = HotspotAddressResolver.findHotspotIpv4()
    override fun start() = Unit
    override fun stop() = Unit
}
