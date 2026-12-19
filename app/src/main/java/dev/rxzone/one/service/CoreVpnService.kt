package dev.rxzone.one.service

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Network
import android.net.ProxyInfo
import android.net.VpnService
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.StrictMode
import android.content.BroadcastReceiver
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import dev.rxzone.one.helper.MessageHelper
import dev.rxzone.one.hotspot.SystemHotspotProvider
import dev.rxzone.one.hotspot.HotspotAddressResolver
import dev.rxzone.one.hotspot.VpnHotspotSharingManager
import dev.rxzone.one.hotspot.WifiDirectHotspotProvider
import dev.rxzone.one.hotspot.HotspotProviderSnapshot
import dev.rxzone.one.hotspot.HotspotProviderState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import dev.rxzone.one.AppConfig
import dev.rxzone.one.AppConfig.LOOPBACK
import dev.rxzone.one.BuildConfig
import dev.rxzone.one.contracts.ServiceControl
import dev.rxzone.one.contracts.Tun2SocksControl
import dev.rxzone.one.core.CoreServiceManager
import dev.rxzone.one.handler.AppLocaleManager
import dev.rxzone.one.handler.MmkvManager
import dev.rxzone.one.handler.NotificationManager
import dev.rxzone.one.handler.SettingsManager
import dev.rxzone.one.root.RootLanSharing
import dev.rxzone.one.util.LogUtil
import dev.rxzone.one.util.Utils
import java.lang.ref.SoftReference
import java.util.concurrent.atomic.AtomicBoolean

@SuppressLint("VpnServicePolicy")
class CoreVpnService : VpnService(), ServiceControl {
    private lateinit var mInterface: ParcelFileDescriptor
    private var isRunning = false
    private var tun2SocksService: Tun2SocksControl? = null
    private val isStartingLock = AtomicBoolean(false)
    private val hotspotMonitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var hotspotMonitorJob: Job? = null
    private var hotspotReceiverRegistered = false
    private var wifiDirectProvider: WifiDirectHotspotProvider? = null
    private var wifiP2pReceiverRegistered = false
    private var wifiDirectApplying = false
    private var wifiDirectStopping = false
    private var wifiDirectStopNeedsReload = false
    private var wifiDirectRestartAfterStop = false
    private val wifiP2pStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) {
                wifiDirectProvider?.refreshGroupInfo()
            }
        }
    }

    private val hotspotStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!VpnHotspotSharingManager.isEnabled() ||
                VpnHotspotSharingManager.providerMode() == VpnHotspotSharingManager.MODE_WIFI_DIRECT
            ) return
            hotspotMonitorJob?.cancel()
            hotspotMonitorJob = hotspotMonitorScope.launch {
                delay(600L)
                val currentIp = SystemHotspotProvider().ipv4Address
                if (VpnHotspotSharingManager.updateHotspotIp(currentIp)) {
                    LogUtil.i(AppConfig.TAG, "VPN hotspot interface changed; reloading proxy listeners")
                    if (!CoreServiceManager.reloadCoreForHotspotSharing()) {
                        VpnHotspotSharingManager.disable()
                    } else {
                        MessageHelper.sendMsg2UI(this@CoreVpnService, AppConfig.MSG_STATE_HOTSPOT_IP_CHANGED, currentIp.orEmpty())
                    }
                }
            }
        }
    }


    override fun onCreate() {
        super.onCreate()
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service created")
        val policy = StrictMode.ThreadPolicy.Builder().permitAll().build()
        StrictMode.setThreadPolicy(policy)
        CoreServiceManager.serviceControl = SoftReference(this)
        VpnHotspotSharingManager.disable()
        try {
            val filter = IntentFilter().apply {
                addAction("android.net.conn.TETHER_STATE_CHANGED")
                addAction("android.net.wifi.WIFI_AP_STATE_CHANGED")
            }
            ContextCompat.registerReceiver(this, hotspotStateReceiver, filter, Utils.receiverFlags())
            hotspotReceiverRegistered = true
            ContextCompat.registerReceiver(
                this, wifiP2pStateReceiver,
                IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION),
                Utils.receiverFlags()
            )
            wifiP2pReceiverRegistered = true
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "Failed to register hotspot state receiver", e)
        }
    }

    override fun onRevoke() {
        LogUtil.w(AppConfig.TAG, "StartCore-VPN: Permission revoked")
        stopAllService()
    }

