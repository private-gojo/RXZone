package dev.rxzone.one.ui.mobile.hotspot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.net.Uri
import android.net.wifi.WifiManager
import java.lang.reflect.Proxy
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.rxzone.one.AppConfig
import dev.rxzone.one.R
import dev.rxzone.one.enums.PermissionType
import dev.rxzone.one.helper.MessageHelper
import dev.rxzone.one.hotspot.SystemHotspotProvider
import dev.rxzone.one.service.HotspotManagerService
import dev.rxzone.one.hotspot.VpnHotspotSharingManager
import dev.rxzone.one.handler.MmkvManager
import dev.rxzone.one.hotspot.HotspotProviderSnapshot
import dev.rxzone.one.hotspot.HotspotProviderState
import dev.rxzone.one.hotspot.HotspotRuntimeCapabilities
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import dev.rxzone.one.ui.mobile.base.HelperBaseComponentActivity
import dev.rxzone.one.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor

class VpnHotspotSharingActivity : HelperBaseComponentActivity() {

    private companion object {
        const val WIFI_AP_STATE_DISABLED = 11
    }

    private val systemHotspotProvider = SystemHotspotProvider()
    private var sharingActive by mutableStateOf(false)
    private var sharingBackendReady by mutableStateOf(false)
    private var sharingBusy by mutableStateOf(false)
    private var hotspotIp by mutableStateOf<String?>(null)
    private var systemHotspotEnabled by mutableStateOf(false)
    private var systemHotspotStateKnown by mutableStateOf(false)
    private var wifiDirectSnapshot by mutableStateOf(HotspotProviderSnapshot(HotspotProviderState.STOPPED))
    private var selectedProviderMode by mutableStateOf(VpnHotspotSharingManager.providerMode())
    private var pendingProviderMode: String? = null
    private var statusMessage by mutableStateOf("")
    private var hotspotCardExpanded = false
    private var hotspotPollJob: Job? = null
    private var hotspotRefreshJob: Job? = null
    private var systemHotspotStopConfirmed = false

