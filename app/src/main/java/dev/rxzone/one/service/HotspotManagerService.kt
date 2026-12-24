package dev.rxzone.one.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import dev.rxzone.one.AppConfig
import dev.rxzone.one.core.CoreServiceManager
import dev.rxzone.one.handler.MmkvManager
import dev.rxzone.one.enums.NotificationChannelType
import dev.rxzone.one.helper.MessageHelper
import dev.rxzone.one.helper.NotificationHelper
import dev.rxzone.one.hotspot.HotspotAddressResolver
import dev.rxzone.one.hotspot.HotspotHttpProxyServer
import dev.rxzone.one.hotspot.HotspotListenerCredentialsPolicy
import dev.rxzone.one.hotspot.HotspotProviderSnapshot
import dev.rxzone.one.hotspot.HotspotBackendRegistry
import dev.rxzone.one.hotspot.HotspotProviderState
import dev.rxzone.one.hotspot.HotspotSocks5ProxyServer
import dev.rxzone.one.hotspot.SystemHotspotProvider
import dev.rxzone.one.hotspot.VpnHotspotSharingManager
import dev.rxzone.one.hotspot.WifiDirectHotspotProvider
import dev.rxzone.one.util.LogUtil
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns hotspot transports and client-facing proxy listeners independently of tunnel services.
 * Runs in :daemon so the in-process HotspotBackendRegistry remains visible while cores start/stop.
 */
class HotspotManagerService : android.app.Service() {
    companion object {
        const val ACTION_RECONFIGURE = "dev.rxzone.one.hotspot.RECONFIGURE"
        const val ACTION_START_WIFI_DIRECT = "dev.rxzone.one.hotspot.START_WIFI_DIRECT"
        const val ACTION_STOP_WIFI_DIRECT = "dev.rxzone.one.hotspot.STOP_WIFI_DIRECT"
        const val ACTION_PUBLISH_WIFI_DIRECT_STATUS = "dev.rxzone.one.hotspot.PUBLISH_WIFI_DIRECT_STATUS"

        fun command(context: Context, action: String) {
            val intent = Intent(context, HotspotManagerService::class.java).setAction(action)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Unable to start Hotspot Manager", error)
            }
        }