//    override fun onLowMemory() {
//        stopV2Ray()
//        super.onLowMemory()
//    }

    override fun onDestroy() {
        super.onDestroy()
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service destroyed")

        // Ensure VPN interface is properly closed when the service is destroyed without
        // going through stopAllService() (e.g. when killed unexpectedly). isRunning is
        // set to false at the start of stopAllService(), so this guard prevents a double-close.
        if (isRunning) {
            try {
                if (::mInterface.isInitialized) {
                    mInterface.close()
                    LogUtil.i(AppConfig.TAG, "StartCore-VPN: VPN interface closed in onDestroy")
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to close interface in onDestroy", e)
            }
        }

        unlockStart()
        hotspotMonitorJob?.cancel()
        hotspotMonitorScope.cancel()
        if (wifiP2pReceiverRegistered) {
            runCatching { unregisterReceiver(wifiP2pStateReceiver) }
            wifiP2pReceiverRegistered = false
        }
        wifiDirectStopping = false
        wifiDirectRestartAfterStop = false
        wifiDirectStopNeedsReload = false
        wifiDirectProvider?.stop()
        wifiDirectProvider = null
        if (hotspotReceiverRegistered) {
            runCatching { unregisterReceiver(hotspotStateReceiver) }
            hotspotReceiverRegistered = false
        }
        VpnHotspotSharingManager.disable()
        NotificationManager.cancelNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        NotificationManager.ensureForeground()
        // Always-on VPN restarts from OS deliver intent.action == SERVICE_INTERFACE or null intent.
        // Reset any stuck start lock left by a killed process to allow setupVpnService() to run.
        val isSystemVpnStart = intent == null || intent.action == SERVICE_INTERFACE
        if (isSystemVpnStart) {
            unlockStart()
        }
        if (!tryLockStart()) {
            LogUtil.w(AppConfig.TAG, "StartCore-VPN: Start already in progress")
            return START_NOT_STICKY
        }
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service command received, systemVpnStart=$isSystemVpnStart")
        if (VpnHotspotSharingManager.isEnabled() &&
            VpnHotspotSharingManager.providerMode() == VpnHotspotSharingManager.MODE_SYSTEM
        ) {
            VpnHotspotSharingManager.updateHotspotIp(HotspotAddressResolver.findHotspotIpv4())
        }
        if (!setupVpnService()) {
            unlockStart()
            // Stop service if setup fails to avoid infinite restart loops (START_STICKY)
            stopSelf()
            return START_NOT_STICKY
        }
        startService()
        return START_STICKY
    }

    fun publishWifiDirectStatus() {
        wifiDirectProvider?.currentSnapshot()?.let {
            MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS, it)
        }
    }

    fun startWifiDirectHotspot() {
        if (wifiDirectStopping) return
        if (!isRunning || SettingsManager.isRootMode() || !SettingsManager.isVpnMode()) {
            MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS,
                HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -5))
            return
        }
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) {
            MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS,
                HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -2))
            return
        }
        val existingProvider = wifiDirectProvider
        if (existingProvider != null && existingProvider.state != HotspotProviderState.STOPPED) {
            if (!wifiDirectStopping) {
                wifiDirectStopping = true
                wifiDirectRestartAfterStop = existingProvider.state == HotspotProviderState.FAILED
                wifiDirectStopNeedsReload = VpnHotspotSharingManager.isEnabled()
                existingProvider.stop()
            }
            return
        }
        wifiDirectProvider = WifiDirectHotspotProvider(this) { snapshot ->
            if (snapshot.state == HotspotProviderState.STOPPED && wifiDirectStopping) {
                finishWifiDirectStop()
            } else when {
                snapshot.state == HotspotProviderState.ACTIVE && snapshot.ipv4Address != null -> {
                    if (!wifiDirectApplying && VpnHotspotSharingManager.isEnabled() &&
                        VpnHotspotSharingManager.hotspotIp() == snapshot.ipv4Address
                    ) {
                        // Client-count or credential-state updates do not require an Xray core restart.
                        MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS, snapshot)
                    } else if (!wifiDirectApplying) {
                        wifiDirectApplying = true
                        MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS,
                            snapshot.copy(state = HotspotProviderState.STARTING))
                        hotspotMonitorScope.launch {
                        try {
                            val ip = snapshot.ipv4Address
                            val httpPort = VpnHotspotSharingManager.httpPort()
                            val socksPort = VpnHotspotSharingManager.socksPort()
                            val bindError = VpnHotspotSharingManager.validateBindings(ip, httpPort, socksPort)
                            if (bindError != null) {
                                VpnHotspotSharingManager.disable()
                                MessageHelper.sendMsg2UI(this@CoreVpnService, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS,
                                    snapshot.copy(state = HotspotProviderState.FAILED, failureReason = -6, failureMessage = bindError))
                                wifiDirectProvider?.stop()
                            } else {
                                VpnHotspotSharingManager.enable(ip, httpPort, socksPort)
                                val reloaded = CoreServiceManager.reloadCoreForHotspotSharing()
                                if (reloaded) {
                                    MessageHelper.sendMsg2UI(this@CoreVpnService, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS, snapshot)
                                } else {
                                    VpnHotspotSharingManager.disable()
                                    MessageHelper.sendMsg2UI(this@CoreVpnService, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS,
                                        snapshot.copy(state = HotspotProviderState.FAILED, failureReason = -7, failureMessage = "Xray core reload failed."))
                                    wifiDirectProvider?.stop()
                                }
                            }
                        } finally {
                            wifiDirectApplying = false
                        }
                        }
                    }
                }
                snapshot.state == HotspotProviderState.FAILED -> {
                    if (wifiDirectStopping) {
                        wifiDirectStopping = false
                        wifiDirectRestartAfterStop = false
                        wifiDirectStopNeedsReload = false
                    }
                    if (snapshot.failureReason == -8) wifiDirectProvider?.stop()
                    if (VpnHotspotSharingManager.isEnabled()) {
                        VpnHotspotSharingManager.disable()
                        hotspotMonitorScope.launch { CoreServiceManager.reloadCoreForHotspotSharing() }
                    }
                }
            }
            if (!(snapshot.state == HotspotProviderState.STOPPED && wifiDirectStopping) &&
                (snapshot.state != HotspotProviderState.ACTIVE || snapshot.ipv4Address == null)
            ) {
                MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS, snapshot)
            }
        }
        wifiDirectProvider?.start()
    }

    fun stopWifiDirectHotspot() {
        if (wifiDirectStopping) return
        wifiDirectStopping = true
        wifiDirectStopNeedsReload = VpnHotspotSharingManager.isEnabled()
        val provider = wifiDirectProvider
        if (provider == null) finishWifiDirectStop() else provider.stop()
    }

    private fun finishWifiDirectStop() {
        VpnHotspotSharingManager.disable()
        hotspotMonitorScope.launch {
            val reloaded = !wifiDirectStopNeedsReload || CoreServiceManager.reloadCoreForHotspotSharing()
            wifiDirectProvider = null
            wifiDirectStopping = false
            wifiDirectStopNeedsReload = false
            val snapshot = if (reloaded) {
                HotspotProviderSnapshot(HotspotProviderState.STOPPED)
            } else {
                HotspotProviderSnapshot(HotspotProviderState.FAILED, failureReason = -7)
            }
            MessageHelper.sendMsg2UI(this@CoreVpnService, AppConfig.MSG_STATE_WIFI_DIRECT_STATUS, snapshot)
            val restart = wifiDirectRestartAfterStop
            wifiDirectRestartAfterStop = false
            if (restart) {
                hotspotMonitorScope.launch(Dispatchers.Main) { startWifiDirectHotspot() }
            }
        }
    }

    override fun getService(): Service {
        return this
    }

    override fun startService() {
        if (!::mInterface.isInitialized) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Interface not initialized")
            return
        }
        if (!CoreServiceManager.startCoreLoop(mInterface)) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to start core loop")
            stopAllService()
            return
        }

        // Start LAN sharing if enabled in settings
        RootLanSharing.startClientSharing(this)
    }

    override fun stopService() {
        stopAllService(true)
    }

    override fun vpnProtect(socket: Int): Boolean {
        return protect(socket)
    }

    override fun setUnderlyingNetworks(networks: Array<Network>?): Boolean {
        return super<VpnService>.setUnderlyingNetworks(networks)
    }

    override fun attachBaseContext(newBase: Context?) {
        val context = newBase?.let(AppLocaleManager::localizedContext)
        super.attachBaseContext(context)
    }

    /**
     * Sets up the VPN service.
     * Prepares the VPN and configures it if preparation is successful.
     */
    private fun setupVpnService(): Boolean {
        val prepare = prepare(this)
        if (prepare != null) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Permission not granted")
            return false
        }

        if (configureVpnService() != true) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Configuration failed")
            return false
        }

        runTun2socks()
        return true
    }

    /**
     * Configures the VPN service.
     * @return True if the VPN service was configured successfully, false otherwise.
     */
    private fun configureVpnService(): Boolean {
        val builder = Builder()

        // Configure network settings (addresses, routing and DNS)
        configureNetworkSettings(builder)

        // Configure app-specific settings (session name and per-app proxy)
        configurePerAppProxy(builder)

        // Close the old interface since the parameters have been changed
        try {
            if (::mInterface.isInitialized) {
                mInterface.close()
            }
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "Failed to close old interface", e)
        }

        // Configure platform-specific features
        configurePlatformFeatures(builder)

        // Create a new interface using the builder and save the parameters
        try {
            mInterface = builder.establish()!!
            isRunning = true
            return true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to establish VPN interface", e)
            stopAllService()
        }
        return false
    }

    /**
     * Configures the basic network settings for the VPN.
     * This includes IP addresses, routing rules, and DNS servers.
     *
     * @param builder The VPN Builder to configure
     */
    private fun configureNetworkSettings(builder: Builder) {
        val vpnConfig = SettingsManager.getCurrentVpnInterfaceAddressConfig()
        val bypassLan = SettingsManager.routingRulesetsBypassLan()

        // Configure IPv4 settings
        builder.setMtu(SettingsManager.getVpnMtu())
        builder.addAddress(vpnConfig.ipv4Client, 30)

        // Configure routing rules
        if (bypassLan) {
            AppConfig.ROUTED_IP_LIST.forEach {
                val addr = it.split('/')
                builder.addRoute(addr[0], addr[1].toInt())
            }
        } else {
            builder.addRoute("0.0.0.0", 0)
        }

        // Configure IPv6 if enabled
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_IPV6_ENABLED) == true) {
            builder.addAddress(vpnConfig.ipv6Client, 126)
            if (bypassLan) {
                builder.addRoute("2000::", 3) // Currently only 1/8 of total IPv6 is in use
                builder.addRoute("fc00::", 18) // Xray-core default FakeIPv6 Pool
            } else {
                builder.addRoute("::", 0)
            }
        }

        // Configure DNS servers
        //if (MmkvManager.decodeSettingsBool(AppConfig.PREF_LOCAL_DNS_ENABLED) == true) {
        //  builder.addDnsServer(PRIVATE_VLAN4_ROUTER)
        //} else {
        SettingsManager.getVpnDnsServers().forEach {
            if (Utils.isPureIpAddress(it)) {
                builder.addDnsServer(it)
            }
        }

        //builder.setSession(V2RayServiceManager.getRunningServerName())
    }

    /**
     * Configures platform-specific VPN features for different Android versions.
     *
     * @param builder The VPN Builder to configure
     */
    private fun configurePlatformFeatures(builder: Builder) {
        // Android Q (API 29) and above: Configure metering and HTTP proxy
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
            if (MmkvManager.decodeSettingsBool(AppConfig.PREF_APPEND_HTTP_PROXY)) {
                builder.setHttpProxy(ProxyInfo.buildDirectProxy(LOOPBACK, SettingsManager.getHttpPort()))
            }
        }
    }

    /**
     * Configures per-app proxy rules for the VPN builder.
     *
     * - If per-app proxy is not enabled, disallow the VPN service's own package.
     * - If no apps are selected, disallow the VPN service's own package.
     * - If bypass mode is enabled, disallow all selected apps (including self).
     * - If proxy mode is enabled, only allow the selected apps (excluding self).
     *
     * @param builder The VPN Builder to configure.
     */
    private fun configurePerAppProxy(builder: Builder) {
        val selfPackageName = BuildConfig.APPLICATION_ID

        // If per-app proxy is not enabled, disallow the VPN service's own package and return
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_PER_APP_PROXY) == false) {
            builder.addDisallowedApplication(selfPackageName)
            return
        }

        // If no apps are selected, disallow the VPN service's own package and return
        val apps = MmkvManager.decodeSettingsStringSet(AppConfig.PREF_PER_APP_PROXY_SET)
        if (apps.isNullOrEmpty()) {
            builder.addDisallowedApplication(selfPackageName)
            return
        }

        val bypassApps = MmkvManager.decodeSettingsBool(AppConfig.PREF_BYPASS_APPS)
        // Handle the VPN service's own package according to the mode
        if (bypassApps) apps.add(selfPackageName) else apps.remove(selfPackageName)

        apps.forEach {
            try {
                if (bypassApps) {
                    // In bypass mode, disallow the selected apps
                    builder.addDisallowedApplication(it)
                } else {
                    // In proxy mode, only allow the selected apps
                    builder.addAllowedApplication(it)
                }
            } catch (e: PackageManager.NameNotFoundException) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to configure app", e)
            }
        }
    }

    /**
     * Runs the tun2socks process.
     * Starts the tun2socks process with the appropriate parameters.
     */
    private fun runTun2socks() {
        if (SettingsManager.isUsingHevTun()) {
            tun2SocksService = TProxyService(
                context = applicationContext,
                vpnInterface = mInterface,
                isRunningProvider = { isRunning },
                restartCallback = { runTun2socks() }
            )
        } else {
            tun2SocksService = null
        }

        tun2SocksService?.startTun2Socks()
    }

    private fun stopAllService(isForced: Boolean = true) {
//        val configName = defaultDPreference.getPrefString(PREF_CURR_CONFIG_GUID, "")
//        val emptyInfo = VpnNetworkInfo()
//        val info = loadVpnNetworkInfo(configName, emptyInfo)!! + (lastNetworkInfo ?: emptyInfo)
//        saveVpnNetworkInfo(configName, info)
        unlockStart()
        isRunning = false

        tun2SocksService?.stopTun2Socks()
        tun2SocksService = null

        RootLanSharing.stopClientSharing(this)
        wifiDirectStopping = false
        wifiDirectRestartAfterStop = false
        wifiDirectStopNeedsReload = false
        wifiDirectProvider?.stop()
        wifiDirectProvider = null
        VpnHotspotSharingManager.disable()

        CoreServiceManager.stopCoreLoop()

        if (isForced) {
            //stopSelf has to be called ahead of mInterface.close(). otherwise v2ray core cannot be stooped
            //It's strage but true.
            //This can be verified by putting stopself() behind and call stopLoop and startLoop
            //in a row for several times. You will find that later created v2ray core report port in use
            //which means the first v2ray core somehow failed to stop and release the port.
            stopSelf()

            // Add a small delay to allow the async core stop operation to complete
            // before closing the VPN interface, preventing a race condition that can
            // leave the VPN icon in the status bar after stopping the service.
            try {
                Thread.sleep(100)
            } catch (e: InterruptedException) {
                LogUtil.w(AppConfig.TAG, "StartCore-VPN: Sleep interrupted", e)
            }

            try {
                if (::mInterface.isInitialized) {
                    mInterface.close()
                    LogUtil.i(AppConfig.TAG, "StartCore-VPN: VPN interface closed")
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to close interface", e)
            }
        }
    }

    fun tryLockStart(): Boolean {
        LogUtil.w(AppConfig.TAG, "StartCore-VPN: tryLockStart: ${isStartingLock.get()}")
        return isStartingLock.compareAndSet(false, true)
    }

    fun unlockStart() {
        isStartingLock.set(false)
        LogUtil.w(AppConfig.TAG, "StartCore-VPN: unlockStart")
    }
}
