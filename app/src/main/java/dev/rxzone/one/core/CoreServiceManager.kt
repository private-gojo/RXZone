package dev.rxzone.one.core

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import androidx.core.content.ContextCompat
import dev.rxzone.one.AppConfig
import dev.rxzone.one.contracts.IDialerService
import dev.rxzone.one.contracts.ServiceControl
import dev.rxzone.one.dto.ConnectionTestResult
import dev.rxzone.one.dto.OutboundTrafficStat
import dev.rxzone.one.dto.entities.ProfileItem
import dev.rxzone.one.enums.BrowserDialerMode
import dev.rxzone.one.enums.EConfigType
import dev.rxzone.one.extension.delay
import dev.rxzone.one.extension.isNotNullEmpty
import dev.rxzone.one.handler.MmkvManager
import dev.rxzone.one.handler.NotificationManager
import dev.rxzone.one.handler.SettingsManager
import dev.rxzone.one.hotspot.HotspotBackendRegistry
import dev.rxzone.one.hotspot.VpnHotspotSharingManager
import dev.rxzone.one.hotspot.XrayHotspotBackend
import dev.rxzone.one.hotspot.SshHotspotBackend
import dev.rxzone.one.handler.SpeedtestManager
import dev.rxzone.one.helper.MessageHelper
import dev.rxzone.one.service.HotspotManagerService
import dev.rxzone.one.service.CoreVpnService
import dev.rxzone.one.service.DialerNativeService
import dev.rxzone.one.service.DialerWebviewService
import dev.rxzone.one.service.NetworkMonitor
import dev.rxzone.one.util.LogUtil
import dev.rxzone.one.util.RxzTiming
import dev.rxzone.one.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.ProcessFinder
import java.lang.ref.SoftReference
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicLong

object CoreServiceManager {

    private enum class ActiveCore { NONE, STARTING_XRAY, XRAY, STARTING_SSH, SSH }

