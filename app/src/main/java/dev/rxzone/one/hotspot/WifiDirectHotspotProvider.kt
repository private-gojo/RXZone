package dev.rxzone.one.hotspot

import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.os.Handler

/**
 * Creates a Wi-Fi Direct group with this device as Group Owner.
 * The owning Service forwards connection broadcasts to refreshGroupInfo().
 */
class WifiDirectHotspotProvider(
    context: Context,
    private val listener: HotspotProviderListener
) : HotspotProvider {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private var current = HotspotProviderSnapshot(HotspotProviderState.STOPPED)
    private val handler = Handler(Looper.getMainLooper())
    private var addressRetryCount = 0
    private var createGroupAttempts = 0
    private var channelRecoveryAttempts = 0
    private var channelGeneration = 0
    private var ownsGroup = false

    fun currentSnapshot(): HotspotProviderSnapshot = current
    fun hasOwnedGroup(): Boolean = ownsGroup
    fun hasActiveChannel(): Boolean = channel != null

    override val state: HotspotProviderState get() = current.state
    override val ssid: String? get() = current.ssid
    override val passphrase: String? get() = current.passphrase
    override val interfaceName: String? get() = current.interfaceName
    override val clientCount: Int get() = current.clientCount
    override val ipv4Address: String? get() = current.ipv4Address

    fun isSupported(): Boolean =
        appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)

    override fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            publish(HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -1))
            return
        }
        if (!isSupported()) {
            publish(HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -2))
            return
        }
        if (current.state == HotspotProviderState.STARTING || current.state == HotspotProviderState.ACTIVE) return

        val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (!wifiManager.isWifiEnabled) {
            publish(HotspotProviderSnapshot(
                HotspotProviderState.FAILED,
                failureReason = FAILURE_WIFI_DISABLED,
                failureMessage = "Turn on Wi-Fi (no need to connect to a network). Mobile data will still be used for internet."
            ))
            return
        }

        publish(HotspotProviderSnapshot(HotspotProviderState.STARTING))
        createGroupAttempts = 0
        addressRetryCount = 0
        channelRecoveryAttempts = 0
        val config = try {
            WifiP2pConfig.Builder()
                .setNetworkName(VpnHotspotSharingManager.wifiDirectSsid())
                .setPassphrase(VpnHotspotSharingManager.wifiDirectPassphrase())
                .setGroupOperatingBand(
                    if (VpnHotspotSharingManager.wifiDirectBand() == VpnHotspotSharingManager.WIFI_DIRECT_BAND_5GHZ) {
                        WifiP2pConfig.GROUP_OWNER_BAND_5GHZ
                    } else {
                        WifiP2pConfig.GROUP_OWNER_BAND_2GHZ
                    }
                )
                .build()
        } catch (_: IllegalArgumentException) {
            publish(HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -4))
            return
        }

        initializeChannel(config, recoverGroup = false)
        if (VpnHotspotSharingManager.hasOwnedWifiDirectGroup()) {
            resumeOwnedGroup(config)
        } else {
            createGroup(config)
        }
    }

    private fun initializeChannel(config: WifiP2pConfig, recoverGroup: Boolean) {
        val generation = ++channelGeneration
        channel = manager.initialize(appContext, Looper.getMainLooper()) {
            if (generation != channelGeneration) return@initialize
            val disconnectedChannel = channel
            channel = null
            runCatching { disconnectedChannel?.close() }
            if (current.state == HotspotProviderState.STOPPED) return@initialize

            if (channelRecoveryAttempts < CHANNEL_RECOVERY_DELAYS_MS.size) {
                val retryDelay = CHANNEL_RECOVERY_DELAYS_MS[channelRecoveryAttempts++]
                publish(HotspotProviderSnapshot(HotspotProviderState.STARTING))
                handler.postDelayed({
                    if (generation != channelGeneration ||
                        current.state == HotspotProviderState.STOPPED ||
                        channel != null
                    ) return@postDelayed
                    initializeChannel(config, recoverGroup = true)
                }, retryDelay)
            } else {
                publish(HotspotProviderSnapshot(
                    HotspotProviderState.FAILED,
                    failureReason = -3,
                    failureMessage = "Wi-Fi Direct channel disconnected. Automatic recovery failed."
                ))
            }
        }

        if (recoverGroup) {
            if (ownsGroup || VpnHotspotSharingManager.hasOwnedWifiDirectGroup()) {
                resumeOwnedGroup(config)
            } else {
                createGroup(config)
            }
        }
    }

    private fun resumeOwnedGroup(config: WifiP2pConfig) {
        val activeChannel = channel ?: return
        try {
            manager.requestGroupInfo(activeChannel) { group ->
                if (channel !== activeChannel || current.state != HotspotProviderState.STARTING) return@requestGroupInfo
                if (group != null &&
                    group.isGroupOwner &&
                    group.networkName == VpnHotspotSharingManager.wifiDirectSsid()
                ) {
                    ownsGroup = true
                    refreshGroupInfo()
                } else if (group == null) {
                    VpnHotspotSharingManager.markWifiDirectGroupOwned(false)
                    createGroup(config)
                } else {
                    VpnHotspotSharingManager.markWifiDirectGroupOwned(false)
                    publish(HotspotProviderSnapshot(
                        HotspotProviderState.FAILED,
                        failureReason = WifiP2pManager.BUSY,
                        failureMessage = "A different Wi-Fi Direct group is active. RXZone will not adopt it."
                    ))
                }
            }
        } catch (error: SecurityException) {
            publish(HotspotProviderSnapshot(
                HotspotProviderState.FAILED,
                failureReason = -9,
                failureMessage = error.message
            ))
        }
    }

    private fun createGroup(config: WifiP2pConfig) {
        val activeChannel = channel ?: return
        createGroupAttempts++
        try {
            manager.createGroup(activeChannel, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    ownsGroup = true
                    VpnHotspotSharingManager.markWifiDirectGroupOwned(true)
                    createGroupAttempts = 0
                    refreshGroupInfo()
                }

                override fun onFailure(reason: Int) {
                    if (reason == WifiP2pManager.BUSY && createGroupAttempts < MAX_CREATE_GROUP_ATTEMPTS) {
                        try {
                            manager.requestGroupInfo(activeChannel) { group ->
                                if (group != null) {
                                    publish(HotspotProviderSnapshot(
                                        HotspotProviderState.FAILED,
                                        failureReason = WifiP2pManager.BUSY,
                                        failureMessage = "An existing Wi-Fi Direct group is active. RXZone will not adopt it."
                                    ))
                                } else handler.postDelayed({
                                    if (channel === activeChannel &&
                                        current.state == HotspotProviderState.STARTING
                                    ) createGroup(config)
                                }, CREATE_GROUP_RETRY_DELAY_MS)
                            }
                        } catch (error: SecurityException) {
                            publish(HotspotProviderSnapshot(
                                HotspotProviderState.FAILED, failureReason = -9,
                                failureMessage = error.message
                            ))
                        }
                    } else {
                        publish(HotspotProviderSnapshot(
                            HotspotProviderState.FAILED,
                            failureReason = reason,
                            failureMessage = if (reason == WifiP2pManager.BUSY) {
                                "Wi-Fi Direct remained busy after bounded startup retries."
                            } else null
                        ))
                    }
                }
            })
        } catch (error: SecurityException) {
            publish(HotspotProviderSnapshot(
                HotspotProviderState.FAILED,
                failureReason = -9,
                failureMessage = error.message
            ))
        }
    }

    fun refreshGroupInfo() {
        val activeChannel = channel ?: return
        try {
            manager.requestGroupInfo(activeChannel) { group ->
                if (group == null) {
                    if (addressRetryCount < MAX_ADDRESS_RETRIES) {
                        addressRetryCount++
                        handler.postDelayed({ refreshGroupInfo() }, 300L)
                    } else {
                        publish(HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -8))
                    }
                } else {
                    val snapshot = snapshotFor(group)
                    publish(if (snapshot.ipv4Address != null) snapshot
                        else snapshot.copy(state = HotspotProviderState.STARTING))
                    if (snapshot.ipv4Address == null && addressRetryCount < MAX_ADDRESS_RETRIES) {
                        addressRetryCount++
                        handler.postDelayed({ refreshGroupInfo() }, 300L)
                    } else if (snapshot.ipv4Address != null) {
                        addressRetryCount = 0
                        channelRecoveryAttempts = 0
                    } else {
                        publish(snapshot.copy(state = HotspotProviderState.FAILED, failureReason = -8))
                    }
                }
            }
        } catch (error: SecurityException) {
            publish(HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -9, failureMessage = error.message))
        }
    }

    private fun snapshotFor(group: android.net.wifi.p2p.WifiP2pGroup): HotspotProviderSnapshot {
        val iface = group.getInterface()
        val address = iface?.let(HotspotAddressResolver::findIpv4ForInterface)
        return HotspotProviderSnapshot(
            state = if (address != null) HotspotProviderState.ACTIVE else HotspotProviderState.STARTING,
            ssid = group.networkName,
            passphrase = group.passphrase,
            interfaceName = iface,
            ipv4Address = address,
            clientCount = group.clientList?.size ?: 0,
            frequencyMhz = group.frequency.takeIf { it > 0 }
        )
    }

    override fun stop() {
        channelGeneration++
        handler.removeCallbacksAndMessages(null)
        addressRetryCount = 0
        createGroupAttempts = 0
        val activeChannel = channel
        if (activeChannel == null) {
            publish(HotspotProviderSnapshot(HotspotProviderState.STOPPED))
            return
        }
        if (!ownsGroup) {
            channel = null
            runCatching { activeChannel.close() }
            publish(HotspotProviderSnapshot(HotspotProviderState.STOPPED))
            return
        }
        try {
            manager.removeGroup(activeChannel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    ownsGroup = false
                    VpnHotspotSharingManager.markWifiDirectGroupOwned(false)
                    channel = null
                    runCatching { activeChannel.close() }
                    publish(HotspotProviderSnapshot(HotspotProviderState.STOPPED))
                }
                override fun onFailure(reason: Int) {
                    manager.requestGroupInfo(activeChannel) { group ->
                        if (group == null) {
                            ownsGroup = false
                            VpnHotspotSharingManager.markWifiDirectGroupOwned(false)
                            channel = null
                            runCatching { activeChannel.close() }
                            publish(HotspotProviderSnapshot(HotspotProviderState.STOPPED))
                        } else {
                            publish(HotspotProviderSnapshot(
                                HotspotProviderState.FAILED,
                                failureReason = reason,
                                failureMessage = "Wi-Fi Direct group removal failed. The owned group is still active."
                            ))
                        }
                    }
                }
            })
        } catch (error: SecurityException) {
            publish(HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -9, failureMessage = error.message))
        }
    }

    private fun publish(snapshot: HotspotProviderSnapshot) {
        current = snapshot
        listener.onStateChanged(snapshot)
    }

    companion object {
        private const val FAILURE_WIFI_DISABLED = -10
        private const val MAX_CREATE_GROUP_ATTEMPTS = 3
        private const val CREATE_GROUP_RETRY_DELAY_MS = 700L
        private const val MAX_ADDRESS_RETRIES = 20
        private val CHANNEL_RECOVERY_DELAYS_MS = longArrayOf(500L, 1_000L, 2_000L)

        // Wi-Fi Direct requires the DIRECT-xy group-name prefix.
        const val DEFAULT_NETWORK_NAME = "DIRECT-RXZone"
    }
}
