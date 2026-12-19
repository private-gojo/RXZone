package dev.rxzone.one.ui.mobile.hotspot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.net.Uri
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
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.rxzone.one.AppConfig
import dev.rxzone.one.R
import dev.rxzone.one.enums.PermissionType
import dev.rxzone.one.helper.MessageHelper
import dev.rxzone.one.handler.SettingsManager
import dev.rxzone.one.hotspot.SystemHotspotProvider
import dev.rxzone.one.hotspot.VpnHotspotSharingManager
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

class VpnHotspotSharingActivity : HelperBaseComponentActivity() {

    private companion object {
        const val WIFI_AP_STATE_DISABLED = 11
    }

    private val systemHotspotProvider = SystemHotspotProvider()
    private var vpnConnected by mutableStateOf(false)
    private var sharingActive by mutableStateOf(false)
    private var sharingBusy by mutableStateOf(false)
    private var hotspotIp by mutableStateOf<String?>(null)
    private var wifiDirectSnapshot by mutableStateOf(HotspotProviderSnapshot(HotspotProviderState.STOPPED))
    private var selectedProviderMode by mutableStateOf(VpnHotspotSharingManager.providerMode())
    private var pendingProviderMode: String? = null
    private var statusMessage by mutableStateOf("")
    private var hotspotCardExpanded = false
    private var hotspotPollJob: Job? = null
    private var hotspotRefreshJob: Job? = null