    @Volatile
    private var activeCore = ActiveCore.NONE
    private val coreController: CoreController by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CoreNativeManager.newCoreController(CoreCallback())
    }
    private val sshStartScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sshStartGeneration = AtomicLong(0L)
    private val mMsgReceive = ReceiveMessageHandler()
    private var currentConfig: ProfileItem? = null
    private var processFinder: XrayProcessFinder? = null
    private var browserDialer: IDialerService? = null
    private var networkMonitor: NetworkMonitor? = null
    private val connectionTestScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var xrayHotspotRegistration: HotspotBackendRegistry.Registration? = null

    @Volatile
    private var isReloading = false

    /** Tun descriptor the core was started with, null in the proxy only and root run modes. */
    private var currentVpnInterface: ParcelFileDescriptor? = null

    var serviceControl: SoftReference<ServiceControl>? = null

    /**
     * Checks if the V2Ray service is running.
     * @return True if the service is running, false otherwise.
     */
    fun isRunning(): Boolean = when (activeCore) {
        ActiveCore.NONE -> false
        ActiveCore.STARTING_XRAY, ActiveCore.STARTING_SSH, ActiveCore.SSH -> true
        ActiveCore.XRAY -> coreController.isRunning
    }

    fun isXrayRunning(): Boolean = activeCore == ActiveCore.XRAY && coreController.isRunning

    /**
     * Gets the name of the currently running server.
     * @return The name of the running server.
     */
    fun getRunningServerName() = currentConfig?.remarks.orEmpty()

    /**
     * Refer to the official documentation for [registerReceiver](https://developer.android.com/reference/androidx/core/content/ContextCompat#registerReceiver(android.content.Context,android.content.BroadcastReceiver,android.content.IntentFilter,int):
     * `registerReceiver(Context, BroadcastReceiver, IntentFilter, int)`.
     * Starts the V2Ray core service.
     */
    fun startCoreLoop(vpnInterface: ParcelFileDescriptor?): Boolean {
        RxzTiming.mark("core_start_loop_begin")
        if (isRunning()) {
            LogUtil.w(AppConfig.TAG, "StartCore-Manager: Core already running")
            return false
        }

        val service = getService()
        if (service == null) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Service is null")
            return false
        }

        try {
            doStartCoreLoop(service, vpnInterface)
            RxzTiming.mark("core_start_loop_returned")
            return true
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            activeCore = ActiveCore.NONE
            unregisterXrayHotspotBackend()
            unregisterSshHotspotBackend()
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: $message", e)
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, message)
            NotificationManager.cancelNotification()
            return false
        }
    }

    @Throws(Exception::class)
    private fun doStartCoreLoop(service: Service, vpnInterface: ParcelFileDescriptor?) {
        val mFilter = IntentFilter(AppConfig.BROADCAST_ACTION_SERVICE)
        mFilter.addAction(Intent.ACTION_SCREEN_ON)
        mFilter.addAction(Intent.ACTION_SCREEN_OFF)
        mFilter.addAction(Intent.ACTION_USER_PRESENT)
        ContextCompat.registerReceiver(service, mMsgReceive, mFilter, ContextCompat.RECEIVER_NOT_EXPORTED)

        currentVpnInterface = vpnInterface
        launchCore(service, vpnInterface)
        startNetworkMonitor(service)
    }

    private fun initializeXray(service: Service) {
        CoreNativeManager.initCoreEnv(service)
        if (processFinder == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            processFinder = XrayProcessFinder(service)
            coreController.registerProcessFinder(processFinder)
        }
    }

    private fun startSshCoreAsync(
        service: Service,
        vpnService: CoreVpnService,
        config: ProfileItem,
        isReload: Boolean
    ) {
        val generation = sshStartGeneration.incrementAndGet()
        sshStartScope.launch {
            try {
                RxzTiming.mark("ssh_start_begin")
                val socksPort = SshEngine.start(config, vpnService)
                RxzTiming.mark("ssh_engine_started")
                if (generation != sshStartGeneration.get()) {
                    SshEngine.stop()
                    return@launch
                }

                val hevStarted = withContext(Dispatchers.Main.immediate) {
                    vpnService.startSshTun2Socks(socksPort)
                }
                RxzTiming.mark(if (hevStarted) "ssh_tun2socks_started" else "ssh_tun2socks_failed")
                if (!hevStarted) error("Failed to start HEV TUN-to-SOCKS adapter")

                if (generation != sshStartGeneration.get()) {
                    withContext(Dispatchers.Main.immediate) { vpnService.stopSshTun2Socks() }
                    SshEngine.stop()
                    return@launch
                }

                activeCore = ActiveCore.SSH
                withContext(Dispatchers.Main.immediate) {
                    registerSshHotspotBackend()
                    if (!isReload) {
                        RxzTiming.mark("start_success_sent_ssh")
                        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_SUCCESS, "")
                    }
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Standalone SSH core started; HEV upstream 127.0.0.1:$socksPort")
                }
            } catch (e: Exception) {
                if (generation != sshStartGeneration.get()) return@launch
                activeCore = ActiveCore.NONE
                SshEngine.stop()
                val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
                withContext(Dispatchers.Main.immediate) {
                    vpnService.stopSshTun2Socks()
                    unregisterSshHotspotBackend()
                    LogUtil.e(AppConfig.TAG, "StartCore-Manager: SSH core failed: $message", e)
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, message)
                    NotificationManager.cancelNotification()
                    serviceControl?.get()?.stopService()
                }
            }
        }
    }

    @Throws(Exception::class)
    private fun launchCore(service: Service, vpnInterface: ParcelFileDescriptor?, isReload: Boolean = false) {
        val guid = MmkvManager.getSelectServer() ?: error("No server selected")
        val config = MmkvManager.decodeServerConfig(guid) ?: error("Failed to decode server config")
        currentConfig = config

        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Starting core loop for ${config.remarks}")
        if (config.configType == EConfigType.SSH) {
            val tunService = service as? CoreVpnService
                ?: error("SSH profiles require Android VPN mode")
            if (vpnInterface == null) error("SSH profiles require a VPN TUN interface")
            unregisterXrayHotspotBackend()
            unregisterSshHotspotBackend()
            activeCore = ActiveCore.STARTING_SSH
            NotificationManager.showNotification(currentConfig)
            startSshCoreAsync(service, tunService, config, isReload)
            return
        }

        initializeXray(service)
        activeCore = ActiveCore.STARTING_XRAY
        RxzTiming.mark("config_build_begin")
        val result = CoreConfigManager.getV2rayConfig(service, guid)
        RxzTiming.mark("config_build_complete")
        if (!result.status) {
            error(result.errorMessage.ifBlank { "Failed to get V2Ray config" })
        }

        currentConfig = config
        var tunFd = vpnInterface?.fd ?: 0
        val dialerMode = BrowserDialerMode.from(config.browserDialerMode)
        val dialerAddr = if (dialerMode != null) {
            "127.0.0.1:${Utils.findRandomFreePort()}"
        } else {
            ""
        }
        if (SettingsManager.isUsingHevTun()) {
            tunFd = 0
        }

        NotificationManager.showNotification(currentConfig)
        if (dialerAddr.isNotNullEmpty()) {
            CoreNativeManager.reconcileBrowserDialer(dialerAddr)
        }
        RxzTiming.mark("xray_core_start_begin")
        coreController.startLoop(result.content, tunFd)
        RxzTiming.mark("xray_core_start_returned")

        if (!coreController.isRunning) {
            activeCore = ActiveCore.NONE
            error("Core failed to start")
        }
        activeCore = ActiveCore.XRAY
        val allowCoreInboundFromLan = VpnHotspotSharingManager.shouldAllowCoreInboundFromLan()
        MmkvManager.encodeSettings(AppConfig.PREF_RUNTIME_PROXY_SHARING_ACTIVE, allowCoreInboundFromLan)
        registerXrayHotspotBackend()

        if (browserDialer != null) {
            browserDialer!!.stop()
            browserDialer = null
        }
        when (dialerMode) {
            BrowserDialerMode.OKHTTP -> {
                browserDialer = DialerNativeService()
                browserDialer!!.start(service, dialerAddr)
            }

            BrowserDialerMode.WEBVIEW -> {
                browserDialer = DialerWebviewService()
                browserDialer!!.start(service, dialerAddr)
            }

            else -> {}
        }

        if (!isReload) {
            RxzTiming.mark("start_success_sent_xray")
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_SUCCESS, "")
        }
        NotificationManager.startSpeedNotification()
        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core started successfully")
    }

    /**
     * Stops the V2Ray core service.
     * Unregisters broadcast receivers, stops notifications, and shuts down plugins.
     * @return True if the core was stopped successfully, false otherwise.
     */
    fun stopCoreLoop(): Boolean {
        RxzTiming.mark("core_stop_begin")
        val previousCore = activeCore
        sshStartGeneration.incrementAndGet()
        activeCore = ActiveCore.NONE
        unregisterXrayHotspotBackend()
        unregisterSshHotspotBackend()
        connectionTestScope.coroutineContext.cancelChildren()

        RxzTiming.mark("network_monitor_stop_begin")
        networkMonitor?.unregister()
        networkMonitor = null
        RxzTiming.mark("network_monitor_stop_complete")
        currentVpnInterface = null

        if (previousCore == ActiveCore.SSH || previousCore == ActiveCore.STARTING_SSH) {
            RxzTiming.mark("ssh_stop_begin")
            SshEngine.stop()
            RxzTiming.mark("ssh_stop_complete")
            RxzTiming.mark("ssh_tun2socks_stop_begin")
            (serviceControl?.get()?.getService() as? CoreVpnService)?.stopSshTun2Socks()
            RxzTiming.mark("ssh_tun2socks_stop_complete")
        } else if (previousCore == ActiveCore.XRAY || previousCore == ActiveCore.STARTING_XRAY) {
            RxzTiming.mark("xray_stop_begin")
            if (coreController.isRunning) {
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        coreController.stopLoop()
                        RxzTiming.mark("xray_stop_complete")
                    } catch (e: Exception) {
                        LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to stop Xray loop", e)
                    }
                }
            }
            CoreNativeManager.reconcileBrowserDialer("")
        }

        if (browserDialer != null) {
            RxzTiming.mark("browser_dialer_stop_begin")
            browserDialer!!.stop()
            browserDialer = null
            RxzTiming.mark("browser_dialer_stop_complete")
        }

        val service = getService() ?: return false
        RxzTiming.mark("stop_success_sent")
        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_STOP_SUCCESS, "")
        NotificationManager.cancelNotification()

        try {
            service.unregisterReceiver(mMsgReceive)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to unregister receiver", e)
        }

        return true
    }

    private fun registerXrayHotspotBackend() {
        unregisterSshHotspotBackend()
        unregisterXrayHotspotBackend()
        xrayHotspotRegistration = HotspotBackendRegistry.register("xray", XrayHotspotBackend)
        if (VpnHotspotSharingManager.isEnabled()) {
            getService()?.let { HotspotManagerService.reconfigure(it) }
        }
    }

    private var sshHotspotRegistration: HotspotBackendRegistry.Registration? = null

    private fun registerSshHotspotBackend() {
        unregisterXrayHotspotBackend()
        unregisterSshHotspotBackend()
        sshHotspotRegistration = HotspotBackendRegistry.register("ssh", SshHotspotBackend)
        if (VpnHotspotSharingManager.isEnabled()) {
            getService()?.let { HotspotManagerService.reconfigure(it) }
        }
    }

    private fun unregisterSshHotspotBackend() {
        val registration = sshHotspotRegistration ?: return
        sshHotspotRegistration = null
        HotspotBackendRegistry.unregister(registration)
        if (VpnHotspotSharingManager.isEnabled()) {
            getService()?.let { HotspotManagerService.reconfigure(it) }
        }
    }

    private fun unregisterXrayHotspotBackend() {
        val registration = xrayHotspotRegistration ?: return
        xrayHotspotRegistration = null
        HotspotBackendRegistry.unregister(registration)
        if (VpnHotspotSharingManager.isEnabled()) {
            getService()?.let { HotspotManagerService.reconfigure(it) }
        }
    }

    /**
     * Subscribes to upstream network changes for whichever run mode is active.
     * All three services share this manager, so the tunnel recovers from a handover in proxy only
     * and root mode as well, not just behind the VPN interface.
     */
    private fun startNetworkMonitor(service: Service) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (networkMonitor != null) return

        val connectivity = service.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        networkMonitor = NetworkMonitor(
            connectivity = connectivity,
            onUnderlyingNetworksChanged = { networks -> serviceControl?.get()?.setUnderlyingNetworks(networks) },
            onHandover = { reloadCore() },
        ).also { it.register() }
    }

    fun requestReloadIfInboundPolicyChanged() {
        if (
            isRunning() &&
            MmkvManager.decodeSettingsBool(AppConfig.PREF_RUNTIME_PROXY_SHARING_ACTIVE) !=
                VpnHotspotSharingManager.shouldAllowCoreInboundFromLan() &&
            !isReloading
        ) {
            reloadScope.launch { reloadCore() }
        }
    }

    @Synchronized
    fun reloadCore(): Boolean {
        if (isReloading) return false
        val service = getService() ?: return false
        if (!isRunning()) return false
        if (activeCore == ActiveCore.SSH) {
            SshEngine.rebind()
            return true
        }
        if (activeCore != ActiveCore.XRAY) return false

        return try {
            val tunFd = currentVpnInterface

            isReloading = true
            connectionTestScope.coroutineContext.cancelChildren()
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload start...")

            unregisterXrayHotspotBackend()
            coreController.stopLoop()
            launchCore(service, tunFd, isReload = true)

            LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload finished")
            true
        } catch (e: Exception) {
            unregisterXrayHotspotBackend()
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to reload core: $message", e)
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, message)
            false
        } finally {
            isReloading = false
        }
    }

    /**
     * Queries and resets all outbound traffic counters in one core call.
     * Go side format: tag,direction,value;tag,direction,value;
     */
    fun queryAllOutboundTrafficStats(): List<OutboundTrafficStat> {
        // The stats manager is gone once the core stops, querying it then reaches into freed state.
        if (activeCore != ActiveCore.XRAY || !coreController.isRunning) return emptyList()

        val payload = coreController.queryAllOutboundTrafficStats()

        val result = ArrayList<OutboundTrafficStat>()

        payload.split(';').forEach { entry ->
            if (entry.isBlank()) return@forEach

            val parts = entry.split(',', limit = 3)
            if (parts.size != 3) return@forEach

            val value = parts[2].toLongOrNull() ?: return@forEach

            result.add(
                OutboundTrafficStat(
                    tag = parts[0],
                    direction = parts[1],
                    value = value,
                )
            )
        }
//        LogUtil.d(AppConfig.TAG, "Queried outbound traffic stats: $result")
        return result
    }

    /**
     * Measures the connection delay for the current V2Ray configuration.
     * Tests with primary URL first, then falls back to alternative URL if needed.
     * Also fetches remote IP information if the delay test was successful.
     */
    private fun measureV2rayDelay(requestId: String) {
        val service = getService() ?: return
        if (activeCore != ActiveCore.XRAY || !coreController.isRunning || isReloading) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
            return
        }

        connectionTestScope.coroutineContext.cancelChildren()
        connectionTestScope.launch {
            var time = -1L
            var errorStr = ""

            try {
                time = coreController.measureDelay(SettingsManager.getDelayTestUrl())
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to measure delay", e)
                errorStr = e.message?.substringAfter("\":").orEmpty()
            }
            if (time == -1L) {
                ensureActive()
                try {
                    time = coreController.measureDelay(SettingsManager.getDelayTestUrl(true))
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to measure delay", e)
                    errorStr = e.message?.substringAfter("\":").orEmpty()
                }
            }

            ensureActive()
            val initialResult = ConnectionTestResult(
                delayMillis = time,
                errorMessage = errorStr,
                country = null,
                ipAddress = null,
            )
            withContext(Dispatchers.Main.immediate) {
                if (isRunning()) {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_RESULT, initialResult, requestId)
                } else {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
                    return@withContext
                }
            }

            if (time >= 0) {
                val endpoint = SpeedtestManager.getRemoteIPInfo()
                if (endpoint != null && (endpoint.country != null || endpoint.ipAddress != null)) {
                    ensureActive()
                    val fullResult = ConnectionTestResult(
                        delayMillis = time,
                        errorMessage = errorStr,
                        country = endpoint.country,
                        ipAddress = endpoint.ipAddress,
                    )
                    withContext(Dispatchers.Main.immediate) {
                        if (isRunning()) {
                            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_RESULT, fullResult, requestId)
                        }
                    }
                }
            }
        }.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
            }
        }
    }

    /**
     * Gets the current service instance.
     * @return The current service instance, or null if not available.
     */
    private fun getService(): Service? {
        return serviceControl?.get()?.getService()
    }

    /**
     * Core callback handler implementation for handling V2Ray core events.
     * Handles startup, shutdown, socket protection, and status emission.
     */
    private class CoreCallback : CoreCallbackHandler {
        /**
         * Called when V2Ray core starts up.
         * @return 0 for success, any other value for failure.
         */
        override fun startup(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback startup")
            return 0
        }

        /**
         * Called when V2Ray core shuts down.
         * @return 0 for success, any other value for failure.
         */
        override fun shutdown(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback shutdown")
            return 0
        }

        /**
         * Called when V2Ray core emits status information.
         * @param l Status code.
         * @param s Status message.
         * @return Always returns 0.
         */
        override fun onEmitStatus(l: Long, s: String?): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback onEmitStatus $s")
            return 0
        }
    }

    /**
     * Process finder implementation for Xray core.
     * Uses ConnectivityManager to find the owning UID of a connection based on network parameters.
     */
    private class XrayProcessFinder(context: Context) : ProcessFinder {
        private val cm: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)

        override fun findProcessByConnection(network: String, srcIP: String, srcPort: Long, destIP: String, destPort: Long): Long {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1L
            if (cm == null) return -1L
            val proto = when (network) {
                "tcp" -> OsConstants.IPPROTO_TCP
                "udp" -> OsConstants.IPPROTO_UDP
                else -> return -1L
            }

            if (destIP.isBlank() || destPort == 0L) {
                LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to :$destPort, (no dest)")
                return -1L
            }

            return try {
                val uid = cm.getConnectionOwnerUid(
                    proto,
                    InetSocketAddress(srcIP, srcPort.toInt()),
                    InetSocketAddress(destIP, destPort.toInt())
                ).toLong()
                LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to $destIP:$destPort, uid=$uid")
                //LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to $destIP:$destPort, uid=$uid,${PackageUidResolver.uidToPackageName(uid.toString())}")

                uid
            } catch (_: Exception) {
                -1L
            }
        }
    }

    /**
     * Broadcast receiver for handling messages sent to the service.
     * Handles registration, service control, and screen events.
     */
    private class ReceiveMessageHandler : BroadcastReceiver() {
        /**
         * Handles received broadcast messages.
         * Processes service control messages and screen state changes.
         * @param ctx The context in which the receiver is running.
         * @param intent The intent being received.
         */
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val serviceControl = serviceControl?.get() ?: return
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_REGISTER_CLIENT -> {
                    val requestId = intent?.getStringExtra(MessageHelper.EXTRA_REQUEST_ID)
                    if (isRunning()) {
                        MessageHelper.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_RUNNING, "", requestId)
                    } else {
                        MessageHelper.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_NOT_RUNNING, "", requestId)
                    }
                    HotspotManagerService.publishWifiDirectStatus(serviceControl.getService())
                }

                AppConfig.MSG_UNREGISTER_CLIENT -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_START -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_STOP -> {
                    RxzTiming.mark("stop_service_message_received")
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Stop service")
                    serviceControl.stopService()
                }

                AppConfig.MSG_START_WIFI_DIRECT_HOTSPOT -> {
                    HotspotManagerService.startWifiDirect(serviceControl.getService())
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                }

                AppConfig.MSG_STOP_WIFI_DIRECT_HOTSPOT -> {
                    HotspotManagerService.stopWifiDirect(serviceControl.getService())
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                }

                AppConfig.MSG_STATE_RESTART -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Restart service")
                    // The UI and daemon run in separate processes, so acknowledge the active
                    // daemon before stopping it instead of relying on possibly stale UI state.
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK

                    val pendingResult = goAsync()
                    CoroutineScope(Dispatchers.Default).launch {
                        try {
                            serviceControl.stopService()
                            delay(500L)
                            LauncherManager.startService(serviceControl.getService())
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }

                AppConfig.MSG_MEASURE_DELAY -> {
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                    measureV2rayDelay(intent.getStringExtra("content").orEmpty())
                }
            }

            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen off")
                    NotificationManager.stopSpeedNotification()
                }

                Intent.ACTION_SCREEN_ON -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen on")
                    NotificationManager.startSpeedNotification()
                }
            }
        }
    }
}
