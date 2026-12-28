package dev.rxzone.one.ui.mobile

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.rxzone.one.AppConfig
import dev.rxzone.one.R
import dev.rxzone.one.handler.MmkvManager.rememberMmkvBool
import dev.rxzone.one.handler.MmkvManager.rememberMmkvString
import dev.rxzone.one.ui.mobile.base.HelperBaseComponentActivity
import dev.rxzone.one.ui.mobile.compose.AppTopBar
import dev.rxzone.one.ui.mobile.compose.CollapsiblePreferenceGroupHeader
import dev.rxzone.one.ui.mobile.compose.NavigationBarsSpacer
import dev.rxzone.one.ui.mobile.compose.SettingsEditItem
import dev.rxzone.one.ui.mobile.compose.SettingsListItem
import dev.rxzone.one.ui.mobile.compose.SettingsSwitchItem
import dev.rxzone.one.util.Utils

class RoutingSettingActivity : HelperBaseComponentActivity() {
    @Composable
    override fun ScreenContent() {
        var showDns by rememberSaveable { mutableStateOf(false) }
        BackHandler(enabled = showDns) { showDns = false }
        if (showDns) {
            RoutingDnsScreen(onBackClick = { showDns = false })
        } else {
            RoutingSettingScreen(
                onBackClick = { finish() },
                onOpenRoutingRules = { startActivity(Intent(this, RoutingRulesActivity::class.java)) },
                onOpenRoutingData = { startActivity(Intent(this, RoutingDataActivity::class.java)) },
                onOpenDns = { showDns = true }
            )
        }
    }
}