    private val hotspotStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val apDisabled = intent?.getIntExtra("wifi_state", -1) == WIFI_AP_STATE_DISABLED
            scheduleHotspotRefresh(apDisabled)
        }
    }

    private val serviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_STATE_RUNNING, AppConfig.MSG_STATE_START_SUCCESS ->
                    vpnConnected = SettingsManager.isVpnMode() && !SettingsManager.isRootMode()
                AppConfig.MSG_STATE_HOTSPOT_IP_CHANGED ->
                    hotspotIp = intent.getStringExtra("content")?.takeIf { it.isNotBlank() }
                AppConfig.MSG_STATE_WIFI_DIRECT_STATUS -> {
                    val snapshot = intent.getSerializableExtra("content") as? HotspotProviderSnapshot
                    if (snapshot != null) {
                        wifiDirectSnapshot = snapshot
                        sharingActive = snapshot.state == HotspotProviderState.ACTIVE && snapshot.ipv4Address != null
                        sharingBusy = snapshot.state == HotspotProviderState.STARTING
                        if (snapshot.state == HotspotProviderState.STOPPED && pendingProviderMode != null) {
                            selectedProviderMode = pendingProviderMode!!
                            VpnHotspotSharingManager.saveProviderMode(pendingProviderMode!!)
                            if (pendingProviderMode == VpnHotspotSharingManager.MODE_WIFI_DIRECT) hotspotIp = null
                            pendingProviderMode = null
                        }
                        if (snapshot.state == HotspotProviderState.FAILED) {
                            pendingProviderMode = null
                            sharingActive = false
                            sharingBusy = false
                            statusMessage = snapshot.failureMessage ?: "Wi-Fi Direct failed (reason ${snapshot.failureReason ?: "unknown"})."
                        }
                    }
                }
                AppConfig.MSG_STATE_NOT_RUNNING,
                AppConfig.MSG_STATE_STOP_SUCCESS -> {
                    vpnConnected = false
                    sharingActive = false
                    sharingBusy = false
                    wifiDirectSnapshot = HotspotProviderSnapshot(HotspotProviderState.STOPPED)
                    pendingProviderMode = null
                }
                AppConfig.MSG_STATE_START_FAILURE -> {
                    vpnConnected = false
                    sharingActive = false
                    sharingBusy = false
                    VpnHotspotSharingManager.disable()
                    wifiDirectSnapshot = HotspotProviderSnapshot(HotspotProviderState.STOPPED)
                    pendingProviderMode = null
                    statusMessage = intent.getStringExtra("content")
                        ?: getString(R.string.hotspot_sharing_start_failed)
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
        sharingActive = VpnHotspotSharingManager.isEnabled()
    }

    override fun onResume() {
        super.onResume()
        vpnConnected = SettingsManager.isVpnMode() && !SettingsManager.isRootMode()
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
        val detectedIp = withContext(Dispatchers.IO) {
            systemHotspotProvider.ipv4Address
        }
        hotspotIp = detectedIp
        if (sharingActive && detectedIp != null && detectedIp != VpnHotspotSharingManager.hotspotIp()) {
            if (VpnHotspotSharingManager.updateHotspotIp(detectedIp)) {
                MessageHelper.sendMsg2Service(this, AppConfig.MSG_STATE_RELOAD_CORE, "")
            }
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

    @Composable
    override fun ScreenContent() {
        VpnHotspotSharingScreen(
            vpnConnected = vpnConnected,
            sharingActive = sharingActive,
            sharingBusy = sharingBusy,
            hotspotIp = hotspotIp,
            statusMessage = statusMessage,
            selectedProviderMode = selectedProviderMode,
            wifiDirectSnapshot = wifiDirectSnapshot,
            wifiDirectSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_DIRECT),
            onBack = { finish() },
            onCopy = { Utils.setClipboard(this, it) },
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
        MessageHelper.sendMsg2ServiceForResult(this, AppConfig.MSG_STATE_RELOAD_CORE, "") { handled ->
            runOnUiThread {
                sharingBusy = false
                if (handled) {
                    onComplete(true, getString(R.string.hotspot_ports_saved))
                } else {
                    VpnHotspotSharingManager.savePorts(oldHttp, oldSocks)
                    MessageHelper.sendMsg2Service(this, AppConfig.MSG_STATE_RELOAD_CORE, "")
                    onComplete(false, getString(R.string.hotspot_ports_save_failed))
                }
            }
        }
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
            MessageHelper.sendMsg2Service(this, AppConfig.MSG_STOP_WIFI_DIRECT_HOTSPOT, "")
        } else {
            VpnHotspotSharingManager.disable()
            MessageHelper.sendMsg2ServiceForResult(this, AppConfig.MSG_STATE_RELOAD_CORE, "") { handled ->
                runOnUiThread {
                    sharingActive = false
                    sharingBusy = false
                    if (handled) {
                        selectedProviderMode = mode
                        VpnHotspotSharingManager.saveProviderMode(mode)
                        if (mode == VpnHotspotSharingManager.MODE_WIFI_DIRECT) hotspotIp = null
                        statusMessage = ""
                    } else statusMessage = getString(R.string.hotspot_sharing_stop_reload_failed)
                }
            }
        }
    }

    private fun saveWifiDirectCredentials(ssid: String, passphrase: String): String? =
        VpnHotspotSharingManager.saveWifiDirectCredentials(ssid, passphrase)

    private fun startWifiDirectSharing(httpPort: Int, socksPort: Int) {
        statusMessage = ""
        if (!vpnConnected || !SettingsManager.isVpnMode() || SettingsManager.isRootMode()) {
            statusMessage = getString(R.string.hotspot_vpn_required)
            return
        }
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
            MessageHelper.sendMsg2Service(this, AppConfig.MSG_START_WIFI_DIRECT_HOTSPOT, "")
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
        MessageHelper.sendMsg2Service(this, AppConfig.MSG_STOP_WIFI_DIRECT_HOTSPOT, "")
    }

    private fun startSharing(httpPort: Int, socksPort: Int) {
        statusMessage = ""
        if (!vpnConnected || !SettingsManager.isVpnMode() || SettingsManager.isRootMode()) {
            statusMessage = getString(R.string.hotspot_vpn_required)
            return
        }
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
                        MessageHelper.sendMsg2ServiceForResult(this, AppConfig.MSG_STATE_RELOAD_CORE, "") { handled ->
                            runOnUiThread {
                                sharingBusy = false
                                if (handled) {
                                    sharingActive = true
                                    hotspotIp = ip
                                    statusMessage = getString(R.string.hotspot_sharing_started)
                                } else {
                                    VpnHotspotSharingManager.disable()
                                    sharingActive = false
                                    statusMessage = getString(R.string.hotspot_sharing_start_failed)
                                }
                            }
                        }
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
        if (!vpnConnected) {
            sharingActive = false
            sharingBusy = false
            statusMessage = getString(R.string.hotspot_sharing_stopped)
            return
        }
        MessageHelper.sendMsg2ServiceForResult(this, AppConfig.MSG_STATE_RELOAD_CORE, "") { handled ->
            runOnUiThread {
                sharingActive = false
                sharingBusy = false
                statusMessage = getString(
                    if (handled) R.string.hotspot_sharing_stopped
                    else R.string.hotspot_sharing_stop_reload_failed
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VpnHotspotSharingScreen(
    vpnConnected: Boolean,
    sharingActive: Boolean,
    sharingBusy: Boolean,
    hotspotIp: String?,
    statusMessage: String,
    selectedProviderMode: String,
    wifiDirectSnapshot: HotspotProviderSnapshot,
    wifiDirectSupported: Boolean,
    onBack: () -> Unit,
    onCopy: (String) -> Unit,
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
                                context.getString(if (systemSharingActive) R.string.hotspot_sharing_running_status else R.string.hotspot_sharing_stopped_status),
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
                            Switch(checked = wifiEnabled, onCheckedChange = { onOpenHotspotSettings() })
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
                            Text("Hotshare Service", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                            Text(
                                context.getString(if (sharingActive) R.string.hotspot_sharing_running_status else R.string.hotspot_sharing_stopped_status),
                                color = if (sharingActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = selectedProviderMode == VpnHotspotSharingManager.MODE_SYSTEM && !sharingBusy && (systemSharingActive || vpnConnected && wifiEnabled && portError == null),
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

            var wifiDirectExpanded by rememberSaveable { mutableStateOf(false) }
            var selectedWifiDirectBand by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.wifiDirectBand()) }
            var wifiDirectSsid by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.wifiDirectSsid()) }
            var wifiDirectPassphrase by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.wifiDirectPassphrase()) }
            var wifiDirectSaveMessage by rememberSaveable { mutableStateOf("") }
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
                                    modifier = Modifier.weight(1f).clickable(enabled = !sharingBusy && wifiDirectSnapshot.state != HotspotProviderState.ACTIVE) {
                                        selectedWifiDirectBand = VpnHotspotSharingManager.WIFI_DIRECT_BAND_5GHZ
                                        VpnHotspotSharingManager.saveWifiDirectBand(selectedWifiDirectBand)
                                    },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(
                                        selected = selectedWifiDirectBand == VpnHotspotSharingManager.WIFI_DIRECT_BAND_5GHZ,
                                        enabled = !sharingBusy && wifiDirectSnapshot.state != HotspotProviderState.ACTIVE,
                                        onClick = {
                                            selectedWifiDirectBand = VpnHotspotSharingManager.WIFI_DIRECT_BAND_5GHZ
                                            VpnHotspotSharingManager.saveWifiDirectBand(selectedWifiDirectBand)
                                        }
                                    )
                                    Text("5 GHz")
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
                                label = { Text("Password") }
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
                                    vpnConnected && portError == null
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
                            if (selectedProviderMode == VpnHotspotSharingManager.MODE_WIFI_DIRECT && statusMessage.isNotBlank()) {
                                Text(statusMessage, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            }
                            if (wifiDirectSnapshot.failureReason != null && wifiDirectSnapshot.failureReason != 2) {
                                Text(
                                    "Wi-Fi Direct failure reason: ${wifiDirectSnapshot.failureReason}",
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

private fun String.wifiQrEscape(): String = replace("\\", "\\\\")
    .replace(";", "\\;").replace(":", "\\:").replace(",", "\\,")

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
