package dev.rxzone.one.ui.mobile

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rxzone.one.R
import dev.rxzone.one.AppConfig
import dev.rxzone.one.dto.entities.AssetUrlItem
import dev.rxzone.one.dto.entities.RulesetItem
import dev.rxzone.one.enums.RoutingType
import dev.rxzone.one.helper.QRCodeScanContract
import dev.rxzone.one.ui.mobile.base.HelperBaseComponentActivity
import dev.rxzone.one.ui.mobile.compose.AppDropdownMenuItems
import dev.rxzone.one.ui.mobile.compose.AppTopBar
import dev.rxzone.one.ui.mobile.compose.ItemDivider
import dev.rxzone.one.ui.mobile.compose.NavigationBarsBottomPadding
import dev.rxzone.one.ui.mobile.compose.ReorderableListItem
import dev.rxzone.one.ui.mobile.compose.SelectListDialog
import dev.rxzone.one.ui.mobile.compose.SettingsListItem
import dev.rxzone.one.ui.mobile.compose.colorConfigType
import dev.rxzone.one.ui.mobile.compose.verticalScrollbar
import dev.rxzone.one.vm.RoutingSettingsViewModel
import dev.rxzone.one.vm.UserAssetViewModel
import dev.rxzone.one.handler.MmkvManager
import dev.rxzone.one.extension.toast
import dev.rxzone.one.extension.toastError
import dev.rxzone.one.extension.toastSuccess
import dev.rxzone.one.util.LogUtil
import dev.rxzone.one.util.Utils
import java.io.File
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

private enum class RoutingMenuAction(@StringRes val labelRes: Int) {
    ImportPredefined(R.string.routing_settings_import_predefined_rulesets),
    ImportClipboard(R.string.routing_settings_import_rulesets_from_clipboard),
    ImportQRCode(R.string.routing_settings_import_rulesets_from_qrcode),
    ExportClipboard(R.string.routing_settings_export_rulesets_to_clipboard)
}

private enum class RoutingPreset(val type: RoutingType, @StringRes val labelRes: Int) {
    ChinaWhitelist(RoutingType.WHITE, R.string.routing_preset_china_whitelist),
    ChinaBlacklist(RoutingType.BLACK, R.string.routing_preset_china_blacklist),
    Global(RoutingType.GLOBAL, R.string.routing_preset_global),
    IranWhitelist(RoutingType.WHITE_IRAN, R.string.routing_preset_iran_whitelist),
    RussiaWhitelist(RoutingType.WHITE_RUSSIA, R.string.routing_preset_russia_whitelist)
}

