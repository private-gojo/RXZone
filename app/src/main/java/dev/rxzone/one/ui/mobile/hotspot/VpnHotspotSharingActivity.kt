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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.MenuBook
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
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.foundation.shape.CircleShape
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
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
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
    private var directHotspotToggleAvailable by mutableStateOf(false)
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
                            statusMessage = ""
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
                            statusMessage = snapshot.failureMessage ?: wifiDirectFailureMessage(this@VpnHotspotSharingActivity, snapshot.failureReason)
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
        if (!directHotspotToggleAvailable || !probeDirectHotspotToggle()) {
            directHotspotToggleAvailable = false
            statusMessage = getString(R.string.hotspot_direct_control_unavailable)
            openHotspotSettings()
            return
        }
        directHotspotToggleAvailable = true
        if (!Settings.System.canWrite(this)) {
            statusMessage = getString(R.string.hotspot_allow_write_settings)
            openModifySystemSettings()
            return
        }

        statusMessage = getString(
            if (enabled) R.string.hotspot_turning_on_android_hotspot
            else R.string.hotspot_turning_off_android_hotspot
        )
        systemHotspotStopConfirmed = false
        if (!requestSystemHotspotToggle(enabled)) {
            statusMessage = getString(R.string.hotspot_direct_control_unavailable)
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
                    statusMessage = getString(
                        if (enabled) R.string.hotspot_android_hotspot_turned_on
                        else R.string.hotspot_android_hotspot_turned_off
                    )
                    return@launch
                }
            }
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
            wifiDirectSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_DIRECT),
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

    private fun selectProviderMode(mode: String) {
        if (mode == selectedProviderMode || sharingBusy || sharingActive ||
            wifiDirectSnapshot.state == HotspotProviderState.STARTING ||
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
    onStartSharing: (Int, Int) -> Unit,
    onStopSharing: () -> Unit,
    onSelectProviderMode: (String) -> Unit,
    onStartWifiDirect: (Int, Int) -> Unit,
    onStopWifiDirect: () -> Unit,
    onSaveWifiDirectCredentials: (String, String) -> String?
) {
    val context = LocalContext.current
    var guideOpen by rememberSaveable { mutableStateOf(false) }
    var qrDialogOpen by rememberSaveable { mutableStateOf(false) }
    var proxyAuthEnabled by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.proxyAuthenticationEnabled()) }
    var httpPort by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.httpPort().toString()) }
    var socksPort by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.socksPort().toString()) }
    var saveMessage by rememberSaveable { mutableStateOf("") }
    var saveError by rememberSaveable { mutableStateOf(false) }
    val initialHttp = remember { runCatching { VpnHotspotSharingManager.storedHttpCredentials() } }
    val initialSocks = remember { runCatching { VpnHotspotSharingManager.storedSocksCredentials() } }
    var httpUsername by rememberSaveable { mutableStateOf(initialHttp.getOrNull()?.username.orEmpty()) }
    var httpPassword by remember { mutableStateOf(initialHttp.getOrNull()?.password.orEmpty()) }
    var socksUsername by rememberSaveable { mutableStateOf(initialSocks.getOrNull()?.username.orEmpty()) }
    var socksPassword by remember { mutableStateOf(initialSocks.getOrNull()?.password.orEmpty()) }
    var httpPasswordVisible by rememberSaveable { mutableStateOf(false) }
    var socksPasswordVisible by rememberSaveable { mutableStateOf(false) }
    var httpCredentialMessage by rememberSaveable { mutableStateOf(initialHttp.exceptionOrNull()?.message.orEmpty()) }
    var socksCredentialMessage by rememberSaveable { mutableStateOf(initialSocks.exceptionOrNull()?.message.orEmpty()) }
    var selectedWifiDirectBand by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.wifiDirectBand()) }
    var wifiDirectSsid by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.wifiDirectSsid()) }
    val initialWifiDirectPassphrase = remember { runCatching { VpnHotspotSharingManager.wifiDirectPassphrase() } }
    var wifiDirectPassphrase by remember { mutableStateOf(initialWifiDirectPassphrase.getOrDefault("")) }
    var wifiDirectPassphraseVisible by remember { mutableStateOf(false) }
    var wifiDirectSaveMessage by rememberSaveable {
        mutableStateOf(initialWifiDirectPassphrase.exceptionOrNull()?.message
            ?: if (initialWifiDirectPassphrase.isFailure) context.getString(R.string.hotspot_wifi_direct_passphrase_unavailable) else "")
    }
    val httpValue = httpPort.toIntOrNull()
    val socksValue = socksPort.toIntOrNull()
    val portError = if (httpValue == null || socksValue == null) context.getString(R.string.hotspot_invalid_ports)
        else VpnHotspotSharingManager.validatePorts(httpValue, socksValue)
    val directActive = wifiDirectSnapshot.state == HotspotProviderState.ACTIVE
    val directStarting = wifiDirectSnapshot.state == HotspotProviderState.STARTING
    val activeNow = sharingActive || directActive
    val systemStatus = when {
        sharingBusy && selectedProviderMode == VpnHotspotSharingManager.MODE_SYSTEM -> context.getString(R.string.hotspot_sharing_busy)
        sharingActive && !sharingBackendReady -> context.getString(R.string.hotspot_sharing_waiting_for_vpn)
        sharingActive -> context.getString(R.string.hotspot_sharing_running_status)
        else -> context.getString(R.string.hotspot_system_hotspot_standby)
    }
    val directStatus = when {
        directStarting -> context.getString(R.string.hotspot_starting_wifi_direct_group)
        directActive && !wifiDirectSnapshot.backendReady -> context.getString(R.string.hotspot_sharing_waiting_for_vpn)
        directActive -> context.getString(R.string.hotspot_wifi_direct_group_active)
        wifiDirectSnapshot.state == HotspotProviderState.FAILED -> context.getString(R.string.hotspot_failed)
        else -> context.getString(R.string.hotspot_in_app_hotspot_standby)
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
            actions = {
                IconButton(onClick = { guideOpen = true }) {
                    Icon(Icons.Filled.MenuBook, contentDescription = context.getString(R.string.hotspot_guide_title))
                }
            }
        )
    }) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(16.dp).animateContentSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(context.getString(R.string.hotspot_system_hotspot), modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Surface(shape = MaterialTheme.shapes.extraLarge,
                            color = if (sharingActive) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant) {
                            Text(systemStatus, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (sharingActive) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(context.getString(R.string.hotspot_wifi_hotspot), style = MaterialTheme.typography.bodyLarge)
                            Text(context.getString(if (systemHotspotEnabled) R.string.hotspot_android_hotspot_turned_on else R.string.hotspot_enable_wifi_hotspot),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (directHotspotToggleAvailable) {
                            Switch(checked = systemHotspotEnabled, onCheckedChange = onSystemHotspotToggle, enabled = !sharingBusy && !directActive && !directStarting)
                        } else {
                            TextButton(onClick = onOpenHotspotSettings) { Text(context.getString(R.string.hotspot_open_hotspot_settings)) }
                        }
                    }
                    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceVariant) {
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(context.getString(R.string.hotspot_proxy_ip), style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(hotspotIp ?: context.getString(R.string.hotspot_waiting_for_hotspot),
                                    style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                            }
                            IconButton(enabled = hotspotIp != null, onClick = { hotspotIp?.let(onCopy) }) {
                                Icon(painterResource(R.drawable.ic_content_copy_24dp), contentDescription = context.getString(R.string.hotspot_copy_hotspot_ip))
                            }
                        }
                    }
                    Button(modifier = Modifier.fillMaxWidth(),
                        enabled = !sharingBusy && !directActive && !directStarting &&
                            (sharingActive || (portError == null && hotspotIp != null)),
                        onClick = {
                            if (sharingActive) onStopSharing()
                            else if (httpValue != null && socksValue != null) {
                                onSelectProviderMode(VpnHotspotSharingManager.MODE_SYSTEM)
                                onStartSharing(httpValue, socksValue)
                            }
                        }) {
                        Text(when {
                            sharingBusy && selectedProviderMode == VpnHotspotSharingManager.MODE_SYSTEM -> context.getString(R.string.hotspot_sharing_busy)
                            sharingActive -> context.getString(R.string.hotspot_stop_sharing)
                            else -> context.getString(R.string.hotspot_start_sharing)
                        })
                    }
                    if (selectedProviderMode == VpnHotspotSharingManager.MODE_SYSTEM) {
                        val visibleSystemMessage = statusMessage.takeIf { message ->
                            message.isNotBlank() && message !in setOf(
                                context.getString(R.string.hotspot_sharing_waiting_for_vpn),
                                context.getString(R.string.hotspot_sharing_stopped),
                                context.getString(R.string.hotspot_turning_on_android_hotspot),
                                context.getString(R.string.hotspot_turning_off_android_hotspot),
                                context.getString(R.string.hotspot_android_hotspot_turned_on),
                                context.getString(R.string.hotspot_android_hotspot_turned_off)
                            )
                        }
                        if (visibleSystemMessage != null) Text(visibleSystemMessage, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(16.dp).animateContentSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(context.getString(R.string.hotspot_in_app_hotspot_title), style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold)
                            Text(context.getString(R.string.hotspot_connected_devices_format, wifiDirectSnapshot.clientCount),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Surface(shape = MaterialTheme.shapes.extraLarge,
                            color = if (directActive) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant) {
                            Text(directStatus, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (directActive) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Text(context.getString(R.string.hotspot_wifi_band), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(VpnHotspotSharingManager.WIFI_DIRECT_BAND_24GHZ to "2.4 GHz",
                            VpnHotspotSharingManager.WIFI_DIRECT_BAND_5GHZ to "5 GHz").forEach { (band, label) ->
                            val selected = selectedWifiDirectBand == band
                            Surface(
                                modifier = Modifier.clickable(enabled = !sharingBusy && !directActive && !directStarting) {
                                    selectedWifiDirectBand = band
                                    VpnHotspotSharingManager.saveWifiDirectBand(band)
                                },
                                shape = MaterialTheme.shapes.extraLarge,
                                color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Text(label, Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                    color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    OutlinedTextField(value = wifiDirectSsid, onValueChange = {
                        wifiDirectSsid = it
                        wifiDirectSaveMessage = onSaveWifiDirectCredentials(it, wifiDirectPassphrase).orEmpty()
                    }, modifier = Modifier.fillMaxWidth(), enabled = !sharingBusy && !directActive && !directStarting,
                        singleLine = true, label = { Text(context.getString(R.string.hotspot_wifi_name_ssid)) })
                    OutlinedTextField(value = wifiDirectPassphrase, onValueChange = {
                        wifiDirectPassphrase = it
                        wifiDirectSaveMessage = onSaveWifiDirectCredentials(wifiDirectSsid, it).orEmpty()
                    }, modifier = Modifier.fillMaxWidth(), enabled = !sharingBusy && !directActive && !directStarting,
                        singleLine = true, label = { Text(context.getString(R.string.hotspot_password)) },
                        visualTransformation = if (wifiDirectPassphraseVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = { TextButton(onClick = { wifiDirectPassphraseVisible = !wifiDirectPassphraseVisible }) {
                            Text(context.getString(if (wifiDirectPassphraseVisible) R.string.hotspot_hide else R.string.hotspot_show))
                        } })
                    Button(modifier = Modifier.fillMaxWidth(), enabled = qrBitmap != null,
                        onClick = { qrDialogOpen = true }) {
                        Text(context.getString(R.string.hotspot_generate_qr_code))
                    }
                    if (wifiDirectSaveMessage.isNotBlank()) Text(wifiDirectSaveMessage, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                    Button(modifier = Modifier.fillMaxWidth(),
                        enabled = !sharingBusy && !directStarting &&
                            (directActive || (!sharingActive && wifiDirectSupported && portError == null &&
                                wifiDirectSsid.isNotBlank() && wifiDirectPassphrase.length in 8..63)),
                        onClick = {
                            if (directActive) onStopWifiDirect()
                            else {
                                val error = onSaveWifiDirectCredentials(wifiDirectSsid, wifiDirectPassphrase)
                                if (error != null) wifiDirectSaveMessage = error
                                else if (httpValue != null && socksValue != null) onStartWifiDirect(httpValue, socksValue)
                            }
                        }) {
                        Text(when {
                            directStarting -> context.getString(R.string.hotspot_starting_wifi_direct_group)
                            directActive -> context.getString(R.string.hotspot_stop_wifi_direct)
                            else -> context.getString(R.string.hotspot_start_wifi_direct)
                        })
                    }
                    if (selectedProviderMode == VpnHotspotSharingManager.MODE_WIFI_DIRECT) {
                        if (statusMessage.isNotBlank() && statusMessage != context.getString(R.string.hotspot_sharing_waiting_for_vpn) &&
                            statusMessage != context.getString(R.string.hotspot_sharing_stopped)) {
                            Text(statusMessage, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                        if (wifiDirectSnapshot.failureReason != null && wifiDirectSnapshot.failureReason != 2 && statusMessage.isBlank()) {
                            Text(wifiDirectFailureMessage(context, wifiDirectSnapshot.failureReason), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error)
                        }
                        if (wifiDirectSnapshot.failureReason == -10) {
                            TextButton(onClick = onOpenWifiSettingsPanel) { Text(context.getString(R.string.hotspot_open_wifi_settings)) }
                        }
                    }
                    if (coreLanWarning && (sharingActive || directActive)) Text(context.getString(R.string.hotspot_core_lan_warning),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(16.dp).animateContentSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(context.getString(R.string.hotspot_proxy_configuration), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(value = httpPort, onValueChange = { httpPort = it.filter(Char::isDigit).take(5); saveMessage = "" },
                            modifier = Modifier.weight(1f), enabled = !sharingBusy, singleLine = true,
                            label = { Text(context.getString(R.string.hotspot_http_port_label)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                        OutlinedTextField(value = socksPort, onValueChange = { socksPort = it.filter(Char::isDigit).take(5); saveMessage = "" },
                            modifier = Modifier.weight(1f), enabled = !sharingBusy, singleLine = true,
                            label = { Text(context.getString(R.string.hotspot_socks5_port_label)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    }
                    if (portError != null) Text(portError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    Button(modifier = Modifier.fillMaxWidth(), enabled = !sharingBusy && portError == null && httpValue != null && socksValue != null,
                        onClick = {
                            onSavePorts(httpValue!!, socksValue!!) { success, message ->
                                saveMessage = message.orEmpty()
                                saveError = !success
                                if (success) {
                                    httpPort = VpnHotspotSharingManager.httpPort().toString()
                                    socksPort = VpnHotspotSharingManager.socksPort().toString()
                                }
                            }
                        }) { Text(context.getString(R.string.hotspot_save_ports)) }
                    if (saveMessage.isNotBlank()) Text(saveMessage, color = if (saveError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodySmall)
                    androidx.compose.material3.HorizontalDivider()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(context.getString(R.string.hotspot_proxy_authentication), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(context.getString(R.string.hotspot_optional_client_credentials), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = proxyAuthEnabled, onCheckedChange = { proxyAuthEnabled = it })
                    }
                    if (proxyAuthEnabled) {
                        Text(context.getString(R.string.hotspot_http_basic), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(context.getString(R.string.hotspot_http_auth_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedTextField(value = httpUsername, onValueChange = { httpUsername = it; httpCredentialMessage = "" },
                            modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text(context.getString(R.string.summary_pref_socks_username)) })
                        OutlinedTextField(value = httpPassword, onValueChange = { httpPassword = it; httpCredentialMessage = "" },
                            modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text(context.getString(R.string.hotspot_password)) },
                            visualTransformation = if (httpPasswordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = { TextButton(onClick = { httpPasswordVisible = !httpPasswordVisible }) {
                                Text(context.getString(if (httpPasswordVisible) R.string.hotspot_hide else R.string.hotspot_show))
                            } })
                        if (httpCredentialMessage.isNotBlank()) Text(httpCredentialMessage, style = MaterialTheme.typography.bodySmall)
                        androidx.compose.material3.HorizontalDivider()
                        Text(context.getString(R.string.hotspot_socks5_username_password), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(context.getString(R.string.hotspot_socks5_auth_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedTextField(value = socksUsername, onValueChange = { socksUsername = it; socksCredentialMessage = "" },
                            modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text(context.getString(R.string.summary_pref_socks_username)) })
                        OutlinedTextField(value = socksPassword, onValueChange = { socksPassword = it; socksCredentialMessage = "" },
                            modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text(context.getString(R.string.hotspot_password)) },
                            visualTransformation = if (socksPasswordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = { TextButton(onClick = { socksPasswordVisible = !socksPasswordVisible }) {
                                Text(context.getString(if (socksPasswordVisible) R.string.hotspot_hide else R.string.hotspot_show))
                            } })
                        if (socksCredentialMessage.isNotBlank()) Text(socksCredentialMessage, style = MaterialTheme.typography.bodySmall)
                    }
                    Button(modifier = Modifier.fillMaxWidth(), enabled = !sharingBusy, onClick = {
                        val result = runCatching {
                            VpnHotspotSharingManager.saveProxyAuthentication(
                                proxyAuthEnabled, httpUsername, httpPassword, socksUsername, socksPassword
                            )
                        }
                        val message = result.getOrNull() ?: result.exceptionOrNull()?.message
                        if (message == null) {
                            httpCredentialMessage = ""
                            socksCredentialMessage = ""
                            if (activeNow) HotspotManagerService.reconfigure(context)
                            saveMessage = context.getString(R.string.hotspot_proxy_settings_saved)
                            saveError = false
                        } else {
                            saveMessage = message
                            saveError = true
                        }
                    }) { Text(context.getString(R.string.hotspot_save)) }
                }
            }
        }
    }

    if (guideOpen) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { guideOpen = false },
            title = { Text(context.getString(R.string.hotspot_guide_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(context.getString(R.string.hotspot_guide_step_1), style = MaterialTheme.typography.bodySmall)
                    Text(context.getString(R.string.hotspot_guide_step_2), style = MaterialTheme.typography.bodySmall)
                    Text(context.getString(R.string.hotspot_guide_step_3), style = MaterialTheme.typography.bodySmall)
                    Text(context.getString(R.string.hotspot_guide_step_4), style = MaterialTheme.typography.bodySmall)
                    Text(context.getString(R.string.hotspot_guide_step_5), style = MaterialTheme.typography.bodySmall)
                    Text(context.getString(R.string.hotspot_guide_http_title), style = MaterialTheme.typography.labelLarge)
                    Text(context.getString(R.string.hotspot_guide_http_description), style = MaterialTheme.typography.bodySmall)
                    Text(context.getString(R.string.hotspot_guide_socks5_title), style = MaterialTheme.typography.labelLarge)
                    Text(context.getString(R.string.hotspot_guide_socks5_description), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { guideOpen = false }) { Text(context.getString(android.R.string.ok)) } }
        )
    }
    if (qrDialogOpen && qrBitmap != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { qrDialogOpen = false },
            title = { Text(context.getString(R.string.hotspot_wifi_connection_qr_code)) },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Image(bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = context.getString(R.string.hotspot_wifi_connection_qr_code),
                            modifier = Modifier.size(220.dp))
                        Surface(shape = CircleShape, color = ComposeColor.White, shadowElevation = 4.dp) {
                            Image(painter = painterResource(R.mipmap.ic_launcher_foreground),
                                contentDescription = context.getString(R.string.app_name),
                                modifier = Modifier.padding(5.dp).size(38.dp))
                        }
                        if (!directActive) {
                            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                                shape = MaterialTheme.shapes.large) {
                                Column(modifier = Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(context.getString(R.string.hotspot_qr_locked), fontWeight = FontWeight.SemiBold)
                                    Text(context.getString(R.string.hotspot_qr_start_to_scan),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    if (directActive) Text(context.getString(R.string.hotspot_wifi_direct_group_active),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            },
            confirmButton = { TextButton(onClick = { qrDialogOpen = false }) { Text(context.getString(android.R.string.ok)) } }
        )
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
    2 -> context.getString(R.string.hotspot_wifi_direct_failure_busy)
    else -> context.getString(R.string.hotspot_wifi_direct_failure_generic)
}

private fun String.wifiQrEscape(): String = replace("\\", "\\\\")
    .replace("\"", "\\\"").replace(";", "\\;").replace(":", "\\:").replace(",", "\\,")

private fun createWifiQrBitmap(content: String): Bitmap? = runCatching {
    val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.H)
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 360, 360, hints)
    Bitmap.createBitmap(360, 360, Bitmap.Config.ARGB_8888).also { bitmap ->
        for (x in 0 until 360) {
            for (y in 0 until 360) {
                bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
    }
}.getOrNull()
