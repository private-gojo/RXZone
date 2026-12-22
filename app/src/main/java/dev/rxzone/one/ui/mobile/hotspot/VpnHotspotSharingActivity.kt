package dev.rxzone.one.ui.mobile.hotspot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import dev.rxzone.one.AppConfig
import dev.rxzone.one.R
import dev.rxzone.one.enums.PermissionType
import dev.rxzone.one.handler.MmkvManager
import dev.rxzone.one.helper.MessageHelper
import dev.rxzone.one.hotspot.HotspotProviderSnapshot
import dev.rxzone.one.hotspot.HotspotProviderState
import dev.rxzone.one.hotspot.HotspotRuntimeCapabilities
import dev.rxzone.one.hotspot.SystemHotspotProvider
import dev.rxzone.one.hotspot.VpnHotspotSharingManager
import dev.rxzone.one.hotspot.reduceWifiDirectSnapshot
import dev.rxzone.one.service.HotspotManagerService
import dev.rxzone.one.ui.mobile.base.HelperBaseComponentActivity
import dev.rxzone.one.util.Utils
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class VpnHotspotSharingActivity : HelperBaseComponentActivity() {

    private companion object {
        const val WIFI_AP_STATE_DISABLING = 10
        const val WIFI_AP_STATE_DISABLED = 11
        const val WIFI_AP_STATE_ENABLING = 12
        const val WIFI_AP_STATE_ENABLED = 13
    }

    private val systemHotspotProvider = SystemHotspotProvider()
    private var sharingActive by mutableStateOf(false)
    private var sharingBackendReady by mutableStateOf(false)
    private var sharingBusy by mutableStateOf(false)
    private var hotspotIp by mutableStateOf<String?>(null)
    private var systemHotspotEnabled by mutableStateOf(false)
    private var directHotspotToggleAvailable by mutableStateOf(false)
    private var systemHotspotStateKnown by mutableStateOf(false)
    private var systemHotspotPending by mutableStateOf(false)
    private var wifiDirectSnapshot by mutableStateOf(HotspotProviderSnapshot(HotspotProviderState.STOPPED))
    private var selectedProviderMode by mutableStateOf(VpnHotspotSharingManager.providerMode())
    private var pendingProviderMode: String? = null
    private var statusMessage by mutableStateOf("")
    private var hotspotCardExpanded = false
    private var hotspotPollJob: Job? = null
    private var hotspotRefreshJob: Job? = null
    private var hotspotConfirmationJob: Job? = null
    private var systemHotspotStopConfirmed = false

    private val hotspotStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.getIntExtra("wifi_state", -1)) {
                WIFI_AP_STATE_DISABLING, WIFI_AP_STATE_ENABLING -> {
                    systemHotspotStateKnown = true
                    systemHotspotEnabled = false
                    systemHotspotPending = true
                    systemHotspotStopConfirmed = false
                }
                WIFI_AP_STATE_DISABLED -> {
                    systemHotspotStateKnown = true
                    systemHotspotEnabled = false
                    systemHotspotPending = false
                    systemHotspotStopConfirmed = true
                }
                WIFI_AP_STATE_ENABLED -> {
                    systemHotspotStateKnown = true
                    systemHotspotEnabled = true
                    systemHotspotPending = false
                    systemHotspotStopConfirmed = false
                }
                else -> if (intent?.hasExtra("wifi_state") == true) {
                    systemHotspotStateKnown = true
                    systemHotspotEnabled = false
                    systemHotspotPending = false
                    systemHotspotStopConfirmed = false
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
                        val latest = reduceWifiDirectSnapshot(wifiDirectSnapshot, snapshot)
                        wifiDirectSnapshot = latest
                        val isWifiDirectMode =
                            VpnHotspotSharingManager.providerMode() == VpnHotspotSharingManager.MODE_WIFI_DIRECT
                        if (isWifiDirectMode) {
                            when (latest.state) {
                                HotspotProviderState.ACTIVE -> {
                                    sharingActive = latest.ipv4Address != null
                                    sharingBusy = false
                                    statusMessage = ""
                                }
                                HotspotProviderState.STARTING -> {
                                    sharingActive = false
                                    sharingBusy = true
                                    statusMessage = ""
                                }
                                HotspotProviderState.STOPPING -> {
                                    sharingActive = false
                                    sharingBusy = true
                                }
                                HotspotProviderState.FAILED -> {
                                    pendingProviderMode = null
                                    sharingActive = false
                                    sharingBusy = false
                                    statusMessage = latest.failureMessage ?: wifiDirectFailureMessage(this@VpnHotspotSharingActivity, latest.failureReason)
                                }
                                HotspotProviderState.STOPPED -> {
                                    sharingActive = false
                                    sharingBusy = false
                                }
                            }
                        }
                        if (latest.state == HotspotProviderState.STOPPED && pendingProviderMode != null) {
                            val nextMode = pendingProviderMode!!.takeIf {
                                it != VpnHotspotSharingManager.MODE_WIFI_DIRECT || isWifiDirectSupported()
                            } ?: VpnHotspotSharingManager.MODE_SYSTEM
                            selectedProviderMode = nextMode
                            VpnHotspotSharingManager.saveProviderMode(nextMode)
                            if (nextMode == VpnHotspotSharingManager.MODE_WIFI_DIRECT) hotspotIp = null
                            pendingProviderMode = null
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
        directHotspotToggleAvailable = probeDirectHotspotToggle()
        if (!isWifiDirectSupported() && selectedProviderMode == VpnHotspotSharingManager.MODE_WIFI_DIRECT) {
            selectedProviderMode = VpnHotspotSharingManager.MODE_SYSTEM
            VpnHotspotSharingManager.saveProviderMode(VpnHotspotSharingManager.MODE_SYSTEM)
            pendingProviderMode = null
        }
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
        hotspotConfirmationJob?.cancel()
        runCatching { unregisterReceiver(hotspotStateReceiver) }
        MessageHelper.sendMsg2Service(this, AppConfig.MSG_UNREGISTER_CLIENT, "")
        runCatching { unregisterReceiver(serviceReceiver) }
        super.onStop()
    }

    private suspend fun refreshHotspotState() {
        if (selectedProviderMode == VpnHotspotSharingManager.MODE_WIFI_DIRECT) return
        val state = withContext(Dispatchers.IO) { readSystemHotspotState() }
        when (state) {
            WIFI_AP_STATE_ENABLED -> {
                systemHotspotStateKnown = true
                systemHotspotEnabled = true
                systemHotspotPending = false
            }
            WIFI_AP_STATE_DISABLED -> {
                systemHotspotStateKnown = true
                systemHotspotEnabled = false
                systemHotspotPending = false
            }
            WIFI_AP_STATE_DISABLING, WIFI_AP_STATE_ENABLING -> {
                systemHotspotStateKnown = true
                systemHotspotEnabled = false
                systemHotspotPending = true
            }
            else -> if (state != null) {
                systemHotspotStateKnown = true
                systemHotspotEnabled = false
                systemHotspotPending = false
            }
        }
        val detectedIp = withContext(Dispatchers.IO) {
            systemHotspotProvider.ipv4Address
        }
        hotspotIp = detectedIp
        if (state == null && detectedIp != null) {
            systemHotspotStateKnown = true
            systemHotspotEnabled = true
            systemHotspotPending = false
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
        if (!directHotspotToggleAvailable || !probeDirectHotspotToggle()) {
            directHotspotToggleAvailable = false
            statusMessage = getString(R.string.hotspot_direct_control_unavailable)
            openHotspotSettings()
            return
        }
        directHotspotToggleAvailable = true
        if (!Settings.System.canWrite(this)) {
            statusMessage = ""
            openModifySystemSettings()
            return
        }

        statusMessage = ""
        systemHotspotPending = true
        systemHotspotStopConfirmed = false
        if (!requestSystemHotspotToggle(enabled)) {
            systemHotspotPending = false
            statusMessage = getString(R.string.hotspot_direct_control_unavailable)
            openHotspotSettings()
            return
        }

        hotspotConfirmationJob?.cancel()
        hotspotConfirmationJob = lifecycleScope.launch {
            repeat(20) {
                delay(250)
                val actualState = withContext(Dispatchers.IO) { readSystemHotspotState() }
                val confirmed = if (enabled) actualState == WIFI_AP_STATE_ENABLED else actualState == WIFI_AP_STATE_DISABLED
                if (confirmed) {
                    systemHotspotEnabled = enabled
                    systemHotspotPending = false
                    if (!enabled) hotspotIp = null
                    return@launch
                }
            }
            systemHotspotPending = false
            statusMessage = getString(R.string.hotspot_hotspot_state_unconfirmed)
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

    private fun readSystemHotspotState(): Int? = runCatching {
        val manager = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        val method = manager.javaClass.getDeclaredMethod("getWifiApState")
        method.isAccessible = true
        method.invoke(manager) as Int
    }.getOrNull()

    private fun probeDirectHotspotToggle(): Boolean = runCatching {
        val manager = getSystemService("tethering") ?: return@runCatching false
        val requestClass = Class.forName("android.net.TetheringManager\$TetheringRequest")
        val builderClass = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
        builderClass.getConstructor(Int::class.javaPrimitiveType)
        val startCallbackClass = Class.forName("android.net.TetheringManager\$StartTetheringCallback")
        val stopCallbackClass = Class.forName("android.net.TetheringManager\$StopTetheringCallback")
        val methods = manager.javaClass.methods
        fun hasTetheringMethod(name: String, callbackClass: Class<*>): Boolean =
            methods.any {
                it.name == name &&
                    it.parameterTypes.size == 3 &&
                    it.parameterTypes[0].name == requestClass.name &&
                    it.parameterTypes[1] == Executor::class.java &&
                    it.parameterTypes[2].name == callbackClass.name
            }
        hasTetheringMethod("startTethering", startCallbackClass) &&
            hasTetheringMethod("stopTethering", stopCallbackClass)
    }.getOrDefault(false)

    private fun requestSystemHotspotToggle(enabled: Boolean): Boolean {
        if (!probeDirectHotspotToggle()) return false
        return runCatching {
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
    }


    @Composable
    override fun ScreenContent() {
        VpnHotspotSharingScreen(
            sharingActive = sharingActive,
            sharingBackendReady = sharingBackendReady,
            sharingBusy = sharingBusy,
            hotspotIp = hotspotIp,
            systemHotspotEnabled = systemHotspotEnabled,
            directHotspotToggleAvailable = directHotspotToggleAvailable,
            statusMessage = statusMessage,
            selectedProviderMode = selectedProviderMode,
            wifiDirectSnapshot = wifiDirectSnapshot,
            wifiDirectSupported = isWifiDirectSupported(),
            systemHotspotPending = systemHotspotPending,
            onBack = { finish() },
            onCopy = { Utils.setClipboard(this, it) },
            onSystemHotspotToggle = ::handleSystemHotspotToggle,
            onOpenHotspotSettings = ::openHotspotSettings,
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
        onComplete(true, getString(R.string.hotspot_port_settings_saved_rebind_requested))
    }

    private fun isWifiDirectSupported(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            HotspotRuntimeCapabilities.read(this).wifiDirectSupported

    private fun selectProviderMode(mode: String) {
        if (mode == VpnHotspotSharingManager.MODE_WIFI_DIRECT && !isWifiDirectSupported()) return
        if (mode == selectedProviderMode || sharingBusy || sharingActive ||
            wifiDirectSnapshot.state == HotspotProviderState.STARTING ||
            wifiDirectSnapshot.state == HotspotProviderState.STOPPING ||
            wifiDirectSnapshot.state == HotspotProviderState.ACTIVE
        ) return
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

    private fun startWifiDirectSharing(httpPort: Int, socksPort: Int, httpEnabled: Boolean, socksEnabled: Boolean) {
        statusMessage = ""
        val portError = VpnHotspotSharingManager.validatePorts(httpPort, socksPort)
        if (portError != null) {
            statusMessage = portError
            return
        }
        val start: () -> Unit = start@{
            val sessionError = VpnHotspotSharingManager.startSession(httpEnabled, socksEnabled)
            if (sessionError != null) {
                statusMessage = sessionError
                return@start
            }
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
                    { permanentlyDenied -> fallbackToSystemHotspot(getString(R.string.hotspot_permission_local_network), permanentlyDenied) }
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
                    getString(R.string.hotspot_permission_nearby_wifi_devices)
                } else {
                    getString(R.string.hotspot_permission_location)
                }
                fallbackToSystemHotspot(permissionLabel, permanentlyDenied)
            }
        )
    }

    private fun fallbackToSystemHotspot(permissionLabel: String, permanentlyDenied: Boolean) {
        selectedProviderMode = VpnHotspotSharingManager.MODE_SYSTEM
        VpnHotspotSharingManager.saveProviderMode(VpnHotspotSharingManager.MODE_SYSTEM)
        statusMessage = getString(R.string.hotspot_permission_denied_fallback, permissionLabel)
        if (permanentlyDenied) {
            android.app.AlertDialog.Builder(this)
                .setMessage(getString(R.string.hotspot_allow_permission_for_in_app_hotspot, permissionLabel))
                .setPositiveButton(R.string.hotspot_settings) { _, _ ->
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null)))
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun stopWifiDirectSharing() {
        sharingBusy = true
        VpnHotspotSharingManager.disable()
        HotspotManagerService.stopWifiDirect(this)
    }

    private fun startSharing(httpPort: Int, socksPort: Int, httpEnabled: Boolean, socksEnabled: Boolean) {
        statusMessage = ""
        val enable: () -> Unit = enable@{
            val ip = systemHotspotProvider.ipv4Address
            if (ip == null) {
                hotspotIp = null
                statusMessage = getString(R.string.hotspot_enable_wifi_hotspot)
            } else {
                val sessionError = VpnHotspotSharingManager.startSession(httpEnabled, socksEnabled)
                if (sessionError != null) {
                    statusMessage = sessionError
                    return@enable
                }
                val bindError = VpnHotspotSharingManager.validateBindings(ip, httpPort, socksPort)
                if (bindError != null) {
                    VpnHotspotSharingManager.disable()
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
                        VpnHotspotSharingManager.disable()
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
    systemHotspotPending: Boolean,
    directHotspotToggleAvailable: Boolean,
    statusMessage: String,
    selectedProviderMode: String,
    wifiDirectSnapshot: HotspotProviderSnapshot,
    wifiDirectSupported: Boolean,
    onBack: () -> Unit,
    onCopy: (String) -> Unit,
    onSystemHotspotToggle: (Boolean) -> Unit,
    onOpenHotspotSettings: () -> Unit,
    onOpenWifiSettingsPanel: () -> Unit,
    onCardExpandedChanged: (Boolean) -> Unit,
    onSavePorts: (Int, Int, (Boolean, String?) -> Unit) -> Unit,
    onStartSharing: (Int, Int, Boolean, Boolean) -> Unit,
    onStopSharing: () -> Unit,
    onSelectProviderMode: (String) -> Unit,
    onStartWifiDirect: (Int, Int, Boolean, Boolean) -> Unit,
    onStopWifiDirect: () -> Unit,
    onSaveWifiDirectCredentials: (String, String) -> String?
) {
    val context = LocalContext.current
    var guideExpanded by rememberSaveable { mutableStateOf(false) }
    var qrDialogOpen by rememberSaveable { mutableStateOf(false) }
    var httpEnabled by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.isHttpEnabled()) }
    var socksEnabled by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.isSocksEnabled()) }
    var httpRequirePassword by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.isHttpRequirePasswordEnabled()) }
    var socksRequirePassword by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.isSocksRequirePasswordEnabled()) }
    var authInfoTitle by rememberSaveable { mutableStateOf<String?>(null) }
    var authInfoMessage by rememberSaveable { mutableStateOf<String?>(null) }
    var httpPort by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.httpPort().toString()) }
    var socksPort by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.socksPort().toString()) }
    var selectedWifiDirectBand by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.wifiDirectBand()) }
    val band5GhzSupported = remember(context) { HotspotRuntimeCapabilities.read(context).band5GhzSupported }
    var wifiDirectSsid by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.wifiDirectSsid()) }
    val initialPassphrase = remember { runCatching { VpnHotspotSharingManager.wifiDirectPassphrase() } }
    var wifiDirectPassphrase by remember { mutableStateOf(initialPassphrase.getOrDefault("")) }
    var wifiDirectPassphraseVisible by rememberSaveable { mutableStateOf(false) }
    var wifiDirectSaveMessage by rememberSaveable {
        mutableStateOf(initialPassphrase.exceptionOrNull()?.message
            ?: if (initialPassphrase.isFailure) context.getString(R.string.hotspot_wifi_direct_passphrase_unavailable) else "")
    }
    LaunchedEffect(selectedProviderMode) {
        onCardExpandedChanged(selectedProviderMode == VpnHotspotSharingManager.MODE_SYSTEM)
    }

    val httpValue = httpPort.toIntOrNull() ?: VpnHotspotSharingManager.DEFAULT_HTTP_PORT
    val socksValue = socksPort.toIntOrNull() ?: VpnHotspotSharingManager.DEFAULT_SOCKS_PORT
    val isSystem = selectedProviderMode == VpnHotspotSharingManager.MODE_SYSTEM
    val directActive = wifiDirectSnapshot.state == HotspotProviderState.ACTIVE
    val directStarting = wifiDirectSnapshot.state == HotspotProviderState.STARTING
    val directStopping = wifiDirectSnapshot.state == HotspotProviderState.STOPPING
    val providerLocked = sharingBusy || sharingActive || directStarting || directStopping || directActive
    val activeNow = if (isSystem) sharingActive else directActive
    val host = if (isSystem) hotspotIp else wifiDirectSnapshot.ipv4Address
    val networkReady = if (isSystem) systemHotspotEnabled else directActive
    val canStart = if (isSystem) systemHotspotEnabled && hotspotIp != null else wifiDirectSupported
    val statusTitle = when {
        activeNow -> "Sharing this connection"
        networkReady -> "Network is up"
        else -> "Nothing shared yet"
    }
    val sessionCredentials = remember(activeNow) {
        if (activeNow) runCatching { VpnHotspotSharingManager.sessionCredentials() }.getOrNull() else null
    }
    val coreLanWarning = activeNow && MmkvManager.decodeSettingsBool(AppConfig.PREF_PROXY_SHARING) == true
    val snapshotHasGroupCredentials = wifiDirectSnapshot.state == HotspotProviderState.STARTING ||
        wifiDirectSnapshot.state == HotspotProviderState.ACTIVE
    val qrSsid = if (snapshotHasGroupCredentials) wifiDirectSnapshot.ssid ?: wifiDirectSsid else wifiDirectSsid
    val qrPassword = if (snapshotHasGroupCredentials) wifiDirectSnapshot.passphrase ?: wifiDirectPassphrase else wifiDirectPassphrase
    val qrPayload = "WIFI:T:WPA;S:" + qrSsid.wifiQrEscape() + ";P:" + qrPassword.wifiQrEscape() + ";;"
    val qrBitmap = remember(qrPayload) {
        if (qrSsid.isNotBlank() && qrPassword.length >= 8) createWifiQrBitmap(qrPayload) else null
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(context.getString(R.string.title_vpn_hotspot_sharing)) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.Filled.ArrowBack, contentDescription = context.getString(R.string.action_back))
                }
            },
        )
    }) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(if (activeNow) "●" else if (networkReady) "◉" else "◌",
                            style = MaterialTheme.typography.headlineMedium,
                            color = if (activeNow) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        Column(Modifier.weight(1f)) {
                            Text(statusTitle, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                            if (activeNow && !(if (isSystem) sharingBackendReady else wifiDirectSnapshot.backendReady)) {
                                Text(context.getString(R.string.hotspot_sharing_waiting_for_vpn),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Surface(
                            modifier = Modifier.weight(1f),
                            shape = MaterialTheme.shapes.large,
                            color = if (httpEnabled) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                                Text("HTTP", modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                                Switch(checked = httpEnabled, onCheckedChange = { httpEnabled = it }, enabled = !providerLocked)
                            }
                        }
                        Surface(
                            modifier = Modifier.weight(1f),
                            shape = MaterialTheme.shapes.large,
                            color = if (socksEnabled) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                                Text("SOCKS5", modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                                Switch(checked = socksEnabled, onCheckedChange = { socksEnabled = it }, enabled = !providerLocked)
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(context.getString(R.string.hotspot_basic_authentication), modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        IconButton(onClick = {
                            authInfoTitle = context.getString(R.string.hotspot_basic_authentication)
                            authInfoMessage = ""
                        }) {
                            Icon(Icons.Filled.Info, contentDescription = context.getString(R.string.hotspot_basic_authentication_info_description),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (LocalDensity.current.fontScale >= 1.3f) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            AuthSwitchChip(context.getString(R.string.hotspot_http_label), httpRequirePassword, !providerLocked,
                                Modifier.fillMaxWidth()) {
                                httpRequirePassword = it
                                VpnHotspotSharingManager.saveHttpRequirePasswordEnabled(it)
                            }
                            AuthSwitchChip(context.getString(R.string.hotspot_socks_label), socksRequirePassword, !providerLocked,
                                Modifier.fillMaxWidth()) {
                                socksRequirePassword = it
                                VpnHotspotSharingManager.saveSocksRequirePasswordEnabled(it)
                            }
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            AuthSwitchChip(context.getString(R.string.hotspot_http_label), httpRequirePassword, !providerLocked,
                                Modifier.weight(1f)) {
                                httpRequirePassword = it
                                VpnHotspotSharingManager.saveHttpRequirePasswordEnabled(it)
                            }
                            AuthSwitchChip(context.getString(R.string.hotspot_socks_label), socksRequirePassword, !providerLocked,
                                Modifier.weight(1f)) {
                                socksRequirePassword = it
                                VpnHotspotSharingManager.saveSocksRequirePasswordEnabled(it)
                            }
                        }
                    }
                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !sharingBusy && (activeNow || (canStart && (httpEnabled || socksEnabled))),
                        onClick = {
                            if (activeNow) {
                                if (isSystem) onStopSharing() else onStopWifiDirect()
                            } else if (isSystem) {
                                onStartSharing(httpValue, socksValue, httpEnabled, socksEnabled)
                            } else {
                                val error = onSaveWifiDirectCredentials(wifiDirectSsid, wifiDirectPassphrase)
                                if (error != null) wifiDirectSaveMessage = error
                                else onStartWifiDirect(httpValue, socksValue, httpEnabled, socksEnabled)
                            }
                        }
                    ) {
                        Text(if (activeNow) context.getString(R.string.hotspot_stop_sharing)
                            else context.getString(R.string.hotspot_start_sharing))
                    }
                    if (statusMessage.isNotBlank() && statusMessage !in setOf(
                            context.getString(R.string.hotspot_sharing_waiting_for_vpn),
                            context.getString(R.string.hotspot_sharing_stopped)
                        )
                    ) {
                        Text(statusMessage, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                    if (!isSystem && wifiDirectSnapshot.failureReason != null && statusMessage.isBlank()) {
                        Text(wifiDirectFailureMessage(context, wifiDirectSnapshot.failureReason),
                            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                    if (!isSystem && wifiDirectSnapshot.failureReason == -10) {
                        TextButton(onClick = onOpenWifiSettingsPanel) {
                            Text(context.getString(R.string.hotspot_open_wifi_settings))
                        }
                    }
                    if (coreLanWarning) {
                        Text(context.getString(R.string.hotspot_core_lan_warning),
                            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            if (activeNow) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(context.getString(R.string.hotspot_connection_details_title),
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        InsetPanel {
                            val httpAuthActive = httpEnabled && httpRequirePassword
                            val socksAuthActive = socksEnabled && socksRequirePassword
                            val showAuth = httpAuthActive || socksAuthActive
                            val showConnectedDevices = !isSystem && directActive
                            DetailValue(context.getString(R.string.hotspot_proxy_ip),
                                host ?: context.getString(R.string.hotspot_unknown),
                                context.getString(R.string.hotspot_copy_hotspot_ip), onCopy, enabled = host != null)
                            if (httpEnabled || socksEnabled || showAuth || showConnectedDevices) androidx.compose.material3.HorizontalDivider()
                            if (httpEnabled) {
                                DetailValue(context.getString(R.string.hotspot_http_port),
                                    VpnHotspotSharingManager.httpPort().toString(),
                                    context.getString(R.string.hotspot_copy_port), onCopy)
                                if (socksEnabled || showAuth || showConnectedDevices) androidx.compose.material3.HorizontalDivider()
                            }
                            if (socksEnabled) {
                                DetailValue(context.getString(R.string.hotspot_socks_port),
                                    VpnHotspotSharingManager.socksPort().toString(),
                                    context.getString(R.string.hotspot_copy_port), onCopy)
                                if (showAuth || showConnectedDevices) androidx.compose.material3.HorizontalDivider()
                            }
                            if (showAuth) {
                                val authSuffix = when {
                                    httpAuthActive && !socksAuthActive -> context.getString(R.string.hotspot_auth_only_format, context.getString(R.string.hotspot_http_label))
                                    socksAuthActive && !httpAuthActive -> context.getString(R.string.hotspot_auth_only_format, context.getString(R.string.hotspot_socks_label))
                                    else -> ""
                                }
                                val usernameLabel = context.getString(R.string.hotspot_username) + authSuffix
                                val passwordLabel = context.getString(R.string.hotspot_password) + authSuffix
                                DetailValue(usernameLabel, sessionCredentials?.username ?: context.getString(R.string.hotspot_credentials_unavailable),
                                    "Copy $usernameLabel", onCopy)
                                androidx.compose.material3.HorizontalDivider()
                                DetailValue(passwordLabel, sessionCredentials?.password ?: context.getString(R.string.hotspot_credentials_unavailable),
                                    "Copy $passwordLabel", onCopy)
                                if (showConnectedDevices) androidx.compose.material3.HorizontalDivider()
                            }
                            if (showConnectedDevices) {
                                DetailValue(context.getString(R.string.hotspot_connected_devices),
                                    wifiDirectSnapshot.clientCount.toString(), "Copy connected devices", onCopy)
                            }
                        }
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(12.dp).animateContentSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(context.getString(R.string.hotspot_network_setup_title), modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        IconButton(onClick = {
                            authInfoTitle = context.getString(R.string.hotspot_network_setup_title)
                            authInfoMessage = if (isSystem) context.getString(R.string.hotspot_device_hotspot_info) else {
                                listOf(
                                    context.getString(R.string.hotspot_wifi_direct_speed_note),
                                    context.getString(R.string.hotspot_wifi_direct_group_note),
                                    context.getString(R.string.hotspot_wifi_band_compatibility_note)
                                ).joinToString("\n\n")
                            }
                        }) {
                            Icon(Icons.Filled.Info, contentDescription = context.getString(R.string.hotspot_network_setup_info_description),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(selected = isSystem,
                            onClick = { onSelectProviderMode(VpnHotspotSharingManager.MODE_SYSTEM) },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                            modifier = Modifier.heightIn(min = 48.dp), enabled = !providerLocked) {
                            Text(context.getString(R.string.hotspot_provider_android))
                        }
                        SegmentedButton(selected = !isSystem,
                            onClick = { onSelectProviderMode(VpnHotspotSharingManager.MODE_WIFI_DIRECT) },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                            modifier = Modifier.heightIn(min = 48.dp), enabled = !providerLocked && wifiDirectSupported) {
                            Text(context.getString(R.string.hotspot_provider_wifi_direct))
                        }
                    }
                    if (isSystem) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(context.getString(R.string.hotspot_wifi_hotspot), modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium)
                            if (directHotspotToggleAvailable) {
                                Switch(checked = systemHotspotEnabled, onCheckedChange = onSystemHotspotToggle,
                                    enabled = !sharingBusy && !systemHotspotPending)
                            } else {
                                TextButton(onClick = onOpenHotspotSettings) {
                                    Text(context.getString(R.string.hotspot_open_hotspot_settings))
                                }
                            }
                        }
                        if (systemHotspotPending) {
                            Text(context.getString(R.string.hotspot_state_pending), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else {
                        if (!wifiDirectSupported) {
                            Text(context.getString(R.string.hotspot_wifi_direct_not_supported),
                                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(context.getString(R.string.hotspot_wifi_band), modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium)
                            SingleChoiceSegmentedButtonRow {
                                SegmentedButton(
                                    selected = selectedWifiDirectBand == VpnHotspotSharingManager.WIFI_DIRECT_BAND_24GHZ,
                                    onClick = {
                                        selectedWifiDirectBand = VpnHotspotSharingManager.WIFI_DIRECT_BAND_24GHZ
                                        VpnHotspotSharingManager.saveWifiDirectBand(VpnHotspotSharingManager.WIFI_DIRECT_BAND_24GHZ)
                                    },
                                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                                    modifier = Modifier.heightIn(min = 48.dp), enabled = !providerLocked
                                ) { Text(context.getString(R.string.hotspot_24ghz)) }
                                SegmentedButton(
                                    selected = selectedWifiDirectBand == VpnHotspotSharingManager.WIFI_DIRECT_BAND_5GHZ,
                                    onClick = {
                                        selectedWifiDirectBand = VpnHotspotSharingManager.WIFI_DIRECT_BAND_5GHZ
                                        VpnHotspotSharingManager.saveWifiDirectBand(VpnHotspotSharingManager.WIFI_DIRECT_BAND_5GHZ)
                                    },
                                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                                    modifier = Modifier.heightIn(min = 48.dp), enabled = !providerLocked && band5GhzSupported
                                ) { Text(context.getString(R.string.hotspot_5ghz)) }
                            }
                        }
                        OutlinedTextField(value = wifiDirectSsid, onValueChange = {
                            wifiDirectSsid = it
                            wifiDirectSaveMessage = ""
                        }, modifier = Modifier.fillMaxWidth(), enabled = !providerLocked, singleLine = true,
                            label = { Text(context.getString(R.string.hotspot_wifi_name_ssid)) },
                            trailingIcon = {
                                IconButton(onClick = { onCopy(wifiDirectSsid) }) {
                                    Icon(painterResource(R.drawable.ic_content_copy_24dp), contentDescription = "Copy Wi-Fi name")
                                }
                            })
                        OutlinedTextField(value = wifiDirectPassphrase, onValueChange = {
                            wifiDirectPassphrase = it
                            wifiDirectSaveMessage = ""
                        }, modifier = Modifier.fillMaxWidth(), enabled = !providerLocked, singleLine = true,
                            label = { Text(context.getString(R.string.hotspot_password)) },
                            visualTransformation = if (wifiDirectPassphraseVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(onClick = { onCopy(wifiDirectPassphrase) }) {
                                        Icon(painterResource(R.drawable.ic_content_copy_24dp), contentDescription = "Copy Wi-Fi password")
                                    }
                                    TextButton(onClick = { wifiDirectPassphraseVisible = !wifiDirectPassphraseVisible }) {
                                        Text(context.getString(if (wifiDirectPassphraseVisible) R.string.hotspot_hide else R.string.hotspot_show))
                                    }
                                }
                            })
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(enabled = !providerLocked, onClick = {
                                wifiDirectSaveMessage = onSaveWifiDirectCredentials(wifiDirectSsid, wifiDirectPassphrase)
                                    ?: context.getString(R.string.hotspot_wifi_direct_credentials_saved)
                            }) { Text(context.getString(R.string.hotspot_save)) }
                            Spacer(Modifier.weight(1f))
                            IconButton(enabled = qrBitmap != null, onClick = { qrDialogOpen = true }) {
                                Icon(Icons.Filled.QrCode, contentDescription = context.getString(R.string.hotspot_wifi_connection_qr_code))
                            }
                        }
                        if (wifiDirectSaveMessage.isNotBlank()) {
                            Text(wifiDirectSaveMessage, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(12.dp).animateContentSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { guideExpanded = !guideExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Filled.MenuBook, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(context.getString(R.string.hotspot_guide_title), modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(if (guideExpanded) "⌃" else "⌄", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (guideExpanded) {
                        Text(context.getString(R.string.hotspot_guide_how_to_use), style = MaterialTheme.typography.labelLarge)
                        InsetPanel {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(context.getString(R.string.hotspot_guide_step_1), style = MaterialTheme.typography.bodySmall)
                                Text(context.getString(R.string.hotspot_guide_step_2), style = MaterialTheme.typography.bodySmall)
                                Text(context.getString(R.string.hotspot_guide_step_3), style = MaterialTheme.typography.bodySmall)
                                Text(context.getString(R.string.hotspot_guide_step_4), style = MaterialTheme.typography.bodySmall)
                                Text(context.getString(R.string.hotspot_guide_step_5), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Filled.Warning, contentDescription = null, modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.tertiary)
                            Text(context.getString(R.string.hotspot_guide_note_title),
                                style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                        }
                        InsetPanel {
                            Text(context.getString(R.string.hotspot_guide_note), style = MaterialTheme.typography.bodySmall)
                        }
                        Text(context.getString(R.string.hotspot_guide_http_title), style = MaterialTheme.typography.labelLarge)
                        InsetPanel {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(context.getString(R.string.hotspot_guide_http_description), style = MaterialTheme.typography.bodySmall)
                                androidx.compose.material3.HorizontalDivider()
                                Text(context.getString(R.string.hotspot_guide_http_note), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Text(context.getString(R.string.hotspot_guide_socks5_title), style = MaterialTheme.typography.labelLarge)
                        InsetPanel {
                            Text(context.getString(R.string.hotspot_guide_socks5_description), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }

        }
    }

    if (authInfoTitle != null && authInfoMessage != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { authInfoTitle = null; authInfoMessage = null },
            title = { Text(authInfoTitle.orEmpty()) },
            text = {
                if (authInfoTitle == context.getString(R.string.hotspot_basic_authentication)) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(verticalAlignment = Alignment.Top) {
                            Text(context.getString(R.string.hotspot_basic_auth_off), modifier = Modifier.width(48.dp),
                                fontWeight = FontWeight.Bold)
                            Text(context.getString(R.string.hotspot_basic_auth_off_description), modifier = Modifier.weight(1f))
                        }
                        Row(verticalAlignment = Alignment.Top) {
                            Text(context.getString(R.string.hotspot_basic_auth_on), modifier = Modifier.width(48.dp),
                                fontWeight = FontWeight.Bold)
                            Text(context.getString(R.string.hotspot_basic_auth_on_description), modifier = Modifier.weight(1f))
                        }
                    }
                } else {
                    Text(authInfoMessage.orEmpty())
                }
            },
            confirmButton = {
                TextButton(onClick = { authInfoTitle = null; authInfoMessage = null }) {
                    Text(context.getString(R.string.action_ok))
                }
            }
        )
    }

    if (qrDialogOpen && qrBitmap != null) {
        Dialog(onDismissRequest = { qrDialogOpen = false }) {
            Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surface) {
                Column(modifier = Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        IconButton(onClick = { qrDialogOpen = false }, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Filled.Close, contentDescription = context.getString(R.string.action_close))
                        }
                    }
                    Box(contentAlignment = Alignment.Center) {
                        Image(bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = context.getString(R.string.hotspot_wifi_connection_qr_code),
                            modifier = Modifier.size(220.dp))
                        Surface(modifier = Modifier.size(48.dp), color = androidx.compose.ui.graphics.Color.Black,
                            shape = MaterialTheme.shapes.small) {
                            Image(painter = painterResource(R.mipmap.ic_launcher_foreground), contentDescription = null,
                                modifier = Modifier)
                        }
                        if (!directActive) {
                            Surface(modifier = Modifier.size(220.dp),
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                                shape = MaterialTheme.shapes.large) {
                                Column(modifier = Modifier.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center) {
                                    Text(context.getString(R.string.hotspot_qr_locked), fontWeight = FontWeight.SemiBold)
                                    Text(context.getString(R.string.hotspot_qr_start_to_scan),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    Text(qrSsid, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

}

@Composable
private fun AuthSwitchChip(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onCheckedChange: (Boolean) -> Unit,
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        color = if (checked) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant
    ) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center) {
            Text(label, modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
            Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
        }
    }
}

@Composable
private fun InsetPanel(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp), content = content)
    }
}

@Composable
private fun DetailValue(
    label: String,
    value: String,
    copyDescription: String,
    onCopy: (String) -> Unit,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(enabled = enabled, onClickLabel = copyDescription) { onCopy(value) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(value, modifier = Modifier.widthIn(max = 160.dp), style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(painterResource(R.drawable.ic_content_copy_24dp), contentDescription = null,
            modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun wifiDirectFailureMessage(context: Context, reason: Int?): String = when (reason) {
    -1 -> context.getString(R.string.hotspot_wifi_direct_failure_android_version)
    -2 -> context.getString(R.string.hotspot_wifi_direct_failure_unsupported)
    -3 -> context.getString(R.string.hotspot_wifi_direct_failure_channel_lost)
    -4 -> context.getString(R.string.hotspot_wifi_direct_failure_invalid_credentials)
    -6 -> context.getString(R.string.hotspot_wifi_direct_failure_proxy_ports)
    -8 -> context.getString(R.string.hotspot_wifi_direct_failure_no_address)
    -9 -> context.getString(R.string.hotspot_wifi_direct_failure_permission)
    -10 -> context.getString(R.string.hotspot_wifi_direct_failure_wifi_off)
    -11 -> context.getString(R.string.hotspot_wifi_direct_failure_start_timeout)
    2 -> context.getString(R.string.hotspot_wifi_direct_failure_busy)
    else -> context.getString(R.string.hotspot_wifi_direct_failure_generic)
}

private fun String.wifiQrEscape(): String = replace("\\", "\\\\")
    .replace("\"", "\\\"").replace(";", "\\;").replace(":", "\\:").replace(",", "\\,")

private fun createWifiQrBitmap(content: String): Bitmap? = runCatching {
    val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.H)
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 360, 360, hints)
    val pixels = IntArray(360 * 360)
    for (y in 0 until 360) {
        for (x in 0 until 360) {
            pixels[y * 360 + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
        }
    }
    Bitmap.createBitmap(360, 360, Bitmap.Config.ARGB_8888).apply {
        setPixels(pixels, 0, 360, 0, 0, 360, 360)
    }
}.getOrNull()
