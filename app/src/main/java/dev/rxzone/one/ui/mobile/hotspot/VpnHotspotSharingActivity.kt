package dev.rxzone.one.ui.mobile.hotspot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
                    hotspotIp = intent?.getStringExtra("content")?.takeIf { it.isNotBlank() }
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
                    statusMessage = intent?.getStringExtra("content")
                        ?: getString(R.string.hotspot_sharing_start_failed)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            serviceReceiver,
            IntentFilter(AppConfig.BROADCAST_ACTION_ACTIVITY),
            Utils.receiverFlags()
        )
        MessageHelper.sendMsg2Service(this, AppConfig.MSG_REGISTER_CLIENT, "")
        sharingActive = VpnHotspotSharingManager.isEnabled()
    }

    override fun onResume() {
        super.onResume()
        val detectedIp = HotspotAddressResolver.findHotspotIpv4()
        hotspotIp = detectedIp ?: if (sharingActive) VpnHotspotSharingManager.hotspotIp() else null
        if (sharingActive && detectedIp != null && detectedIp != VpnHotspotSharingManager.hotspotIp()) {
            if (VpnHotspotSharingManager.updateHotspotIp(detectedIp)) {
                MessageHelper.sendMsg2Service(this, AppConfig.MSG_STATE_RELOAD_CORE, "")
            }
        }
    }

    override fun onStop() {
        MessageHelper.sendMsg2Service(this, AppConfig.MSG_UNREGISTER_CLIENT, "")
        runCatching { unregisterReceiver(serviceReceiver) }
        super.onStop()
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
            onCopy = { value -> Utils.setClipboard(this, value) },
            onStartSharing = ::startSharing,
            onStopSharing = ::stopSharing
        )
    }

    private fun startSharing(httpText: String, socksText: String) {
        statusMessage = ""
        if (!vpnConnected || !SettingsManager.isVpnMode() || SettingsManager.isRootMode()) {
            statusMessage = getString(R.string.hotspot_vpn_required)
            return
        }
        val httpPort = httpText.toIntOrNull()
        val socksPort = socksText.toIntOrNull()
        if (httpPort == null || socksPort == null) {
            statusMessage = getString(R.string.hotspot_invalid_ports)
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
                        MessageHelper.sendMsg2ServiceForResult(
                            this,
                            AppConfig.MSG_STATE_RELOAD_CORE,
                            ""
                        ) { handled ->
                            runOnUiThread {
                                sharingBusy = false
                                if (handled) {
                                    sharingActive = true
                                    hotspotIp = ip
                                    statusMessage = getString(R.string.hotspot_sharing_started)
                                } else {
                                    VpnHotspotSharingManager.disable()
                                    sharingActive = false
                                    if (statusMessage.isBlank()) {
                                        statusMessage = getString(R.string.hotspot_sharing_start_failed)
                                    }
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
        } else {
            enable()
        }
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
        MessageHelper.sendMsg2ServiceForResult(
            this,
            AppConfig.MSG_STATE_RELOAD_CORE,
            ""
        ) { handled ->
            runOnUiThread {
                sharingActive = false
                sharingBusy = false
                if (handled) {
                    statusMessage = getString(R.string.hotspot_sharing_stopped)
                } else if (statusMessage.isBlank()) {
                    statusMessage = getString(R.string.hotspot_sharing_stop_reload_failed)
                }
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
    onStartSharing: (String, String) -> Unit,
    onStopSharing: () -> Unit
) {
    var httpPort by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.httpPort().toString()) }
    var socksPort by rememberSaveable { mutableStateOf(VpnHotspotSharingManager.socksPort().toString()) }
    val context = LocalContext.current
    val httpValue = httpPort.toIntOrNull()
    val socksValue = socksPort.toIntOrNull()
    val portError = when {
        httpValue == null || socksValue == null -> context.getString(R.string.hotspot_invalid_ports)
        else -> VpnHotspotSharingManager.validatePorts(httpValue, socksValue)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(text = context.getString(R.string.title_vpn_hotspot_sharing)) },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text(context.getString(R.string.action_back)) }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = if (vpnConnected) context.getString(R.string.hotspot_vpn_connected)
                        else context.getString(R.string.hotspot_vpn_required),
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = hotspotIp ?: context.getString(R.string.hotspot_enable_wifi_hotspot),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(
                            enabled = hotspotIp != null,
                            onClick = { hotspotIp?.let(onCopy) }
                        ) {
                            Text(context.getString(R.string.hotspot_copy_ip))
                        }
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(context.getString(R.string.hotspot_http_proxy), style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = httpPort,
                        onValueChange = {
                            httpPort = it.filter(Char::isDigit).take(5)
                            val h = httpPort.toIntOrNull()
                            val s = socksPort.toIntOrNull()
                            if (!sharingActive && h != null && s != null &&
                                VpnHotspotSharingManager.validatePorts(h, s) == null
                            ) VpnHotspotSharingManager.savePorts(h, s)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !sharingActive && !sharingBusy,
                        singleLine = true,
                        label = { Text(context.getString(R.string.hotspot_port)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        trailingIcon = {
                            TextButton(
                                enabled = hotspotIp != null && httpValue != null && httpValue in VpnHotspotSharingManager.MIN_PORT..VpnHotspotSharingManager.MAX_PORT,
                                onClick = { hotspotIp?.let { onCopy("$it:$httpPort") } }
                            ) { Text(context.getString(R.string.hotspot_copy_address)) }
                        }
                    )

                    Text(context.getString(R.string.hotspot_socks5_proxy), style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = socksPort,
                        onValueChange = {
                            socksPort = it.filter(Char::isDigit).take(5)
                            val h = httpPort.toIntOrNull()
                            val s = socksPort.toIntOrNull()
                            if (!sharingActive && h != null && s != null &&
                                VpnHotspotSharingManager.validatePorts(h, s) == null
                            ) VpnHotspotSharingManager.savePorts(h, s)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !sharingActive && !sharingBusy,
                        singleLine = true,
                        label = { Text(context.getString(R.string.hotspot_port)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        trailingIcon = {
                            TextButton(
                                enabled = hotspotIp != null && socksValue != null && socksValue in VpnHotspotSharingManager.MIN_PORT..VpnHotspotSharingManager.MAX_PORT,
                                onClick = { hotspotIp?.let { onCopy("$it:$socksPort") } }
                            ) { Text(context.getString(R.string.hotspot_copy_address)) }
                        }
                    )
                    if (portError != null) {
                        Text(portError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            if (statusMessage.isNotBlank()) {
                Text(statusMessage, color = MaterialTheme.colorScheme.secondary)
            }

            Button(
                modifier = Modifier.fillMaxWidth(),
                enabled = !sharingBusy && (sharingActive || vpnConnected && portError == null),
                onClick = {
                    if (sharingActive) onStopSharing()
                    else onStartSharing(httpPort, socksPort)
                }
            ) {
                Text(
                    context.getString(
                        when {
                            sharingBusy -> R.string.hotspot_sharing_busy
                            sharingActive -> R.string.hotspot_stop_sharing
                            else -> R.string.hotspot_start_sharing
                        }
                    )
                )
            }

            Text(
                text = context.getString(R.string.hotspot_client_instructions),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