@Composable
fun RoutingSettingScreen(
    onBackClick: () -> Unit,
    onOpenRoutingRules: () -> Unit,
    onOpenRoutingData: () -> Unit,
    onOpenDns: () -> Unit
) {
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.routing_settings_title),
                onBackClick = onBackClick
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            RoutingNavigationItem(
                iconRes = R.drawable.ic_database_24dp,
                titleRes = R.string.routing_data_title,
                onClick = onOpenRoutingData
            )
            RoutingNavigationItem(
                iconRes = R.drawable.ic_route_24dp,
                titleRes = R.string.routing_rules_title,
                onClick = onOpenRoutingRules
            )
            RoutingNavigationItem(
                iconRes = R.drawable.ic_dns_24dp,
                titleRes = R.string.routing_dns_title,
                onClick = onOpenDns
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RoutingDnsScreen(onBackClick: () -> Unit) {
    val mode by rememberMmkvString(AppConfig.PREF_MODE, AppConfig.VPN)
    var localDns by rememberMmkvBool(AppConfig.PREF_LOCAL_DNS_ENABLED, false)
    var fakeDns by rememberMmkvBool(AppConfig.PREF_FAKE_DNS_ENABLED, false)
    var vpnDns by rememberMmkvString(AppConfig.PREF_VPN_DNS, "")
    var remoteDns by rememberMmkvString(AppConfig.PREF_REMOTE_DNS, "")
    var domesticDns by rememberMmkvString(AppConfig.PREF_DOMESTIC_DNS, "")
    var dnsParallelQuery by rememberMmkvBool(AppConfig.PREF_DNS_PARALLEL_QUERY, false)
    var dnsServeStale by rememberMmkvBool(AppConfig.PREF_DNS_SERVE_STALE, false)
    var validateRegion by rememberMmkvBool(AppConfig.PREF_DNS_VALIDATE_REGION, true)
    var dnsHosts by rememberMmkvString(AppConfig.PREF_DNS_HOSTS, "")
    var outboundResolveMethod by rememberMmkvString(
        AppConfig.PREF_OUTBOUND_DOMAIN_RESOLVE_METHOD,
        AppConfig.DEFAULT_OUTBOUND_DOMAIN_RESOLVE_METHOD
    )
    var sniffingEnabled by rememberMmkvBool(AppConfig.PREF_SNIFFING_ENABLED, true)
    var routeOnlyEnabled by rememberMmkvBool(AppConfig.PREF_ROUTE_ONLY_ENABLED, false)

    val isVpn = mode == AppConfig.VPN
    val outboundResolveEntries = stringArrayResource(R.array.outbound_domain_resolve_method).toList()
    val outboundResolveValues = stringArrayResource(R.array.outbound_domain_resolve_method_value).toList()
    val scrollState = rememberScrollState()
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    var sniffingExpanded by rememberSaveable { mutableStateOf(false) }

    // Drop the text cursor once the keyboard is closed.
    val focusManager = LocalFocusManager.current
    val imeVisible = WindowInsets.isImeVisible
    LaunchedEffect(imeVisible) {
        if (!imeVisible) focusManager.clearFocus()
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.routing_dns_title),
                onBackClick = onBackClick
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .pointerInput(Unit) { detectTapGestures { focusManager.clearFocus() } }
                .verticalScroll(scrollState)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DnsResolverCard(
                titleRes = R.string.routing_dns_vpn_title,
                hintRes = when {
                    !isVpn -> R.string.routing_dns_vpn_mode_only
                    localDns -> R.string.routing_dns_vpn_locked
                    else -> R.string.routing_dns_vpn_hint
                },
                infoRes = R.string.routing_dns_vpn_info,
                stored = vpnDns,
                onStoredChange = { vpnDns = it },
                isValid = { Utils.isPureIpAddress(it) },
                invalidRes = R.string.routing_dns_invalid_ip,
                enabled = isVpn && !localDns
            )
            DnsResolverCard(
                titleRes = R.string.routing_dns_direct_title,
                hintRes = R.string.routing_dns_direct_hint,
                infoRes = R.string.routing_dns_direct_info,
                stored = domesticDns,
                onStoredChange = { domesticDns = it },
                isValid = { Utils.isPureIpAddress(it) || Utils.isCoreDNSAddress(it) },
                invalidRes = R.string.routing_dns_invalid_resolver
            )
            DnsResolverCard(
                titleRes = R.string.routing_dns_remote_title,
                hintRes = R.string.routing_dns_remote_hint,
                infoRes = R.string.routing_dns_remote_info,
                stored = remoteDns,
                onStoredChange = { remoteDns = it },
                isValid = { Utils.isPureIpAddress(it) || Utils.isCoreDNSAddress(it) },
                invalidRes = R.string.routing_dns_invalid_resolver
            )
            CollapsiblePreferenceGroupHeader(
                title = stringResource(R.string.routing_dns_group_advanced),
                expanded = advancedExpanded,
                onExpandedChange = { advancedExpanded = it }
            )
            if (advancedExpanded) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface
                ) {
                    Column {
                        SettingsSwitchItem(
                            title = stringResource(R.string.title_pref_local_dns_enabled),
                            summary = stringResource(R.string.summary_pref_local_dns_enabled),
                            checked = localDns,
                            enabled = isVpn,
                            onCheckedChange = { localDns = it }
                        )
                        SettingsSwitchItem(
                            title = stringResource(R.string.title_pref_fake_dns_enabled),
                            summary = stringResource(R.string.summary_pref_fake_dns_enabled),
                            checked = fakeDns,
                            enabled = isVpn && localDns,
                            onCheckedChange = { fakeDns = it }
                        )
                        SettingsSwitchItem(
                            title = stringResource(R.string.title_pref_dns_validate_region),
                            summary = stringResource(R.string.summary_pref_dns_validate_region),
                            checked = validateRegion,
                            onCheckedChange = { validateRegion = it }
                        )
                        SettingsEditItem(
                            title = stringResource(R.string.title_pref_dns_hosts),
                            value = dnsHosts,
                            onValueChanged = { dnsHosts = it }
                        )
                        SettingsSwitchItem(
                            title = stringResource(R.string.title_dns_parallel_query),
                            summary = stringResource(R.string.summary_dns_parallel_query),
                            checked = dnsParallelQuery,
                            onCheckedChange = { dnsParallelQuery = it }
                        )
                        SettingsSwitchItem(
                            title = stringResource(R.string.title_dns_serve_stale),
                            summary = stringResource(R.string.summary_dns_serve_stale),
                            checked = dnsServeStale,
                            onCheckedChange = { dnsServeStale = it }
                        )
                        SettingsListItem(
                            title = stringResource(R.string.title_outbound_domain_resolve_method),
                            entries = outboundResolveEntries,
                            values = outboundResolveValues,
                            selectedValue = outboundResolveMethod,
                            onSelected = { outboundResolveMethod = it }
                        )
                    }
                }
            }
            CollapsiblePreferenceGroupHeader(
                title = stringResource(R.string.routing_dns_group_sniffing),
                expanded = sniffingExpanded,
                onExpandedChange = { sniffingExpanded = it }
            )
            if (sniffingExpanded) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface
                ) {
                    Column {
                        SettingsSwitchItem(
                            title = stringResource(R.string.title_pref_sniffing_enabled),
                            summary = stringResource(R.string.summary_pref_sniffing_enabled),
                            checked = sniffingEnabled,
                            onCheckedChange = { sniffingEnabled = it }
                        )
                        SettingsSwitchItem(
                            title = stringResource(R.string.title_pref_route_only_enabled),
                            summary = stringResource(R.string.summary_pref_route_only_enabled),
                            checked = routeOnlyEnabled,
                            onCheckedChange = { routeOnlyEnabled = it }
                        )
                    }
                }
            }
            NavigationBarsSpacer()
        }
    }
}

@Composable
private fun RoutingNavigationItem(
    iconRes: Int,
    titleRes: Int,
    onClick: (() -> Unit)?
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(end = 10.dp)
                    .size(22.dp)
            )
            Text(
                text = stringResource(titleRes),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (onClick != null) {
                Icon(
                    imageVector = Icons.Outlined.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}
