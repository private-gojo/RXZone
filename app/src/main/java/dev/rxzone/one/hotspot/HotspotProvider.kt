package dev.rxzone.one.hotspot

/** Lifecycle-neutral contract for the selected hotspot transport. */
interface HotspotProvider {
    val state: HotspotProviderState
    val ssid: String?
    val passphrase: String?
    val interfaceName: String?
    val clientCount: Int
    val ipv4Address: String?
    fun start()
    fun stop()
}

enum class HotspotProviderState { STOPPED, STARTING, ACTIVE, STOPPING, FAILED }

internal fun reduceWifiDirectSnapshot(
    current: HotspotProviderSnapshot,
    incoming: HotspotProviderSnapshot,
): HotspotProviderSnapshot {
    if (current.state == HotspotProviderState.STOPPING &&
        incoming.state != HotspotProviderState.STOPPING &&
        incoming.state != HotspotProviderState.STOPPED &&
        incoming.state != HotspotProviderState.FAILED
    ) return current
    if (current.state == HotspotProviderState.ACTIVE &&
        incoming.state == HotspotProviderState.STARTING &&
        incoming.ipv4Address == null
    ) return current
    return incoming
}

internal fun isWifiDirectSessionCallbackCurrent(
    callbackGeneration: Long,
    currentGeneration: Long,
    stopping: Boolean,
): Boolean = callbackGeneration == currentGeneration && !stopping


data class HotspotProviderSnapshot(
    val state: HotspotProviderState,
    val ssid: String? = null,
    val passphrase: String? = null,
    val interfaceName: String? = null,
    val ipv4Address: String? = null,
    val clientCount: Int = 0,
    val frequencyMhz: Int? = null,
    val failureReason: Int? = null,
    val failureMessage: String? = null,
    val backendReady: Boolean = true
) : java.io.Serializable

fun interface HotspotProviderListener {
    fun onStateChanged(snapshot: HotspotProviderSnapshot)
}