class RoutingSettingActivity : HelperBaseComponentActivity() {
    private val viewModel: RoutingSettingsViewModel by viewModels()
    private val assetViewModel: UserAssetViewModel by viewModels()
    private val extDir by lazy { File(Utils.userAssetPath(this)) }
    private val qrScanner = registerForActivityResult(QRCodeScanContract()) { text ->
        if (text != null) viewModel.importRulesets(text)
    }
    private val assetQrScanner = registerForActivityResult(QRCodeScanContract()) { url ->
        if (url != null) importAsset(url)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    @Composable
    override fun ScreenContent() {
        val assetUiState by assetViewModel.uiState.collectAsStateWithLifecycle()
        val assetSource by assetViewModel.geoFilesSource.collectAsStateWithLifecycle()
        val assetBusy by assetViewModel.isLoading.collectAsStateWithLifecycle()
        RoutingSettingScreen(
            viewModel = viewModel,
            onBackClick = { finish() },
            onAddRule = { startActivity(Intent(this, RoutingEditActivity::class.java)) },
            onEditRule = { position ->
                startActivity(Intent(this, RoutingEditActivity::class.java).putExtra("position", position))
            },
            onDomainStrategySelected = { value -> viewModel.setDomainStrategy(value) },
            onImportPredefined = { type -> viewModel.importPredefined(type) },
            onImportClipboard = { viewModel.importFromClipboard() },
            onImportQRcode = { qrScanner.launch(Unit) },
            onExportClipboard = { viewModel.exportToClipboard() },
            geoSection = {
                MobileGeoAssetSection(
                    uiState = assetUiState,
                    geoFilesSource = assetSource,
                    geoFilesSourcesList = AppConfig.GEO_FILES_SOURCES,
                    isLoading = assetBusy,
                    onGeoSourceSelected = { assetViewModel.setGeoFilesSource(it, extDir) },
                    onAddFileClick = ::showAssetFileChooser,
                    onAddUrlClick = { startActivity(Intent(this, UserAssetUrlActivity::class.java)) },
                    onAddQrcodeClick = { assetQrScanner.launch(Unit) },
                    onDownloadClick = { assetViewModel.downloadGeoFilesAndRefresh(extDir) },
                    onEditAsset = { guid -> startActivity(Intent(this, UserAssetUrlActivity::class.java).putExtra("assetId", guid)) },
                    onRemoveAsset = { guid, name -> assetViewModel.removeAsset(guid, name, extDir) }
                )
            }
        )
    }

    override fun onResume() {
        super.onResume()
        viewModel.reload()
        assetViewModel.reload(extDir)
    }

    private fun showAssetFileChooser() {
        launchFileChooser { uri ->
            if (uri == null) return@launchFileChooser
            val assetId = Utils.getUuid()
            runCatching {
                val assetItem = AssetUrlItem(getAssetCursorName(uri) ?: uri.toString(), "file")
                val assetList = MmkvManager.decodeAssetUrls()
                if (assetList.any { it.assetUrl.remarks == assetItem.remarks && it.guid != assetId }) {
                    toast(R.string.msg_remark_is_duplicate)
                } else {
                    MmkvManager.encodeAsset(assetId, assetItem)
                    copyAssetFile(uri)
                }
            }.onFailure {
                toastError(R.string.toast_asset_copy_failed)
                MmkvManager.removeAssetUrl(assetId)
            }
        }
    }

    private fun copyAssetFile(uri: Uri): String {
        val targetFile = File(extDir, getAssetCursorName(uri) ?: uri.toString())
        contentResolver.openInputStream(uri).use { inputStream ->
            targetFile.outputStream().use { fileOut ->
                inputStream?.copyTo(fileOut)
                assetViewModel.recordLocalAssetInstalled(targetFile.name)
                toastSuccess(R.string.toast_success)
                assetViewModel.reload(extDir)
            }
        }
        return targetFile.path
    }

    private fun getAssetCursorName(uri: Uri): String? = try {
        contentResolver.query(uri, null, null, null, null)?.let { cursor ->
            cursor.run {
                if (moveToFirst()) getString(getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null
            }.also { cursor.close() }
        }
    } catch (e: Exception) {
        LogUtil.e(AppConfig.TAG, "Failed to get cursor name", e)
        null
    }

    private fun importAsset(url: String?) {
        if (!Utils.isValidUrl(url)) {
            toast(R.string.toast_invalid_url)
            return
        }
        startActivity(Intent(this, UserAssetUrlActivity::class.java).putExtra(UserAssetUrlActivity.ASSET_URL_QRCODE, url))
    }
}

@Composable
fun RoutingSettingScreen(
    viewModel: RoutingSettingsViewModel,
    onBackClick: () -> Unit,
    onAddRule: () -> Unit,
    onEditRule: (Int) -> Unit,
    onDomainStrategySelected: (String) -> Unit,
    onImportPredefined: (RoutingType) -> Unit,
    onImportClipboard: () -> Unit,
    onImportQRcode: () -> Unit,
    onExportClipboard: () -> Unit,
    geoSection: @Composable () -> Unit
) {
    val rulesets by viewModel.rulesetsFlow.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val domainStrategy by viewModel.domainStrategy.collectAsStateWithLifecycle()
    var showMenu by remember { mutableStateOf(false) }
    var showPresetDialog by remember { mutableStateOf(false) }
    var routingRulesExpanded by rememberSaveable { mutableStateOf(false) }

    val domainStrategies = stringArrayResource(R.array.routing_domain_strategy).toList()
    val lazyListState = rememberLazyListState()
    val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
        // Lazy list indices include the preceding non-rule content, so resolve the stable rule keys.
        val fromIndex = rulesets.indexOfFirst { it.id == from.key }
        val toIndex = rulesets.indexOfFirst { it.id == to.key }
        viewModel.move(fromIndex, toIndex)
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.routing_settings_title),
                onBackClick = onBackClick,
                isLoading = isLoading,
                actions = {
                    IconButton(onClick = onAddRule, enabled = !isLoading) {
                        Icon(
                            painterResource(R.drawable.ic_add_24dp),
                            contentDescription = stringResource(R.string.acc_add_rule)
                        )
                    }
                    Box {
                        IconButton(onClick = { showMenu = true }, enabled = !isLoading) {
                            Icon(
                                painterResource(R.drawable.ic_more_vert_24dp),
                                contentDescription = stringResource(R.string.acc_more)
                            )
                        }
                        DropdownMenu(
                            expanded = showMenu,
                            onDismissRequest = { showMenu = false },
                            containerColor = MaterialTheme.colorScheme.surface
                        ) {
                            AppDropdownMenuItems(RoutingMenuAction.entries, { it.labelRes }) { action ->
                                showMenu = false
                                when (action) {
                                    RoutingMenuAction.ImportPredefined -> showPresetDialog = true
                                    RoutingMenuAction.ImportClipboard -> onImportClipboard()
                                    RoutingMenuAction.ImportQRCode -> onImportQRcode()
                                    RoutingMenuAction.ExportClipboard -> onExportClipboard()
                                }
                            }
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            state = lazyListState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScrollbar(lazyListState),
            contentPadding = NavigationBarsBottomPadding()
        ) {
            item(key = "geo_assets") { geoSection() }
            item(key = "routing_rule_header") {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { routingRulesExpanded = !routingRulesExpanded }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.routing_settings_rule_title), modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium)
                    Text(if (routingRulesExpanded) "⌃" else "⌄", style = MaterialTheme.typography.titleLarge)
                }
            }
            if (routingRulesExpanded) {
                item(key = "domain_strategy") {
                    SettingsListItem(
                        title = stringResource(R.string.routing_settings_domain_strategy),
                        entries = domainStrategies,
                        values = domainStrategies,
                        selectedValue = domainStrategy,
                        onSelected = { onDomainStrategySelected(it) }
                    )
                }
                itemsIndexed(
                    items = rulesets,
                    key = { _, ruleset -> ruleset.id }
                ) { index, ruleset ->
                ReorderableItem(reorderableState, key = ruleset.id, enabled = !isLoading) { isDragging ->
                    ReorderableListItem(
                        scope = this,
                        isDragging = isDragging,
                        dragEnabled = !isLoading
                    ) {
                        RoutingRulesetItem(
                            ruleset = ruleset,
                            enabled = !isLoading,
                            onEdit = { onEditRule(index) },
                            onEnabledChange = { checked ->
                                val updated = ruleset.copy(enabled = checked)
                                viewModel.update(index, updated)
                            }
                        )
                    }
                    ItemDivider()
                }
                }
            }
        }
    }


    if (showPresetDialog) {
        SelectListDialog(
            title = stringResource(R.string.routing_settings_import_predefined_rulesets),
            options = RoutingPreset.entries,
            optionText = { stringResource(it.labelRes) },
            onSelected = { preset ->
                showPresetDialog = false
                onImportPredefined(preset.type)
            },
            onDismiss = { showPresetDialog = false }
        )
    }
}

