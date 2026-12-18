package dev.rxzone.one.ui.mobile.hotspot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.weight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ToggleOff
import androidx.compose.material.icons.filled.ToggleOn
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.rxzone.one.AppConfig
import dev.rxzone.one.R
import dev.rxzone.one.enums.PermissionType
import dev.rxzone.one.helper.MessageHelper
import dev.rxzone.one.handler.SettingsManager
import dev.rxzone.one.hotspot.HotspotAddressResolver
import dev.rxzone.one.hotspot.VpnHotspotSharingManager
import dev.rxzone.one.ui.mobile.base.HelperBaseComponentActivity
import dev.rxzone.one.util.Utils
import kotlinx.coroutines.delay
import java.net.InetSocketAddress
import java.net.ServerSocket

class VpnHotspotSharingActivity : HelperBaseComponentActivity() {

    private var vpnConnected by mutableStateOf(false)
    private var sharingActive by mutableStateOf(false)
    private var sharingBusy by mutableStateOf(false)
    private var hotspotIp by mutableStateOf<String?>(null)
    private var statusMessage by mutableStateOf("")

    private val serviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_STATE_RUNNING, AppConfig.MSG_STATE_START_SUCCESS ->
                    vpnConnected = SettingsManager.isVpnMode() && !SettingsManager.isRootMode()
                AppConfig.MSG_STATE_HOTSPOT_IP_CHANGED ->
                    hotspotIp = intent.getStringExtra("content")?.takeIf { it.isNotBlank() }
                AppConfig.MSG_STATE_NOT_RUNNING,
                AppConfig.MSG_STATE_STOP_SUCCESS -> {
                    vpnConnected = false
                    sharingActive = false
                    sharingBusy = false
                }
                AppConfig.MSG_STATE_START_FAILURE -> {
                    vpnConnected = false
                    sharingActive = false
                    sharingBusy = false
                    VpnHotspotSharingManager.disable()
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
        MessageHelper.sendMsg2Service(this, AppConfig.MSG_REGISTER_CLIENT, "")
        sharingActive = VpnHotspotSharingManager.isEnabled()
    }

    override fun onResume() {
        super.onResume()
        vpnConnected = SettingsManager.isVpnMode() && !SettingsManager.isRootMode()
        refreshHotspotState()
    }

    override fun onStop() {
        MessageHelper.sendMsg2Service(this, AppConfig.MSG_UNREGISTER_CLIENT, "")
        runCatching { unregisterReceiver(serviceReceiver) }
        super.onStop()
    }

    private fun refreshHotspotState() {
        val detectedIp = HotspotAddressResolver.findHotspotIpv4()
        hotspotIp = detectedIp
        if (sharingActive && detectedIp != null && detectedIp != VpnHotspotSharingManager.hotspotIp()) {
            if (VpnHotspotSharingManager.updateHotspotIp(detectedIp)) {
                MessageHelper.sendMsg2Service(this, AppConfig.MSG_STATE_RELOAD_CORE, "")
            }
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
            onBack = { finish() },
            onCopy = { Utils.setClipboard(this, it) },
            onOpenHotspotSettings = ::openHotspotSettings,
            onRefreshHotspot = ::refreshHotspotState,
            onSavePorts = ::savePorts,
            onStartSharing = ::startSharing,
            onStopSharing = ::stopSharing
        )
    }

    private fun portAvailabilityError(ip: String, httpPort: Int, socksPort: Int): String? {
        VpnHotspotSharingManager.validatePorts(httpPort, socksPort)?.let { return it }
        val oldHttp = VpnHotspotSharingManager.httpPort()
        val oldSocks = VpnHotspotSharingManager.socksPort()
        listOf("HTTP" to httpPort, "SOCKS5" to socksPort).forEach { (label, port) ->
            val alreadyOwned = sharingActive && (port == oldHttp || port == oldSocks)
            if (!alreadyOwned) {
                try {
                    ServerSocket().use { socket ->
                        socket.reuseAddress = false
                        socket.bind(InetSocketAddress(ip, port))
                    }
                } catch (error: Exception) {
                    return "$label port $port is unavailable: ${error.message ?: error.javaClass.simpleName}"
                }
            }
        }
        return null
    }