    private val hotspotStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.getIntExtra("wifi_state", -1)) {
                WIFI_AP_STATE_DISABLED -> {
                    systemHotspotStateKnown = true
                    systemHotspotEnabled = false
                    systemHotspotStopConfirmed = true
                }
                10, 12, 13 -> {
                    systemHotspotStateKnown = true
                    systemHotspotEnabled = true
                }
            }
            scheduleHotspotRefresh()
        }
    }

    private val serviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_STATE_HOTSPOT_IP_CHANGED -> {
                    hotspotIp = intent.getStringExtra("content")?.takeIf { it.isNotBlank() }
                    sharingActive = hotspotIp != null &&
                        VpnHotspotSharingManager.providerMode() == VpnHotspotSharingManager.MODE_SYSTEM &&
                        VpnHotspotSharingManager.isEnabled()
                    sharingBackendReady = intent.getBooleanExtra("backendReady", false)
                    statusMessage = if (sharingActive && !sharingBackendReady) {
                        getString(R.string.hotspot_sharing_waiting_for_vpn)
                    } else ""
                }
                AppConfig.MSG_STATE_WIFI_DIRECT_STATUS -> {
                    val snapshot = intent.getSerializableExtra("content") as? HotspotProviderSnapshot
                    if (snapshot != null) {
                        wifiDirectSnapshot = snapshot
                        val isWifiDirectMode =
                            VpnHotspotSharingManager.providerMode() == VpnHotspotSharingManager.MODE_WIFI_DIRECT
                        if (isWifiDirectMode) {
                            sharingActive = snapshot.state == HotspotProviderState.ACTIVE &&
                                snapshot.ipv4Address != null
                            sharingBusy = snapshot.state == HotspotProviderState.STARTING
                            statusMessage = if (
                                snapshot.state == HotspotProviderState.ACTIVE && !snapshot.backendReady
                            ) getString(R.string.hotspot_sharing_waiting_for_vpn) else ""
                        }
                        if (snapshot.state == HotspotProviderState.STOPPED && pendingProviderMode != null) {
                            selectedProviderMode = pendingProviderMode!!
                            VpnHotspotSharingManager.saveProviderMode(pendingProviderMode!!)
                            if (pendingProviderMode == VpnHotspotSharingManager.MODE_WIFI_DIRECT) hotspotIp = null
                            pendingProviderMode = null
                        }
                        if (snapshot.state == HotspotProviderState.FAILED && isWifiDirectMode) {
                            pendingProviderMode = null
                            sharingActive = false
                            sharingBusy = false
                            statusMessage = snapshot.failureMessage ?: wifiDirectFailureMessage(snapshot.failureReason)
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this, serviceReceiver,
            IntentFilter(AppConfig.BROADCAST_ACTION_ACTIVITY),
            Utils.receiverFlags()
        )
        val hotspotFilter = IntentFilter().apply {
            addAction("android.net.wifi.WIFI_AP_STATE_CHANGED")
            addAction("android.net.conn.TETHER_STATE_CHANGED")
        }
        ContextCompat.registerReceiver(
            this, hotspotStateReceiver, hotspotFilter, Utils.receiverFlags()
        )
        startHotspotPolling()
        MessageHelper.sendMsg2Service(this, AppConfig.MSG_REGISTER_CLIENT, "")
        sharingActive = false
        if (VpnHotspotSharingManager.isEnabled()) {
            if (VpnHotspotSharingManager.providerMode() == VpnHotspotSharingManager.MODE_SYSTEM) {
                HotspotManagerService.reconfigure(this)
            } else {
                HotspotManagerService.publishWifiDirectStatus(this)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        scheduleHotspotRefresh()
    }

    override fun onStop() {
        hotspotPollJob?.cancel()
        hotspotRefreshJob?.cancel()
        runCatching { unregisterReceiver(hotspotStateReceiver) }
        MessageHelper.sendMsg2Service(this, AppConfig.MSG_UNREGISTER_CLIENT, "")
        runCatching { unregisterReceiver(serviceReceiver) }
        super.onStop()
    }

    private suspend fun refreshHotspotState() {
        if (selectedProviderMode == VpnHotspotSharingManager.MODE_WIFI_DIRECT) return
        val state = withContext(Dispatchers.IO) { readSystemHotspotState() }
        if (state != null) {
            systemHotspotStateKnown = true
            systemHotspotEnabled = state
        }
        val detectedIp = withContext(Dispatchers.IO) {
            systemHotspotProvider.ipv4Address
        }
        hotspotIp = detectedIp
        if (state == null && detectedIp != null) {
            systemHotspotStateKnown = true
            systemHotspotEnabled = true
        }
    }

    private fun scheduleHotspotRefresh(apDisabled: Boolean = false) {
        hotspotRefreshJob?.cancel()
        hotspotRefreshJob = lifecycleScope.launch {
            repeat(9) { attempt ->
                refreshHotspotState()
                if (apDisabled) {
                    hotspotIp = null
                    return@launch
                }
                if (hotspotIp != null) return@launch
                if (attempt < 8) delay(300)
            }
        }
    }

    private fun startHotspotPolling() {
        if (hotspotPollJob?.isActive == true) return
        hotspotPollJob = lifecycleScope.launch {
            while (isActive) {
                refreshHotspotState()
                delay(if (hotspotCardExpanded) 500 else 1500)
            }
        }
    }

    private fun onHotspotCardExpandedChanged(expanded: Boolean) {
        hotspotCardExpanded = expanded
    }

    private fun openWifiSettingsPanel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { startActivity(Intent(Settings.Panel.ACTION_WIFI)) }
        }
    }

    private fun openHotspotSettings() {
        val tetherIntent = Intent("android.settings.TETHER_SETTINGS")
        val wifiIntent = Intent(Settings.ACTION_WIRELESS_SETTINGS)
        runCatching {
            if (tetherIntent.resolveActivity(packageManager) != null) startActivity(tetherIntent)
            else startActivity(wifiIntent)
        }.onFailure { runCatching { startActivity(wifiIntent) } }
    }

    private fun handleSystemHotspotToggle(enabled: Boolean) {
        if (Build.VERSION.SDK_INT >= 36) {
            statusMessage = "Android requires privileged access for direct hotspot control. Use Android Hotspot Settings."
            openHotspotSettings()
            return
        }
        if (!Settings.System.canWrite(this)) {
            statusMessage = "Allow RXZone to modify system settings to try direct hotspot control."
            openModifySystemSettings()
            return
        }

        statusMessage = if (enabled) "Turning on System Hotspot…" else "Turning off System Hotspot…"
        systemHotspotStopConfirmed = false
        if (!requestSystemHotspotToggle(enabled)) {
            statusMessage = "Direct hotspot control is unavailable on this device. Use Android Hotspot Settings."
            openHotspotSettings()
            return
        }

        hotspotRefreshJob?.cancel()
        hotspotRefreshJob = lifecycleScope.launch {
            repeat(20) {
                delay(250)
                val actualState = withContext(Dispatchers.IO) { readSystemHotspotState() }
                if (actualState == enabled || (actualState == null && systemHotspotStateKnown && systemHotspotEnabled == enabled)) {
                    systemHotspotEnabled = enabled
                    if (!enabled) hotspotIp = null
                    statusMessage = if (enabled) "System Hotspot turned on." else "System Hotspot turned off."
                    return@launch
                }
            }
            statusMessage = "Android did not confirm the requested hotspot state. Use Android Hotspot Settings."
            openHotspotSettings()
            scheduleHotspotRefresh()
        }
    }

    private fun openModifySystemSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_WRITE_SETTINGS,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(intent) }
            .onFailure { openHotspotSettings() }
    }

    private fun readSystemHotspotState(): Boolean? = runCatching {
        val manager = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        val method = manager.javaClass.getDeclaredMethod("getWifiApState")
        method.isAccessible = true
        when (method.invoke(manager) as Int) {
            WIFI_AP_STATE_DISABLED -> false
            10, 12, 13 -> true
            else -> null
        }
    }.getOrNull()

    private fun requestSystemHotspotToggle(enabled: Boolean): Boolean = runCatching {
        val manager = getSystemService("tethering")
            ?: throw IllegalStateException("Tethering service unavailable")

        if (!enabled) {
            val legacyStop = manager.javaClass.methods.firstOrNull {
                it.name == "stopTethering" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            if (legacyStop != null) {
                legacyStop.invoke(manager, 0)
            } else {
                val requestClass = Class.forName("android.net.TetheringManager\$TetheringRequest")
                val builderClass = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
                val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(0)
                val request = builderClass.getMethod("build").invoke(builder)
                val callbackClass = Class.forName("android.net.TetheringManager\$StopTetheringCallback")
                val callback = Proxy.newProxyInstance(
                    callbackClass.classLoader,
                    arrayOf(callbackClass)
                ) { _, method, _ ->
                    when (method.name) {
                        "toString" -> "RXZoneStopTetheringCallback"
                        "hashCode" -> System.identityHashCode(this)
                        "equals" -> false
                        else -> null
                    }
                }
                val stopMethod = manager.javaClass.methods.firstOrNull {
                    it.name == "stopTethering" &&
                        it.parameterTypes.size == 3 &&
                        it.parameterTypes[0].name == requestClass.name &&
                        it.parameterTypes[2].name == callbackClass.name
                } ?: throw NoSuchMethodException("TetheringManager.stopTethering")
                stopMethod.invoke(manager, request, Executor { command -> command.run() }, callback)
            }
        } else {
            val requestClass = Class.forName("android.net.TetheringManager\$TetheringRequest")
            val builderClass = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
            val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(0)
            val request = builderClass.getMethod("build").invoke(builder)
            val callbackClass = Class.forName("android.net.TetheringManager\$StartTetheringCallback")
            val callback = Proxy.newProxyInstance(
                callbackClass.classLoader,
                arrayOf(callbackClass)
            ) { _, method, _ ->
                when (method.name) {
                    "toString" -> "RXZoneStartTetheringCallback"
                    "hashCode" -> System.identityHashCode(this)
                    "equals" -> false
                    else -> null
                }
            }
            val startMethod = manager.javaClass.methods.firstOrNull {
                it.name == "startTethering" &&
                    it.parameterTypes.size == 3 &&
                    it.parameterTypes[0].name == requestClass.name &&
                    it.parameterTypes[2].name == callbackClass.name
            } ?: throw NoSuchMethodException("TetheringManager.startTethering")
            startMethod.invoke(manager, request, Executor { command -> command.run() }, callback)
        }
    }.isSuccess


    @Composable
    override fun ScreenContent() {
        VpnHotspotSharingScreen(
            sharingActive = sharingActive,
            sharingBackendReady = sharingBackendReady,
            sharingBusy = sharingBusy,
            hotspotIp = hotspotIp,
            systemHotspotEnabled = systemHotspotEnabled,
            statusMessage = statusMessage,
            selectedProviderMode = selectedProviderMode,
            wifiDirectSnapshot = wifiDirectSnapshot,
            wifiDirectSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_DIRECT),
            onBack = { finish() },
            onCopy = { Utils.setClipboard(this, it) },
            onSystemHotspotToggle = ::handleSystemHotspotToggle,
            onOpenWifiSettingsPanel = ::openWifiSettingsPanel,
            onCardExpandedChanged = ::onHotspotCardExpandedChanged,
            onSavePorts = ::savePorts,
            onStartSharing = ::startSharing,
            onStopSharing = ::stopSharing,
            onSelectProviderMode = ::selectProviderMode,
            onStartWifiDirect = ::startWifiDirectSharing,
            onStopWifiDirect = ::stopWifiDirectSharing,
            onSaveWifiDirectCredentials = ::saveWifiDirectCredentials
        )
    }

    private fun savePorts(httpPort: Int, socksPort: Int, onComplete: (Boolean, String?) -> Unit) {
        val validation = VpnHotspotSharingManager.validatePorts(httpPort, socksPort)
        if (validation != null) {
            onComplete(false, validation)
            return
        }
        val oldHttp = VpnHotspotSharingManager.httpPort()
        val oldSocks = VpnHotspotSharingManager.socksPort()
        val ip = if (selectedProviderMode == VpnHotspotSharingManager.MODE_WIFI_DIRECT) {
            wifiDirectSnapshot.ipv4Address
        } else hotspotIp
        if (ip != null) {
            val ignoredPorts = buildSet {
                if (sharingActive && httpPort == oldHttp) add(oldHttp)
                if (sharingActive && socksPort == oldSocks) add(oldSocks)
            }
            val collision = VpnHotspotSharingManager.validateBindings(
                ip, httpPort, socksPort, ignoredPorts
            )
            if (collision != null) {
                onComplete(false, collision)
                return
            }
        }
        VpnHotspotSharingManager.savePorts(httpPort, socksPort)
        if (!sharingActive || (oldHttp == httpPort && oldSocks == socksPort)) {
            onComplete(true, getString(R.string.hotspot_ports_saved))
            return
        }
        sharingBusy = true
        HotspotManagerService.reconfigure(this)
        sharingBusy = false
        onComplete(true, "Port settings saved; listener rebind requested.")
    }

    private fun selectProviderMode(mode: String) {
        if (mode == selectedProviderMode || sharingBusy) return
        val currentProviderActive = sharingActive || (
            selectedProviderMode == VpnHotspotSharingManager.MODE_WIFI_DIRECT &&
                wifiDirectSnapshot.state != HotspotProviderState.STOPPED
        )
        if (!currentProviderActive) {
            selectedProviderMode = mode
            VpnHotspotSharingManager.saveProviderMode(mode)
            if (mode == VpnHotspotSharingManager.MODE_WIFI_DIRECT) hotspotIp = null
            statusMessage = ""
            return
        }
        sharingBusy = true
        if (selectedProviderMode == VpnHotspotSharingManager.MODE_WIFI_DIRECT) {
            pendingProviderMode = mode
            HotspotManagerService.stopWifiDirect(this)
        } else {
            VpnHotspotSharingManager.disable()
            HotspotManagerService.reconfigure(this)
            sharingActive = false
            sharingBusy = false
            selectedProviderMode = mode
            VpnHotspotSharingManager.saveProviderMode(mode)
            if (mode == VpnHotspotSharingManager.MODE_WIFI_DIRECT) hotspotIp = null
            statusMessage = ""
        }
    }

    private fun saveWifiDirectCredentials(ssid: String, passphrase: String): String? =
        VpnHotspotSharingManager.saveWifiDirectCredentials(ssid, passphrase)

    private fun startWifiDirectSharing(httpPort: Int, socksPort: Int) {
        statusMessage = ""
        val portError = VpnHotspotSharingManager.validatePorts(httpPort, socksPort)
        if (portError != null) {
            statusMessage = portError
            return
        }
        val start = {
            VpnHotspotSharingManager.savePorts(httpPort, socksPort)
            VpnHotspotSharingManager.saveProviderMode(VpnHotspotSharingManager.MODE_WIFI_DIRECT)
            selectedProviderMode = VpnHotspotSharingManager.MODE_WIFI_DIRECT
            sharingBusy = true
            HotspotManagerService.startWifiDirect(this)
        }
        val startAfterPermissions = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
                checkAndRequestPermission(
                    PermissionType.ACCESS_LOCAL_NETWORK,
                    start,
                    { permanentlyDenied -> fallbackToSystemHotspot("Local network", permanentlyDenied) }
                )
            } else {
                start()
            }
        }
        checkAndRequestPermission(
            PermissionType.WIFI_DIRECT,
            startAfterPermissions,
            { permanentlyDenied ->
                val permissionLabel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    "Nearby Wi-Fi devices"
                } else {
                    "Location"
                }
                fallbackToSystemHotspot(permissionLabel, permanentlyDenied)
            }
        )
    }

    private fun fallbackToSystemHotspot(permissionLabel: String, permanentlyDenied: Boolean) {
        selectedProviderMode = VpnHotspotSharingManager.MODE_SYSTEM
        VpnHotspotSharingManager.saveProviderMode(VpnHotspotSharingManager.MODE_SYSTEM)
        statusMessage = "$permissionLabel permission denied. Switched to System Hotspot."
        if (permanentlyDenied) {
            android.app.AlertDialog.Builder(this)
                .setMessage("Allow $permissionLabel permission in app settings to use App-managed Hotspot.")
                .setPositiveButton("Settings") { _, _ ->
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null)))
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun stopWifiDirectSharing() {
        sharingBusy = true
        HotspotManagerService.stopWifiDirect(this)
    }

    private fun startSharing(httpPort: Int, socksPort: Int) {
        statusMessage = ""
        val enable = {
            val ip = systemHotspotProvider.ipv4Address
            if (ip == null) {
                hotspotIp = null
                statusMessage = getString(R.string.hotspot_enable_wifi_hotspot)
            } else {
                val bindError = VpnHotspotSharingManager.validateBindings(ip, httpPort, socksPort)
                if (bindError != null) {
                    statusMessage = bindError
                } else {
                    sharingBusy = true
                    try {
                        VpnHotspotSharingManager.enable(ip, httpPort, socksPort)
                        HotspotManagerService.reconfigure(this)
                        sharingBusy = false
                        sharingActive = true
                        hotspotIp = ip
                        statusMessage = getString(R.string.hotspot_sharing_waiting_for_vpn)
                    } catch (error: Exception) {
                        sharingBusy = false
                        statusMessage = error.message ?: getString(R.string.hotspot_sharing_start_failed)
                    }
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            checkAndRequestPermission(PermissionType.ACCESS_LOCAL_NETWORK, enable)
        } else enable()
    }

    private fun stopSharing() {
        statusMessage = ""
        sharingBusy = true
        VpnHotspotSharingManager.disable()
        HotspotManagerService.reconfigure(this)
        sharingActive = false
        sharingBackendReady = false
        sharingBusy = false
        statusMessage = getString(R.string.hotspot_sharing_stopped)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VpnHotspotSharingScreen(
    sharingActive: Boolean,
    sharingBackendReady: Boolean,
    sharingBusy: Boolean,
    hotspotIp: String?,
    systemHotspotEnabled: Boolean,
    statusMessage: String,
    selectedProviderMode: String,
    wifiDirectSnapshot: HotspotProviderSnapshot,
    wifiDirectSupported: Boolean,
    onBack: () -> Unit,
    onCopy: (String) -> Unit,
    onSystemHotspotToggle: (Boolean) -> Unit,
    onOpenWifiSettingsPanel: () -> Unit,
    onCardExpandedChanged: (Boolean) -> Unit,
    onSavePorts: (Int, Int, (Boolean, String?) -> Unit) -> Unit,
    onStartSharing: (Int, Int) -> Unit,
    onStopSharing: () -> Unit,
    onSelectProviderMode: (String) -> Unit,
    onStartWifiDirect: (Int, Int) -> Unit,
    onStopWifiDirect: () -> Unit,
    onSaveWifiDirectCredentials: (String, String) -> String?
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var httpPort by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.httpPort().toString()) }
    var socksPort by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.socksPort().toString()) }
    var saveMessage by rememberSaveable { mutableStateOf("") }
    var saveError by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val runtimeCapabilities = remember(context) { HotspotRuntimeCapabilities.read(context) }
    val httpValue = httpPort.toIntOrNull()
    val socksValue = socksPort.toIntOrNull()
    val portError = when {
        httpValue == null || socksValue == null -> context.getString(R.string.hotspot_invalid_ports)
        else -> VpnHotspotSharingManager.validatePorts(httpValue, socksValue)
    }
    val wifiEnabled = hotspotIp != null
    val systemSharingActive = sharingActive && selectedProviderMode == VpnHotspotSharingManager.MODE_SYSTEM
    val systemSharingStatus = when {
        !systemSharingActive -> context.getString(R.string.hotspot_sharing_stopped_status)
        !sharingBackendReady -> context.getString(R.string.hotspot_sharing_waiting_for_vpn)
        else -> context.getString(R.string.hotspot_sharing_running_status)
    }
    val showCoreLanWarning = sharingActive &&
        MmkvManager.decodeSettingsBool(AppConfig.PREF_PROXY_SHARING) == true

    LaunchedEffect(expanded) {
        onCardExpandedChanged(expanded)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(context.getString(R.string.title_vpn_hotspot_sharing)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = context.getString(R.string.action_back))
                    }
                },
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding)
                .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp).animateContentSize(),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = selectedProviderMode == VpnHotspotSharingManager.MODE_SYSTEM,
                            onClick = { onSelectProviderMode(VpnHotspotSharingManager.MODE_SYSTEM) }
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text("System Hotspot", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                systemSharingStatus,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (systemSharingActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Icon(
                            painter = painterResource(R.drawable.ic_expand_more_24dp),
                            contentDescription = context.getString(if (expanded) R.string.hotspot_hide_settings else R.string.hotspot_show_settings),
                            tint = if (expanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(32.dp).rotate(if (expanded) 180f else 0f)
                        )
                    }
                    if (expanded) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Wi-Fi Hotspot", style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    if (wifiEnabled) "Hotspot detected" else "Open Android hotspot settings",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(checked = systemHotspotEnabled, onCheckedChange = onSystemHotspotToggle)
                        }
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Hotspot IP Address", style = MaterialTheme.typography.labelMedium)
                                    Text(hotspotIp ?: "Waiting for hotspot…", style = MaterialTheme.typography.bodyLarge)
                                }
                                IconButton(enabled = hotspotIp != null, onClick = { hotspotIp?.let(onCopy) }) {
                                    Icon(painterResource(R.drawable.ic_content_copy_24dp), contentDescription = "Copy hotspot IP")
                                }
                            }
                        }
                        Text("Proxy Configuration", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Column(modifier = Modifier.weight(1f)) {
                                OutlinedTextField(
                                    value = httpPort,
                                    onValueChange = { httpPort = it.filter(Char::isDigit).take(5); saveMessage = "" },
                                    modifier = Modifier.fillMaxWidth(),
                                    enabled = !sharingBusy,
                                    singleLine = true,
                                    label = { Text("HTTP port") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                                )
                                Text("HTTP proxy", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                OutlinedTextField(
                                    value = socksPort,
                                    onValueChange = { socksPort = it.filter(Char::isDigit).take(5); saveMessage = "" },
                                    modifier = Modifier.fillMaxWidth(),
                                    enabled = !sharingBusy,
                                    singleLine = true,
                                    label = { Text("SOCKS5 port") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                                )
                                Text("SOCKS5 proxy", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (portError != null) {
                            Text(portError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !sharingBusy && portError == null,
                            onClick = {
                                onSavePorts(httpValue!!, socksValue!!) { success, message ->
                                    saveMessage = message.orEmpty()
                                    saveError = !success
                                    if (success) {
                                        httpPort = VpnHotspotSharingManager.httpPort().toString()
                                        socksPort = VpnHotspotSharingManager.socksPort().toString()
                                    }
                                }
                            }
                        ) { Text("Save") }
                        if (saveMessage.isNotBlank()) {
                            Text(
                                saveMessage,
                                color = if (saveError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Text("Proxy sharing", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                            Text(
                                systemSharingStatus,
                                color = if (systemSharingActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = selectedProviderMode == VpnHotspotSharingManager.MODE_SYSTEM && !sharingBusy && (systemSharingActive || wifiEnabled && portError == null),
                            onClick = {
                                if (systemSharingActive) onStopSharing()
                                else onStartSharing(httpValue!!, socksValue!!)
                            }
                        ) {
                            Text(
                                when {
                                    sharingBusy -> context.getString(R.string.hotspot_sharing_busy)
                                    systemSharingActive -> context.getString(R.string.hotspot_stop_sharing)
                                    else -> context.getString(R.string.hotspot_start_sharing)
                                }
                            )
                        }
                        if (statusMessage.isNotBlank()) {
                            Text(statusMessage, color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.bodySmall)
                        }
                        if (showCoreLanWarning) {
                            Text(
                                "Core LAN access is turned off while hotspot sharing is on. The tunnel will restart briefly.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        androidx.compose.material3.HorizontalDivider()
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(context.getString(R.string.hotspot_guide_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(context.getString(R.string.hotspot_guide_step_1), style = MaterialTheme.typography.bodySmall)
                            Text(context.getString(R.string.hotspot_guide_step_2), style = MaterialTheme.typography.bodySmall)
                            Text(context.getString(R.string.hotspot_guide_step_3), style = MaterialTheme.typography.bodySmall)
                            Text(context.getString(R.string.hotspot_guide_step_4), style = MaterialTheme.typography.bodySmall)
                            Text(context.getString(R.string.hotspot_guide_step_5), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }

            val initialHttpCredentials = remember {
                runCatching { VpnHotspotSharingManager.httpCredentials() }
            }
            val initialSocksCredentials = remember {
                runCatching { VpnHotspotSharingManager.socksCredentials() }
            }
            var httpUsername by rememberSaveable {
                mutableStateOf(initialHttpCredentials.getOrNull()?.username.orEmpty())
            }
            var httpPassword by remember {
                mutableStateOf(initialHttpCredentials.getOrNull()?.password.orEmpty())
            }
            var socksUsername by rememberSaveable {
                mutableStateOf(initialSocksCredentials.getOrNull()?.username.orEmpty())
            }
            var socksPassword by remember {
                mutableStateOf(initialSocksCredentials.getOrNull()?.password.orEmpty())
            }
            var httpPasswordVisible by rememberSaveable { mutableStateOf(false) }
            var socksPasswordVisible by rememberSaveable { mutableStateOf(false) }
            var httpCredentialMessage by rememberSaveable {
                mutableStateOf(initialHttpCredentials.exceptionOrNull()?.message.orEmpty())
            }
            var socksCredentialMessage by rememberSaveable {
                mutableStateOf(initialSocksCredentials.exceptionOrNull()?.message.orEmpty())
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Proxy Authentication", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Optional client credentials. Leave both fields blank to disable authentication. HTTP and SOCKS5 use separate credentials.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text("HTTP Basic", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = httpUsername,
                        onValueChange = { httpUsername = it; httpCredentialMessage = "" },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("HTTP username") }
                    )
                    OutlinedTextField(
                        value = httpPassword,
                        onValueChange = { httpPassword = it; httpCredentialMessage = "" },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("HTTP password") },
                        visualTransformation = if (httpPasswordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton(onClick = { httpPasswordVisible = !httpPasswordVisible }) {
                                Text(if (httpPasswordVisible) "Hide" else "Show")
                            }
                        }
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                val result = runCatching {
                                    VpnHotspotSharingManager.saveHttpCredentials(httpUsername, httpPassword)
                                }
                                httpCredentialMessage = result.getOrNull()
                                    ?: result.exceptionOrNull()?.message
                                    ?: if (httpUsername.isBlank()) "HTTP authentication disabled." else "HTTP credentials saved."
                                if (result.isSuccess && result.getOrNull() == null && sharingActive) {
                                    HotspotManagerService.reconfigure(context)
                                }
                            }
                        ) { Text("Save HTTP") }
                        TextButton(onClick = {
                            val result = runCatching { VpnHotspotSharingManager.clearHttpCredentials() }
                            if (result.isSuccess) {
                                httpUsername = ""
                                httpPassword = ""
                                httpCredentialMessage = "HTTP credentials cleared."
                                if (sharingActive) HotspotManagerService.reconfigure(context)
                            } else {
                                httpCredentialMessage = result.exceptionOrNull()?.message.orEmpty()
                            }
                        }) { Text("Clear") }
                    }
                    if (httpCredentialMessage.isNotBlank()) {
                        Text(httpCredentialMessage, style = MaterialTheme.typography.bodySmall, color = if (initialHttpCredentials.isFailure) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    androidx.compose.material3.HorizontalDivider()
                    Text("SOCKS5 Username/Password", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = socksUsername,
                        onValueChange = { socksUsername = it; socksCredentialMessage = "" },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("SOCKS5 username") }
                    )
                    OutlinedTextField(
                        value = socksPassword,
                        onValueChange = { socksPassword = it; socksCredentialMessage = "" },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("SOCKS5 password") },
                        visualTransformation = if (socksPasswordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton(onClick = { socksPasswordVisible = !socksPasswordVisible }) {
                                Text(if (socksPasswordVisible) "Hide" else "Show")
                            }
                        }
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                val result = runCatching {
                                    VpnHotspotSharingManager.saveSocksCredentials(socksUsername, socksPassword)
                                }
                                socksCredentialMessage = result.getOrNull()
                                    ?: result.exceptionOrNull()?.message
                                    ?: if (socksUsername.isBlank()) "SOCKS5 authentication disabled." else "SOCKS5 credentials saved."
                                if (result.isSuccess && result.getOrNull() == null && sharingActive) {
                                    HotspotManagerService.reconfigure(context)
                                }
                            }
                        ) { Text("Save SOCKS5") }
                        TextButton(onClick = {
                            val result = runCatching { VpnHotspotSharingManager.clearSocksCredentials() }
                            if (result.isSuccess) {
                                socksUsername = ""
                                socksPassword = ""
                                socksCredentialMessage = "SOCKS5 credentials cleared."
                                if (sharingActive) HotspotManagerService.reconfigure(context)
                            } else {
                                socksCredentialMessage = result.exceptionOrNull()?.message.orEmpty()
                            }
                        }) { Text("Clear") }
                    }
                    if (socksCredentialMessage.isNotBlank()) {
                        Text(socksCredentialMessage, style = MaterialTheme.typography.bodySmall, color = if (initialSocksCredentials.isFailure) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            var wifiDirectExpanded by rememberSaveable { mutableStateOf(false) }
            var selectedWifiDirectBand by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.wifiDirectBand()) }
            var wifiDirectSsid by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.wifiDirectSsid()) }
            var wifiDirectSaveMessage by rememberSaveable { mutableStateOf("") }
            var wifiDirectPassphrase by remember { mutableStateOf("") }
            var wifiDirectPassphraseVisible by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                runCatching { VpnHotspotSharingManager.wifiDirectPassphrase() }
                    .onSuccess { wifiDirectPassphrase = it }
                    .onFailure {
                        wifiDirectSaveMessage = it.message
                            ?: "Stored Wi-Fi Direct passphrase is unavailable."
                    }
            }
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp).animateContentSize(),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { wifiDirectExpanded = !wifiDirectExpanded },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = selectedProviderMode == VpnHotspotSharingManager.MODE_WIFI_DIRECT,
                            enabled = wifiDirectSupported,
                            onClick = { onSelectProviderMode(VpnHotspotSharingManager.MODE_WIFI_DIRECT) }
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text("App-managed Hotspot", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text("Experimental", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                            Text(runtimeCapabilities.summary, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                when (wifiDirectSnapshot.state) {
                                    HotspotProviderState.ACTIVE -> "Wi-Fi Direct group active"
                                    HotspotProviderState.STARTING -> "Starting Wi-Fi Direct group…"
                                    HotspotProviderState.FAILED -> "Wi-Fi Direct unavailable or failed"
                                    else -> if (wifiDirectSupported) "Stopped" else "Not supported on this device"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (wifiDirectSnapshot.state == HotspotProviderState.ACTIVE)
                                    MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Icon(
                            painter = painterResource(R.drawable.ic_expand_more_24dp),
                            contentDescription = if (wifiDirectExpanded) "Hide app-managed hotspot settings" else "Show app-managed hotspot settings",
                            tint = if (wifiDirectExpanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(32.dp).rotate(if (wifiDirectExpanded) 180f else 0f)
                        )
                    }
                    if (wifiDirectExpanded) {
                        if (!wifiDirectSupported) {
                            Text("This device does not report Wi-Fi Direct support.", color = MaterialTheme.colorScheme.error)
                        } else {
                            Text(
                                "Internet speed may drop while this phone is connected to Wi-Fi. Works best with mobile data. If it is slow, use System Hotspot.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text("Wi-Fi band", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "2.4 GHz is the default for wider device compatibility. Select 5 GHz only when all client devices support it.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f).clickable(enabled = !sharingBusy && wifiDirectSnapshot.state != HotspotProviderState.ACTIVE) {
                                        selectedWifiDirectBand = VpnHotspotSharingManager.WIFI_DIRECT_BAND_24GHZ
                                        VpnHotspotSharingManager.saveWifiDirectBand(selectedWifiDirectBand)
                                    },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(
                                        selected = selectedWifiDirectBand == VpnHotspotSharingManager.WIFI_DIRECT_BAND_24GHZ,
                                        enabled = !sharingBusy && wifiDirectSnapshot.state != HotspotProviderState.ACTIVE,
                                        onClick = {
                                            selectedWifiDirectBand = VpnHotspotSharingManager.WIFI_DIRECT_BAND_24GHZ
                                            VpnHotspotSharingManager.saveWifiDirectBand(selectedWifiDirectBand)
                                        }
                                    )
                                    Text("2.4 GHz")
                                }
                                Row(
                                    modifier = Modifier.weight(1f).clickable(
                                        enabled = runtimeCapabilities.band5GhzSupported &&
                                            !sharingBusy && wifiDirectSnapshot.state != HotspotProviderState.ACTIVE
                                    ) {
                                        selectedWifiDirectBand = VpnHotspotSharingManager.WIFI_DIRECT_BAND_5GHZ
                                        VpnHotspotSharingManager.saveWifiDirectBand(selectedWifiDirectBand)
                                    },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(
                                        selected = selectedWifiDirectBand == VpnHotspotSharingManager.WIFI_DIRECT_BAND_5GHZ,
                                        enabled = runtimeCapabilities.band5GhzSupported &&
                                            !sharingBusy && wifiDirectSnapshot.state != HotspotProviderState.ACTIVE,
                                        onClick = {
                                            selectedWifiDirectBand = VpnHotspotSharingManager.WIFI_DIRECT_BAND_5GHZ
                                            VpnHotspotSharingManager.saveWifiDirectBand(selectedWifiDirectBand)
                                        }
                                    )
                                    Text(
                                        if (runtimeCapabilities.band5GhzSupported) "5 GHz" else "5 GHz (unsupported)",
                                        color = if (runtimeCapabilities.band5GhzSupported) MaterialTheme.colorScheme.onSurface
                                            else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            OutlinedTextField(
                                value = wifiDirectSsid,
                                onValueChange = { wifiDirectSsid = it.take(32); wifiDirectSaveMessage = "" },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !sharingBusy && wifiDirectSnapshot.state != HotspotProviderState.ACTIVE,
                                singleLine = true,
                                label = { Text("Wi-Fi name (SSID)") }
                            )
                            OutlinedTextField(
                                value = wifiDirectPassphrase,
                                onValueChange = { wifiDirectPassphrase = it.take(63); wifiDirectSaveMessage = "" },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !sharingBusy && wifiDirectSnapshot.state != HotspotProviderState.ACTIVE,
                                singleLine = true,
                                label = { Text("Password") },
                                visualTransformation = if (wifiDirectPassphraseVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    TextButton(onClick = { wifiDirectPassphraseVisible = !wifiDirectPassphraseVisible }) {
                                        Text(if (wifiDirectPassphraseVisible) "Hide" else "Show")
                                    }
                                }
                            )
                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !sharingBusy && wifiDirectSnapshot.state != HotspotProviderState.ACTIVE,
                                onClick = {
                                    wifiDirectSaveMessage = onSaveWifiDirectCredentials(
                                        wifiDirectSsid, wifiDirectPassphrase
                                    ) ?: "Wi-Fi Direct credentials saved."
                                }
                            ) { Text("Save Wi-Fi details") }
                            if (wifiDirectSaveMessage.isNotBlank()) {
                                Text(wifiDirectSaveMessage, style = MaterialTheme.typography.bodySmall)
                            }
                            Text("Proxy Configuration", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                OutlinedTextField(
                                    value = httpPort,
                                    onValueChange = { httpPort = it.filter(Char::isDigit).take(5); wifiDirectSaveMessage = "" },
                                    modifier = Modifier.weight(1f),
                                    enabled = !sharingBusy,
                                    singleLine = true,
                                    label = { Text("HTTP port") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                                )
                                OutlinedTextField(
                                    value = socksPort,
                                    onValueChange = { socksPort = it.filter(Char::isDigit).take(5); wifiDirectSaveMessage = "" },
                                    modifier = Modifier.weight(1f),
                                    enabled = !sharingBusy,
                                    singleLine = true,
                                    label = { Text("SOCKS5 port") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                                )
                            }
                            if (portError != null) {
                                Text(portError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            }
                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !sharingBusy && portError == null,
                                onClick = {
                                    onSavePorts(httpValue!!, socksValue!!) { success, message ->
                                        wifiDirectSaveMessage = message.orEmpty()
                                    }
                                }
                            ) { Text("Save proxy ports") }
                            if (wifiDirectSaveMessage.isNotBlank()) {
                                Text(wifiDirectSaveMessage, style = MaterialTheme.typography.bodySmall)
                            }
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("Proxy Host", style = MaterialTheme.typography.labelMedium)
                                    Text(wifiDirectSnapshot.ipv4Address ?: "Waiting for Wi-Fi Direct interface…", style = MaterialTheme.typography.bodyLarge)
                                    Text("Interface: ${wifiDirectSnapshot.interfaceName ?: "—"}", style = MaterialTheme.typography.labelSmall)
                                    val frequency = wifiDirectSnapshot.frequencyMhz
                                    val actualBand = when {
                                        frequency == null -> null
                                        frequency in 2400..2500 -> "2.4 GHz"
                                        frequency in 4900..5900 -> "5 GHz"
                                        frequency in 5925..7125 -> "6 GHz"
                                        else -> null
                                    }
                                    Text(
                                        "Operating band: ${actualBand ?: if (frequency != null) "Unknown" else "—"}" +
                                            (frequency?.let { " ($it MHz)" } ?: ""),
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                    Text("HTTP: ${httpValue ?: "—"}    SOCKS5: ${socksValue ?: "—"}", style = MaterialTheme.typography.bodyMedium)
                                    Text("Connected devices: ${wifiDirectSnapshot.clientCount}", style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                            val qrSsid = wifiDirectSnapshot.ssid ?: wifiDirectSsid
                            val qrPassword = wifiDirectSnapshot.passphrase ?: wifiDirectPassphrase
                            val qrPayload = "WIFI:T:WPA;S:${qrSsid.wifiQrEscape()};P:${qrPassword.wifiQrEscape()};;"
                            val qrBitmap = remember(qrPayload) { createWifiQrBitmap(qrPayload) }
                            if (qrBitmap != null) {
                                Image(
                                    bitmap = qrBitmap.asImageBitmap(),
                                    contentDescription = "Wi-Fi connection QR code",
                                    modifier = Modifier.size(184.dp).align(Alignment.CenterHorizontally)
                                )
                            }
                            Text(
                                "Wi-Fi Direct group names must start with DIRECT-xy. Clients connect to this network, then use the displayed HTTP or SOCKS5 proxy.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                enabled = selectedProviderMode == VpnHotspotSharingManager.MODE_WIFI_DIRECT && !sharingBusy && (
                                    wifiDirectSnapshot.state == HotspotProviderState.ACTIVE ||
                                    portError == null
                                ),
                                onClick = {
                                    if (wifiDirectSnapshot.state == HotspotProviderState.ACTIVE) onStopWifiDirect()
                                    else {
                                        val credentialError = onSaveWifiDirectCredentials(wifiDirectSsid, wifiDirectPassphrase)
                                        if (credentialError != null) wifiDirectSaveMessage = credentialError
                                        else onStartWifiDirect(httpValue!!, socksValue!!)
                                    }
                                }
                            ) {
                                Text(
                                    when {
                                        sharingBusy -> context.getString(R.string.hotspot_sharing_busy)
                                        wifiDirectSnapshot.state == HotspotProviderState.ACTIVE -> context.getString(R.string.hotspot_stop_sharing)
                                        else -> context.getString(R.string.hotspot_start_sharing)
                                    }
                                )
                            }
                            if (showCoreLanWarning && selectedProviderMode == VpnHotspotSharingManager.MODE_WIFI_DIRECT) {
                                Text(
                                    "Core LAN access is turned off while hotspot sharing is on. The tunnel will restart briefly.",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            if (
                                selectedProviderMode == VpnHotspotSharingManager.MODE_WIFI_DIRECT &&
                                wifiDirectSnapshot.state == HotspotProviderState.ACTIVE &&
                                !wifiDirectSnapshot.backendReady
                            ) {
                                Text(
                                    context.getString(R.string.hotspot_sharing_waiting_for_vpn),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            if (selectedProviderMode == VpnHotspotSharingManager.MODE_WIFI_DIRECT && statusMessage.isNotBlank()) {
                                Text(statusMessage, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            }
                            if (wifiDirectSnapshot.failureReason != null && wifiDirectSnapshot.failureReason != 2 &&
                                statusMessage.isBlank()
                            ) {
                                Text(
                                    wifiDirectFailureMessage(wifiDirectSnapshot.failureReason),
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            if (wifiDirectSnapshot.failureReason == -10) {
                                Button(
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = onOpenWifiSettingsPanel
                                ) { Text("Open Wi-Fi settings") }
                            }
                        }
                    }
                }
            }

        }
    }
}

private fun wifiDirectFailureMessage(reason: Int?): String = when (reason) {
    -1 -> "Wi-Fi Direct requires Android 10 or later."
    -2 -> "Wi-Fi Direct is not supported on this device."
    -3 -> "Wi-Fi Direct channel was lost. Retry the connection."
    -4 -> "Invalid Wi-Fi Direct network name or password."
    -6 -> "Could not open the hotspot proxy ports."
    -8 -> "Hotspot started but no network address was assigned."
    -9 -> "A required permission is missing."
    -10 -> "Turn on Wi-Fi. You do not need to connect to a network."
    2 -> "Wi-Fi Direct is busy. Close other Wi-Fi Direct activity and retry."
    else -> "Wi-Fi Direct could not start. Retry or check device compatibility."
}

private fun String.wifiQrEscape(): String = replace("\\", "\\\\")
    .replace("\"", "\\\"").replace(";", "\\;").replace(":", "\\:").replace(",", "\\,")

private fun createWifiQrBitmap(content: String): Bitmap? = runCatching {
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 360, 360)
    Bitmap.createBitmap(360, 360, Bitmap.Config.ARGB_8888).also { bitmap ->
        for (x in 0 until 360) {
            for (y in 0 until 360) {
                bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
    }
}.getOrNull()