@Composable
private fun RoutingRulesetItem(
    ruleset: RulesetItem,
    enabled: Boolean,
    onEdit: () -> Unit,
    onEnabledChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = ruleset.remarks ?: "",
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (ruleset.locked == true) {
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(
                        painter = painterResource(R.drawable.ic_lock_24dp),
                        contentDescription = stringResource(R.string.acc_locked),
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            val domainIpInfo = (ruleset.domain ?: ruleset.ip ?: ruleset.process ?: ruleset.port)?.toString() ?: ""
            if (domainIpInfo.isNotEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = domainIpInfo,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (!ruleset.outboundTag.isNullOrEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = ruleset.outboundTag,
                    style = MaterialTheme.typography.labelMedium,
                    color = colorConfigType
                )
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 8.dp)
        ) {
            IconButton(onClick = onEdit, enabled = enabled) {
                Icon(
                    painter = painterResource(R.drawable.ic_edit_24dp),
                    contentDescription = stringResource(R.string.acc_edit)
                )
            }
            Switch(
                checked = ruleset.enabled ?: false,
                onCheckedChange = onEnabledChange,
                enabled = enabled,
                modifier = Modifier.scale(0.7f),
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.onSecondary,
                    checkedTrackColor = MaterialTheme.colorScheme.secondary
                )
            )
        }
    }
}