    private fun savePorts(httpPort: Int, socksPort: Int, onComplete: (Boolean, String?) -> Unit) {
        val validation = VpnHotspotSharingManager.validatePorts(httpPort, socksPort)
        if (validation != null) {
            onComplete(false, validation)
            return
        }
        val ip = hotspotIp ?: "0.0.0.0"
        val collision = portAvailabilityError(ip, httpPort, socksPort)
        if (collision != null) {
            onComplete(false, collision)
            return
        }
        val oldHttp = VpnHotspotSharingManager.httpPort()
        val oldSocks = VpnHotspotSharingManager.socksPort()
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

    private fun startSharing(httpPort: Int, socksPort: Int) {
        statusMessage = ""
        if (!vpnConnected || !SettingsManager.isVpnMode() || SettingsManager.isRootMode()) {
            statusMessage = getString(R.string.hotspot_vpn_required)
            return
        }
        val enable = {
            val ip = HotspotAddressResolver.findHotspotIpv4()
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
    onBack: () -> Unit,
    onCopy: (String) -> Unit,
    onOpenHotspotSettings: () -> Unit,
    onRefreshHotspot: () -> Unit,
    onSavePorts: (Int, Int, (Boolean, String?) -> Unit) -> Unit,
    onStartSharing: (Int, Int) -> Unit,
    onStopSharing: () -> Unit
) {
    var expanded by rememberSaveable { mutableStateOf(true) }
    var httpPort by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.httpPort().toString()) }
    var socksPort by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.socksPort().toString()) }
    var saveMessage by rememberSaveable { mutableStateOf("") }
    var saveError by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val httpValue = httpPort.toIntOrNull()
    val socksValue = socksPort.toIntOrNull()
    val portError = when {
        httpValue == null || socksValue == null -> context.getString(R.string.hotspot_invalid_ports)
        else -> VpnHotspotSharingManager.validatePorts(httpValue, socksValue)
    }
    val wifiEnabled = hotspotIp != null

    LaunchedEffect(Unit) {
        while (true) {
            onRefreshHotspot()
            delay(1500)
        }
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
                actions = {
                    Icon(
                        Icons.Filled.WifiTethering,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(end = 16.dp)
                    )
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding)
                .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Hotspot Sharing", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            if (!expanded && sharingActive) {
                                Text("Running", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        IconButton(onClick = { expanded = !expanded }) {
                            Icon(
                                if (expanded) Icons.Filled.ToggleOn else Icons.Filled.ToggleOff,
                                contentDescription = if (expanded) "Hide hotspot settings" else "Show hotspot settings",
                                tint = if (expanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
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
                                    Icon(Icons.Filled.ContentCopy, contentDescription = "Copy hotspot IP")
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
                                if (sharingActive) "Running" else "Stopped",
                                color = if (sharingActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !sharingBusy && (sharingActive || vpnConnected && wifiEnabled && portError == null),
                            onClick = {
                                if (sharingActive) onStopSharing()
                                else onStartSharing(httpValue!!, socksValue!!)
                            }
                        ) {
                            Text(
                                when {
                                    sharingBusy -> context.getString(R.string.hotspot_sharing_busy)
                                    sharingActive -> context.getString(R.string.hotspot_stop_sharing)
                                    else -> context.getString(R.string.hotspot_start_sharing)
                                }
                            )
                        }
                        if (statusMessage.isNotBlank()) {
                            Text(statusMessage, color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Guide", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text("1. Enable your phone’s Wi-Fi hotspot.", style = MaterialTheme.typography.bodySmall)
                    Text("2. Wait until the hotspot is detected.", style = MaterialTheme.typography.bodySmall)
                    Text("3. Start Hotshare.", style = MaterialTheme.typography.bodySmall)
                    Text("4. Connect another device to your Wi-Fi hotspot.", style = MaterialTheme.typography.bodySmall)
                    Text("5. Set the device proxy using the displayed IP address and port.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