        fun reconfigure(context: Context) = command(context, ACTION_RECONFIGURE)
        fun startWifiDirect(context: Context) = command(context, ACTION_START_WIFI_DIRECT)
        fun stopWifiDirect(context: Context) = command(context, ACTION_STOP_WIFI_DIRECT)
        fun publishWifiDirectStatus(context: Context) {
            if (!VpnHotspotSharingManager.isEnabled() ||
                VpnHotspotSharingManager.providerMode() != VpnHotspotSharingManager.MODE_WIFI_DIRECT
            ) return
            command(context, ACTION_PUBLISH_WIFI_DIRECT_STATUS)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var httpServer: HotspotHttpProxyServer? = null
    private var socksServer: HotspotSocks5ProxyServer? = null
    private var boundIp: String? = null
    private var boundHttpPort: Int? = null
    private var boundSocksPort: Int? = null
    private var boundHttpCredentials: dev.rxzone.one.hotspot.HotspotProxyCredentials? = null
    private var boundSocksCredentials: dev.rxzone.one.hotspot.HotspotProxyCredentials? = null
    private var wifiDirectProvider: WifiDirectHotspotProvider? = null
    private var lastBindError: String? = null
    private var systemHotspotRetryCount = 0
    private val destroyed = AtomicBoolean(false)
    private val systemHotspotRetry = Runnable { refreshSystemHotspotAddress() }
    private val systemHotspotWatchdog = Runnable { checkSystemHotspotWatchdog() }
    private var systemHotspotNullChecks = 0
    private val maxSystemHotspotRetries = 20
    private val systemHotspotRetryDelayMs = 500L
    private val listenerRecoveryDelaysMs = longArrayOf(1_000L, 2_000L, 4_000L)
    private var listenerRecoveryAttempts = 0
    private var listenerRecoveryPending = false
    private val listenerRecoveryRunnable = Runnable { attemptListenerRecovery() }

    private val hotspotReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val apDisabled = intent?.action == "android.net.wifi.WIFI_AP_STATE_CHANGED" &&
                intent.getIntExtra("wifi_state", -1) == 11
            if (VpnHotspotSharingManager.providerMode() != VpnHotspotSharingManager.MODE_SYSTEM) return
            if (apDisabled) {
                cancelSystemHotspotRetry()
                VpnHotspotSharingManager.disable()
                closeListeners()
                MessageHelper.sendMsg2UI(this@HotspotManagerService, AppConfig.MSG_STATE_HOTSPOT_IP_CHANGED, "")
                stopSelf()
                return
            }
            scheduleSystemHotspotRefresh(resetRetries = true)
        }
    }

    private val wifiDirectReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            wifiDirectProvider?.refreshGroupInfo()
        }
    }

    private fun scheduleSystemHotspotRefresh(resetRetries: Boolean = false) {
        if (resetRetries) systemHotspotRetryCount = 0
        handler.removeCallbacks(systemHotspotRetry)
        if (!destroyed.get() && VpnHotspotSharingManager.isEnabled() &&
            VpnHotspotSharingManager.providerMode() == VpnHotspotSharingManager.MODE_SYSTEM
        ) handler.postDelayed(systemHotspotRetry, 500L)
    }

    private fun refreshSystemHotspotAddress() {
        if (destroyed.get() || !VpnHotspotSharingManager.isEnabled() ||
            VpnHotspotSharingManager.providerMode() != VpnHotspotSharingManager.MODE_SYSTEM
        ) {
            cancelSystemHotspotRetry()
            return
        }
        val ip = SystemHotspotProvider().ipv4Address
        if (!ip.isNullOrBlank()) {
            systemHotspotRetryCount = 0
            applyHotspotAddress(ip)
        } else if (systemHotspotRetryCount++ < maxSystemHotspotRetries) {
            handler.postDelayed(systemHotspotRetry, systemHotspotRetryDelayMs)
        } else {
            LogUtil.w(AppConfig.TAG, "System Hotspot IPv4 address is still unavailable after bounded retries")
            closeListeners()
            VpnHotspotSharingManager.updateHotspotIp(null)
            MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_HOTSPOT_IP_CHANGED, "")
        }
    }

    private fun cancelSystemHotspotRetry() {
        handler.removeCallbacks(systemHotspotRetry)
        systemHotspotRetryCount = 0
    }

    private fun scheduleSystemHotspotWatchdog() {
        handler.removeCallbacks(systemHotspotWatchdog)
        if (
            !destroyed.get() &&
            VpnHotspotSharingManager.isEnabled() &&
            VpnHotspotSharingManager.providerMode() == VpnHotspotSharingManager.MODE_SYSTEM &&
            boundIp != null
        ) {
            handler.postDelayed(systemHotspotWatchdog, 5_000L)
        }
    }

    private fun cancelSystemHotspotWatchdog() {
        handler.removeCallbacks(systemHotspotWatchdog)
        systemHotspotNullChecks = 0
    }

    private fun checkSystemHotspotWatchdog() {
        if (
            destroyed.get() ||
            !VpnHotspotSharingManager.isEnabled() ||
            VpnHotspotSharingManager.providerMode() != VpnHotspotSharingManager.MODE_SYSTEM ||
            boundIp == null
        ) {
            cancelSystemHotspotWatchdog()
            return
        }

        val currentIp = SystemHotspotProvider().ipv4Address
        if (currentIp.isNullOrBlank()) {
            systemHotspotNullChecks++
            if (systemHotspotNullChecks >= 2) {
                cancelSystemHotspotWatchdog()
                cancelSystemHotspotRetry()
                VpnHotspotSharingManager.disable()
                closeListeners()
                VpnHotspotSharingManager.updateHotspotIp(null)
                MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_HOTSPOT_IP_CHANGED, "")
                stopSelf()
                return
            }
        } else {
            systemHotspotNullChecks = 0
            if (currentIp != boundIp) applyHotspotAddress(currentIp)
        }
        scheduleSystemHotspotWatchdog()
    }

    override fun onCreate() {
        super.onCreate()
        updateHotspotNotification(active = false)
        val hotspotFilter = IntentFilter().apply {
            addAction("android.net.conn.TETHER_STATE_CHANGED")
            addAction("android.net.wifi.WIFI_AP_STATE_CHANGED")
        }
        ContextCompat.registerReceiver(this, hotspotReceiver, hotspotFilter, receiverFlags())
        ContextCompat.registerReceiver(
            this, wifiDirectReceiver,
            IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION), receiverFlags()
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_WIFI_DIRECT -> startWifiDirect()
            ACTION_STOP_WIFI_DIRECT -> stopWifiDirect()
            ACTION_PUBLISH_WIFI_DIRECT_STATUS -> {
                publishWifiDirectStatus()
                if (!VpnHotspotSharingManager.isEnabled()) stopSelf()
            }
            else -> reconfigure()
        }
        return START_STICKY
    }

    private fun publishWifiDirectStatus() {
        val snapshot = wifiDirectProvider?.currentSnapshot()
            ?: HotspotProviderSnapshot(HotspotProviderState.STOPPED)
        val listenersBound = snapshot.state == HotspotProviderState.ACTIVE &&
            snapshot.ipv4Address != null &&
            boundIp == snapshot.ipv4Address &&
            (!VpnHotspotSharingManager.isHttpEnabled() || httpServer != null) &&
            (!VpnHotspotSharingManager.isSocksEnabled() || socksServer != null)
        val backendReady = listenersBound && HotspotBackendRegistry.getUpstream() != null
        val published = if (snapshot.state == HotspotProviderState.ACTIVE) {
            snapshot.copy(
                state = if (listenersBound) HotspotProviderState.ACTIVE else HotspotProviderState.STARTING,
                backendReady = backendReady
            )
        } else snapshot
        MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS, published)
    }

    private fun reconfigure() {
        CoreServiceManager.requestReloadIfInboundPolicyChanged()
        if (!VpnHotspotSharingManager.isEnabled()) {
            cancelSystemHotspotRetry()
            closeListeners()
            if (wifiDirectProvider?.state == HotspotProviderState.ACTIVE) return
            MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_HOTSPOT_IP_CHANGED, "")
            stopSelf()
            return
        }
        when (VpnHotspotSharingManager.providerMode()) {
            VpnHotspotSharingManager.MODE_SYSTEM -> {
                scheduleSystemHotspotRefresh(resetRetries = true)
                scheduleSystemHotspotWatchdog()
            }
            VpnHotspotSharingManager.MODE_WIFI_DIRECT -> {
                cancelSystemHotspotRetry()
                cancelSystemHotspotWatchdog()
                val provider = wifiDirectProvider
                if (provider == null || provider.state == HotspotProviderState.STOPPED ||
                    provider.state == HotspotProviderState.FAILED
                ) {
                    startWifiDirect()
                } else {
                    provider.refreshGroupInfo()
                }
            }
        }
    }

    private fun startWifiDirect() {
        val current = wifiDirectProvider
        if (current != null && current.state != HotspotProviderState.STOPPED) {
            if (current.state == HotspotProviderState.FAILED && !current.hasActiveChannel()) {
                // The channel was lost; a new provider can safely resume the persisted owned group.
                wifiDirectProvider = null
            } else if (current.state == HotspotProviderState.FAILED) {
                current.stop()
                return
            } else {
                return
            }
        }
        val provider = WifiDirectHotspotProvider(this) { snapshot ->
            if (snapshot.state != HotspotProviderState.ACTIVE) {
                MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS, snapshot)
            }
            when {
                snapshot.state == HotspotProviderState.ACTIVE && snapshot.ipv4Address != null -> {
                    val httpPort = VpnHotspotSharingManager.httpPort()
                    val socksPort = VpnHotspotSharingManager.socksPort()
                    val alreadyBoundPorts = buildSet {
                        if (boundIp == snapshot.ipv4Address && httpServer != null && boundHttpPort == httpPort) {
                            add(httpPort)
                        }
                        if (boundIp == snapshot.ipv4Address && socksServer != null && boundSocksPort == socksPort) {
                            add(socksPort)
                        }
                    }
                    val error = VpnHotspotSharingManager.validateBindings(
                        snapshot.ipv4Address,
                        httpPort,
                        socksPort,
                        alreadyBoundPorts
                    )
                    if (error != null) {
                        failWifiDirect(snapshot, error)
                    } else {
                        runCatching {
                            VpnHotspotSharingManager.enable(
                                snapshot.ipv4Address,
                                httpPort,
                                socksPort,
                                alreadyBoundPorts
                            )
                            CoreServiceManager.requestReloadIfInboundPolicyChanged()
                            lastBindError = null
                            val listenersApplied = applyHotspotAddress(snapshot.ipv4Address)
                            if (listenersApplied && boundIp == snapshot.ipv4Address &&
                                (!VpnHotspotSharingManager.isHttpEnabled() || httpServer != null) &&
                                (!VpnHotspotSharingManager.isSocksEnabled() || socksServer != null)) {
                                val backendReady = HotspotBackendRegistry.getUpstream() != null
                                updateHotspotNotification(active = backendReady)
                                MessageHelper.sendMsg2UI(
                                    this,
                                    AppConfig.MSG_STATE_WIFI_DIRECT_STATUS,
                                    snapshot.copy(state = HotspotProviderState.ACTIVE, backendReady = backendReady)
                                )
                            } else {
                                val bindError = lastBindError ?: "Could not open the hotspot proxy ports."
                                lastBindError = null
                                failWifiDirect(snapshot, bindError)
                            }
                        }.onFailure { failWifiDirect(snapshot, it.message ?: "Could not bind hotspot proxy ports.") }
                    }
                }
                snapshot.state == HotspotProviderState.FAILED -> {
                    closeListeners()
                    VpnHotspotSharingManager.disable()
                    val failedProvider = wifiDirectProvider
                    if (failedProvider != null && !failedProvider.hasOwnedGroup()) {
                        failedProvider.stop()
                        wifiDirectProvider = null
                    }
                }
                snapshot.state == HotspotProviderState.STOPPED -> {
                    closeListeners()
                    VpnHotspotSharingManager.disable()
                    wifiDirectProvider = null
                    MessageHelper.sendMsg2UI(
                        this, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS,
                        HotspotProviderSnapshot(HotspotProviderState.STOPPED)
                    )
                    if (!destroyed.get()) stopSelf()
                }
            }
        }
        wifiDirectProvider = provider
        provider.start()
    }

    private fun stopWifiDirect() {
        closeListeners()
        VpnHotspotSharingManager.disable()
        val provider = wifiDirectProvider
        if (provider == null) {
            MessageHelper.sendMsg2UI(
                this, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS,
                HotspotProviderSnapshot(HotspotProviderState.STOPPED)
            )
            stopSelf()
        } else {
            // Keep the provider reference until removeGroup confirms success or absence.
            provider.stop()
        }
    }

    private fun failWifiDirect(snapshot: HotspotProviderSnapshot, message: String) {
        closeListeners()
        VpnHotspotSharingManager.disable()
        MessageHelper.sendMsg2UI(
            this, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS,
            snapshot.copy(state = HotspotProviderState.FAILED, failureReason = -6, failureMessage = message)
        )
        // Keep the provider until group removal is confirmed; FAILED callbacks retain
        // ownership state so a later stop/restart can recover safely.
        wifiDirectProvider?.stop()
    }

    private fun applyHotspotAddress(ip: String?): Boolean {
        if (ip.isNullOrBlank()) {
            if (VpnHotspotSharingManager.providerMode() == VpnHotspotSharingManager.MODE_SYSTEM &&
                VpnHotspotSharingManager.isEnabled()
            ) scheduleSystemHotspotRefresh()
            return false
        }
        cancelSystemHotspotRetry()
        val httpPort = VpnHotspotSharingManager.httpPort()
        val socksPort = VpnHotspotSharingManager.socksPort()
        VpnHotspotSharingManager.validatePorts(httpPort, socksPort)?.let {
            LogUtil.e(AppConfig.TAG, "Hotspot proxy configuration rejected: $it")
            return false
        }

        val previousHttpPort = boundHttpPort
        val previousSocksPort = boundSocksPort
        val previousIp = boundIp
        try {
            val listenerCredentials = HotspotListenerCredentialsPolicy.resolve(
                        sessionActive = VpnHotspotSharingManager.isSessionActive(),
                        sessionCredentials = VpnHotspotSharingManager.sessionCredentials(),
                        httpEnabled = VpnHotspotSharingManager.isHttpEnabled(),
                        socksEnabled = VpnHotspotSharingManager.isSocksEnabled(),
                        httpRequirePassword = VpnHotspotSharingManager.isHttpRequirePasswordEnabled(),
                        socksRequirePassword = VpnHotspotSharingManager.isSocksRequirePasswordEnabled(),
                    )
            val httpCredentials = listenerCredentials.http
            val socksCredentials = listenerCredentials.socks
            val address = InetAddress.getByName(ip)
            if (boundIp != ip) {
                closeListeners()
                boundIp = ip
            }
            if (VpnHotspotSharingManager.isHttpEnabled()) {
                if (httpServer == null || boundHttpPort != httpPort || boundHttpCredentials != httpCredentials) {
                    httpServer?.close()
                    httpServer = null
                    val server = HotspotHttpProxyServer(
                        onError = { error -> LogUtil.e(AppConfig.TAG, "Hotspot HTTP proxy error", error) },
                        onFatal = { handler.post { handleListenerFatal() } },
                        clientCredentials = httpCredentials
                    )
                    server.start(address, httpPort)
                    httpServer = server
                    boundHttpPort = httpPort
                    boundHttpCredentials = httpCredentials
                }
            } else {
                httpServer?.close()
                httpServer = null
                boundHttpPort = null
                boundHttpCredentials = null
            }
            if (VpnHotspotSharingManager.isSocksEnabled()) {
                if (socksServer == null || boundSocksPort != socksPort || boundSocksCredentials != socksCredentials) {
                    socksServer?.close()
                    socksServer = null
                    val server = HotspotSocks5ProxyServer(
                        onError = { error -> LogUtil.e(AppConfig.TAG, "Hotspot SOCKS5 proxy error", error) },
                        onFatal = { handler.post { handleListenerFatal() } },
                        clientCredentials = socksCredentials
                    )
                    server.start(address, socksPort)
                    socksServer = server
                    boundSocksPort = socksPort
                    boundSocksCredentials = socksCredentials
                }
            } else {
                socksServer?.close()
                socksServer = null
                boundSocksPort = null
                boundSocksCredentials = null
            }
            VpnHotspotSharingManager.updateHotspotIp(ip)
            val backendReady = HotspotBackendRegistry.getUpstream() != null
            MessageHelper.sendMsg2UI(
                this,
                AppConfig.MSG_STATE_HOTSPOT_IP_CHANGED,
                ip,
                backendReady = backendReady
            )
            updateHotspotNotification(active = backendReady)
            scheduleSystemHotspotWatchdog()
            return true
        } catch (error: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to bind hotspot proxy listener", error)
            lastBindError = error.message ?: error.javaClass.simpleName
            closeListeners()
            val canRollback = previousIp != null && (previousHttpPort != null || previousSocksPort != null)
            if (canRollback) {
                runCatching {
                    VpnHotspotSharingManager.savePorts(
                        previousHttpPort ?: VpnHotspotSharingManager.httpPort(),
                        previousSocksPort ?: VpnHotspotSharingManager.socksPort()
                    )
                    if (previousIp != ip) return@runCatching
                    val address = InetAddress.getByName(previousIp!!)
                    val rollbackHttpPort = previousHttpPort ?: VpnHotspotSharingManager.httpPort()
                    val rollbackSocksPort = previousSocksPort ?: VpnHotspotSharingManager.socksPort()
                    val rollbackCredentials = HotspotListenerCredentialsPolicy.resolve(
                        sessionActive = VpnHotspotSharingManager.isSessionActive(),
                        sessionCredentials = VpnHotspotSharingManager.sessionCredentials(),
                        httpEnabled = VpnHotspotSharingManager.isHttpEnabled(),
                        socksEnabled = VpnHotspotSharingManager.isSocksEnabled(),
                        httpRequirePassword = VpnHotspotSharingManager.isHttpRequirePasswordEnabled(),
                        socksRequirePassword = VpnHotspotSharingManager.isSocksRequirePasswordEnabled(),
                    )
                    val rollbackHttpServer = if (VpnHotspotSharingManager.isHttpEnabled()) {
                        HotspotHttpProxyServer(
                            onError = { failure -> LogUtil.e(AppConfig.TAG, "Hotspot HTTP rollback failed", failure) },
                            clientCredentials = rollbackCredentials.http
                        ).also { it.start(address, rollbackHttpPort) }
                    } else null
                    val rollbackSocksServer = try {
                        if (VpnHotspotSharingManager.isSocksEnabled()) {
                            HotspotSocks5ProxyServer(
                                onError = { failure -> LogUtil.e(AppConfig.TAG, "Hotspot SOCKS5 rollback failed", failure) },
                                clientCredentials = rollbackCredentials.socks
                            ).also { it.start(address, rollbackSocksPort) }
                        } else null
                    } catch (rollbackError: Exception) {
                        rollbackHttpServer?.close()
                        throw rollbackError
                    }
                    this.httpServer = rollbackHttpServer
                    this.socksServer = rollbackSocksServer
                    boundIp = previousIp
                    boundHttpPort = previousHttpPort.takeIf { rollbackHttpServer != null }
                    boundSocksPort = previousSocksPort.takeIf { rollbackSocksServer != null }
                    boundHttpCredentials = rollbackCredentials.http.takeIf { rollbackHttpServer != null }
                    boundSocksCredentials = rollbackCredentials.socks.takeIf { rollbackSocksServer != null }
                    VpnHotspotSharingManager.updateHotspotIp(previousIp)
                    MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_HOTSPOT_IP_CHANGED, previousIp)
                    updateHotspotNotification(active = true)
                }.onFailure { rollbackError ->
                    LogUtil.e(AppConfig.TAG, "Hotspot listener rollback failed", rollbackError)
                }
            }
            val rollbackSucceeded = previousIp == ip &&
                (!VpnHotspotSharingManager.isHttpEnabled() || httpServer != null) &&
                (!VpnHotspotSharingManager.isSocksEnabled() || socksServer != null) &&
                boundIp == previousIp &&
                boundHttpPort == previousHttpPort &&
                boundSocksPort == previousSocksPort
            if (!rollbackSucceeded) {
                VpnHotspotSharingManager.updateHotspotIp(null)
                MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_HOTSPOT_IP_CHANGED, "")

            }
            return rollbackSucceeded
        }
    }

    private fun handleListenerFatal() {
        if (
            destroyed.get() || !VpnHotspotSharingManager.isEnabled() ||
            listenerRecoveryPending
        ) return

        listenerRecoveryPending = true
        listenerRecoveryAttempts = 0
        closeListeners()
        when (VpnHotspotSharingManager.providerMode()) {
            VpnHotspotSharingManager.MODE_SYSTEM -> scheduleSystemHotspotRefresh(resetRetries = true)
            VpnHotspotSharingManager.MODE_WIFI_DIRECT -> wifiDirectProvider?.refreshGroupInfo()
        }
        scheduleListenerRecoveryAttempt()
    }

    private fun scheduleListenerRecoveryAttempt() {
        if (listenerRecoveryAttempts >= listenerRecoveryDelaysMs.size) {
            finishListenerRecoveryFailure()
            return
        }
        val delay = listenerRecoveryDelaysMs[listenerRecoveryAttempts++]
        handler.removeCallbacks(listenerRecoveryRunnable)
        handler.postDelayed(listenerRecoveryRunnable, delay)
    }

    private fun attemptListenerRecovery() {
        if (destroyed.get() || !VpnHotspotSharingManager.isEnabled()) {
            listenerRecoveryPending = false
            listenerRecoveryAttempts = 0
            return
        }

        val ip = when (VpnHotspotSharingManager.providerMode()) {
            VpnHotspotSharingManager.MODE_SYSTEM -> SystemHotspotProvider().ipv4Address
            VpnHotspotSharingManager.MODE_WIFI_DIRECT -> wifiDirectProvider?.currentSnapshot()?.ipv4Address
            else -> null
        }
        val rebound = !ip.isNullOrBlank() &&
            applyHotspotAddress(ip) &&
            boundIp == ip &&
            (!VpnHotspotSharingManager.isHttpEnabled() || httpServer != null) &&
            (!VpnHotspotSharingManager.isSocksEnabled() || socksServer != null)
        lastBindError = null
        if (rebound) {
            listenerRecoveryPending = false
            listenerRecoveryAttempts = 0
            if (VpnHotspotSharingManager.providerMode() == VpnHotspotSharingManager.MODE_WIFI_DIRECT) {
                wifiDirectProvider?.currentSnapshot()?.let { snapshot ->
                    MessageHelper.sendMsg2UI(
                        this, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS,
                        snapshot.copy(
                            state = HotspotProviderState.ACTIVE,
                            backendReady = HotspotBackendRegistry.getUpstream() != null
                        )
                    )
                }
            }
            return
        }
        closeListeners()
        scheduleListenerRecoveryAttempt()
    }

    private fun finishListenerRecoveryFailure() {
        listenerRecoveryPending = false
        listenerRecoveryAttempts = 0
        cancelSystemHotspotRetry()
        closeListeners()
        VpnHotspotSharingManager.updateHotspotIp(null)
        MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_HOTSPOT_IP_CHANGED, "")
        if (VpnHotspotSharingManager.providerMode() == VpnHotspotSharingManager.MODE_WIFI_DIRECT) {
            val snapshot = wifiDirectProvider?.currentSnapshot()
                ?: HotspotProviderSnapshot(HotspotProviderState.ACTIVE)
            MessageHelper.sendMsg2UI(
                this, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS,
                snapshot.copy(
                    state = HotspotProviderState.FAILED,
                    failureReason = -6,
                    failureMessage = "Proxy listener stopped unexpectedly."
                )
            )
        }
    }

    private fun closeListeners() {
        cancelSystemHotspotWatchdog()
        runCatching { httpServer?.close() }
        runCatching { socksServer?.close() }
        httpServer = null
        socksServer = null
        boundIp = null
        boundHttpPort = null
        boundSocksPort = null
        boundHttpCredentials = null
        boundSocksCredentials = null
        if (!destroyed.get()) updateHotspotNotification(active = false)
    }

    private fun updateHotspotNotification(active: Boolean) {
        NotificationHelper.startForeground(
            this,
            NotificationChannelType.HOTSPOT_SHARING,
            getString(AppConfigHotspotStrings.title),
            if (active) getString(AppConfigHotspotStrings.content)
            else getString(dev.rxzone.one.R.string.notification_hotspot_sharing_waiting)
        )
    }

    override fun onDestroy() {
        destroyed.set(true)
        handler.removeCallbacksAndMessages(null)
        cancelSystemHotspotRetry()
        cancelSystemHotspotWatchdog()
        runCatching { unregisterReceiver(hotspotReceiver) }
        runCatching { unregisterReceiver(wifiDirectReceiver) }
        wifiDirectProvider?.stop()
        wifiDirectProvider = null
        closeListeners()
        NotificationHelper.stopForeground(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    private fun receiverFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) android.content.Context.RECEIVER_NOT_EXPORTED else 0
}

/** Kept separate so notification text is localized through Android resources. */
private object AppConfigHotspotStrings {
    val title: Int get() = dev.rxzone.one.R.string.notification_hotspot_sharing
    val content: Int get() = dev.rxzone.one.R.string.notification_hotspot_sharing_active
}
