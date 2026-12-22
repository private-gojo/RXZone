package dev.rxzone.one.hotspot

import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.os.Handler
import dev.rxzone.one.R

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
    private var sessionGeneration = 0L
    private var stopping = false
    private var startTimeoutRunnable: Runnable? = null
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

    private fun isCurrentSession(generation: Long): Boolean =
        isWifiDirectSessionCallbackCurrent(generation, sessionGeneration, stopping)

    private fun isCurrentStop(generation: Long): Boolean =
        sessionGeneration == generation && stopping

    override fun start() {
        if (current.state == HotspotProviderState.STARTING ||
            current.state == HotspotProviderState.ACTIVE ||
            current.state == HotspotProviderState.STOPPING
        ) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            publish(HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -1))
            return
        }
        if (!isSupported()) {
            publish(HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -2))
            return
        }

        val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (!wifiManager.isWifiEnabled) {
            publish(HotspotProviderSnapshot(
                HotspotProviderState.FAILED,
                failureReason = FAILURE_WIFI_DISABLED,
                failureMessage = "Turn on Wi-Fi (no need to connect to a network). Mobile data will still be used for internet."
            ))
            return
        }

        val generation = ++sessionGeneration
        stopping = false
        handler.removeCallbacksAndMessages(null)
        addressRetryCount = 0
        createGroupAttempts = 0
        channelRecoveryAttempts = 0
        publish(HotspotProviderSnapshot(HotspotProviderState.STARTING))
        val timeout = Runnable {
            if (isCurrentSession(generation) && current.state == HotspotProviderState.STARTING) {
                publish(HotspotProviderSnapshot(
                    HotspotProviderState.FAILED,
                    failureReason = FAILURE_START_TIMEOUT,
                    failureMessage = appContext.getString(R.string.hotspot_wifi_direct_failure_start_timeout)
                ))
            }
        }
        startTimeoutRunnable = timeout
        handler.postDelayed(timeout, START_TIMEOUT_MS)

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

        initializeChannel(config, recoverGroup = false, generation = generation)
        if (VpnHotspotSharingManager.hasOwnedWifiDirectGroup()) {
            resumeOwnedGroup(config, generation)
        } else {
            createGroup(config, generation)
        }
    }

    private fun initializeChannel(config: WifiP2pConfig, recoverGroup: Boolean, generation: Long) {
        if (!isCurrentSession(generation)) return
        val channelToken = ++channelGeneration
        channel = manager.initialize(appContext, Looper.getMainLooper()) {
            if (!isCurrentSession(generation) || channelToken != channelGeneration) return@initialize
            val disconnectedChannel = channel
            channel = null
            runCatching { disconnectedChannel?.close() }
            if (channelRecoveryAttempts < CHANNEL_RECOVERY_DELAYS_MS.size) {
                val retryDelay = CHANNEL_RECOVERY_DELAYS_MS[channelRecoveryAttempts++]
                publish(HotspotProviderSnapshot(HotspotProviderState.STARTING), allowActiveDowngrade = true)
                handler.postDelayed({
                    if (!isCurrentSession(generation) || channelToken != channelGeneration || channel != null) return@postDelayed
                    initializeChannel(config, recoverGroup = true, generation = generation)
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
            if (ownsGroup || VpnHotspotSharingManager.hasOwnedWifiDirectGroup()) resumeOwnedGroup(config, generation)
            else createGroup(config, generation)
        }
    }

    private fun resumeOwnedGroup(config: WifiP2pConfig, generation: Long) {
        if (!isCurrentSession(generation)) return
        val activeChannel = channel ?: return
        try {
            manager.requestGroupInfo(activeChannel) { group ->
                if (!isCurrentSession(generation) || channel !== activeChannel) return@requestGroupInfo
                if (group != null && group.isGroupOwner &&
                    group.networkName == VpnHotspotSharingManager.wifiDirectSsid()
                ) {
                    ownsGroup = true
                    refreshGroupInfo(generation)
                } else if (group == null) {
                    VpnHotspotSharingManager.markWifiDirectGroupOwned(false)
                    createGroup(config, generation)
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
            if (isCurrentSession(generation)) publish(HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -9, failureMessage = error.message))
        }
    }

    private fun createGroup(config: WifiP2pConfig, generation: Long) {
        if (!isCurrentSession(generation)) return
        val activeChannel = channel ?: return
        createGroupAttempts++
        try {
            manager.createGroup(activeChannel, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (!isCurrentSession(generation) || channel !== activeChannel) {
                        removeStaleCreatedGroup(activeChannel)
                        return
                    }
                    ownsGroup = true
                    VpnHotspotSharingManager.markWifiDirectGroupOwned(true)
                    createGroupAttempts = 0
                    refreshGroupInfo(generation)
                }
                override fun onFailure(reason: Int) {
                    if (!isCurrentSession(generation) || channel !== activeChannel) return
                    if (reason == WifiP2pManager.BUSY && createGroupAttempts < MAX_CREATE_GROUP_ATTEMPTS) {
                        try {
                            manager.requestGroupInfo(activeChannel) { group ->
                                if (!isCurrentSession(generation) || channel !== activeChannel) return@requestGroupInfo
                                if (group != null) {
                                    publish(HotspotProviderSnapshot(
                                        HotspotProviderState.FAILED,
                                        failureReason = WifiP2pManager.BUSY,
                                        failureMessage = "An existing Wi-Fi Direct group is active. RXZone will not adopt it."
                                    ))
                                } else handler.postDelayed({
                                    if (isCurrentSession(generation) && channel === activeChannel) createGroup(config, generation)
                                }, CREATE_GROUP_RETRY_DELAY_MS)
                            }
                        } catch (error: SecurityException) {
                            if (isCurrentSession(generation)) publish(HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -9, failureMessage = error.message))
                        }
                    } else {
                        publish(HotspotProviderSnapshot(
                            HotspotProviderState.FAILED,
                            failureReason = reason,
                            failureMessage = if (reason == WifiP2pManager.BUSY) "Wi-Fi Direct remained busy after bounded startup retries." else null
                        ))
                    }
                }
            })
        } catch (error: SecurityException) {
            if (isCurrentSession(generation)) publish(HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -9, failureMessage = error.message))
        }
    }

    private fun removeStaleCreatedGroup(staleChannel: WifiP2pManager.Channel) {
        runCatching {
            manager.removeGroup(staleChannel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = Unit
                override fun onFailure(reason: Int) = Unit
            })
        }
    }

    fun refreshGroupInfo() = refreshGroupInfo(sessionGeneration)

    private fun refreshGroupInfo(generation: Long) {
        if (!isCurrentSession(generation)) return
        val activeChannel = channel ?: return
        try {
            manager.requestGroupInfo(activeChannel) { group ->
                if (!isCurrentSession(generation) || channel !== activeChannel) return@requestGroupInfo
                if (group == null) {
                    if (addressRetryCount < MAX_ADDRESS_RETRIES) {
                        addressRetryCount++
                        handler.postDelayed({ if (isCurrentSession(generation)) refreshGroupInfo(generation) }, ADDRESS_RETRY_DELAY_MS)
                    } else publish(HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -8))
                } else {
                    val snapshot = snapshotFor(group)
                    publish(snapshot)
                    if (snapshot.ipv4Address == null && addressRetryCount < MAX_ADDRESS_RETRIES) {
                        addressRetryCount++
                        handler.postDelayed({ if (isCurrentSession(generation)) refreshGroupInfo(generation) }, ADDRESS_RETRY_DELAY_MS)
                    } else if (snapshot.ipv4Address != null) {
                        addressRetryCount = 0
                        channelRecoveryAttempts = 0
                    } else publish(snapshot.copy(state = HotspotProviderState.FAILED, failureReason = -8))
                }
            }
        } catch (error: SecurityException) {
            if (isCurrentSession(generation)) publish(HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -9, failureMessage = error.message))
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
        val stopGeneration = ++sessionGeneration
        stopping = true
        handler.removeCallbacksAndMessages(null)
        startTimeoutRunnable = null
        addressRetryCount = 0
        createGroupAttempts = 0
        publish(HotspotProviderSnapshot(HotspotProviderState.STOPPING))
        val activeChannel = channel
        if (activeChannel == null) {
            stopping = false
            publish(HotspotProviderSnapshot(HotspotProviderState.STOPPED))
            return
        }
        if (!ownsGroup) {
            channel = null
            runCatching { activeChannel.close() }
            stopping = false
            publish(HotspotProviderSnapshot(HotspotProviderState.STOPPED))
            return
        }
        try {
            manager.removeGroup(activeChannel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (!isCurrentStop(stopGeneration)) return
                    ownsGroup = false
                    VpnHotspotSharingManager.markWifiDirectGroupOwned(false)
                    channel = null
                    runCatching { activeChannel.close() }
                    stopping = false
                    publish(HotspotProviderSnapshot(HotspotProviderState.STOPPED))
                }
                override fun onFailure(reason: Int) {
                    if (!isCurrentStop(stopGeneration)) return
                    try {
                        manager.requestGroupInfo(activeChannel) { group ->
                            if (!isCurrentStop(stopGeneration)) return@requestGroupInfo
                            if (group == null) {
                                ownsGroup = false
                                VpnHotspotSharingManager.markWifiDirectGroupOwned(false)
                                channel = null
                                runCatching { activeChannel.close() }
                                stopping = false
                                publish(HotspotProviderSnapshot(HotspotProviderState.STOPPED))
                            } else {
                                stopping = false
                                publish(HotspotProviderSnapshot(
                                    HotspotProviderState.FAILED,
                                    failureReason = reason,
                                    failureMessage = "Wi-Fi Direct group removal failed. The owned group is still active."
                                ))
                            }
                        }
                    } catch (error: SecurityException) {
                        if (isCurrentStop(stopGeneration)) {
                            stopping = false
                            publish(HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -9, failureMessage = error.message))
                        }
                    }
                }
            })
        } catch (error: SecurityException) {
            if (isCurrentStop(stopGeneration)) {
                stopping = false
                publish(HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -9, failureMessage = error.message))
            }
        }
    }

    private fun publish(snapshot: HotspotProviderSnapshot, allowActiveDowngrade: Boolean = false) {
        val next = if (allowActiveDowngrade) snapshot else reduceWifiDirectSnapshot(current, snapshot)
        if (next === current && snapshot.state == HotspotProviderState.STARTING) return
        current = next
        if (next.state != HotspotProviderState.STARTING) {
            startTimeoutRunnable?.let(handler::removeCallbacks)
            startTimeoutRunnable = null
        }
        listener.onStateChanged(next)
    }

    private fun isSupported(): Boolean =
        appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)

    companion object {
        private const val FAILURE_WIFI_DISABLED = -10
        private const val FAILURE_START_TIMEOUT = -11
        private const val START_TIMEOUT_MS = 15_000L
        private const val MAX_CREATE_GROUP_ATTEMPTS = 3
        private const val CREATE_GROUP_RETRY_DELAY_MS = 700L
        private const val MAX_ADDRESS_RETRIES = 20
        private const val ADDRESS_RETRY_DELAY_MS = 300L
        private val CHANNEL_RECOVERY_DELAYS_MS = longArrayOf(500L, 1_000L, 2_000L)
        const val DEFAULT_NETWORK_NAME = "DIRECT-RXZone"
    }
}
