package dev.rxzone.one.ui.mobile

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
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
import dev.rxzone.one.ui.mobile.compose.reorderableDragHandle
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
            assetIsLoading = assetBusy,
            onBackClick = { finish() },
            onAddRule = { startActivity(Intent(this, RoutingEditActivity::class.java)) },
            onAddAssetFile = ::showAssetFileChooser,
            onAddAssetUrl = { startActivity(Intent(this, UserAssetUrlActivity::class.java)) },
            onScanAssetQr = { assetQrScanner.launch(Unit) },
            onDownloadGeoAssets = { assetViewModel.downloadGeoFilesAndRefresh(extDir) },
            onEditRule = { position ->
                startActivity(Intent(this, RoutingEditActivity::class.java).putExtra("position", position))
            },
            onDomainStrategySelected = { value -> viewModel.setDomainStrategy(value) },
            onImportPredefined = { type -> viewModel.importPredefined(type) },
            onImportClipboard = { viewModel.importFromClipboard() },
            onImportQRcode = { qrScanner.launch(Unit) },
            onExportClipboard = { viewModel.exportToClipboard() },
            geoSection = { expanded, onExpandedChange ->
                MobileGeoAssetSection(
                    uiState = assetUiState,
                    geoFilesSource = assetSource,
                    geoFilesSourcesList = AppConfig.GEO_FILES_SOURCES,
                    expanded = expanded,
                    onExpandedChange = onExpandedChange,
                    onGeoSourceSelected = { assetViewModel.setGeoFilesSource(it, extDir) },
                    onEditAsset = { guid -> startActivity(Intent(this, UserAssetUrlActivity::class.java).putExtra("assetId", guid)) },
                    onRemoveAsset = { guid, name -> assetViewModel.removeAsset(guid, name, extDir) },
                    onCancelDownload = { guid -> assetViewModel.cancelDownload(guid) }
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
    assetIsLoading: Boolean,
    onBackClick: () -> Unit,
    onAddRule: () -> Unit,
    onAddAssetFile: () -> Unit,
    onAddAssetUrl: () -> Unit,
    onScanAssetQr: () -> Unit,
    onDownloadGeoAssets: () -> Unit,
    onEditRule: (Int) -> Unit,
    onDomainStrategySelected: (String) -> Unit,
    onImportPredefined: (RoutingType) -> Unit,
    onImportClipboard: () -> Unit,
    onImportQRcode: () -> Unit,
    onExportClipboard: () -> Unit,
    geoSection: @Composable (Boolean, (Boolean) -> Unit) -> Unit
) {
    val rulesets by viewModel.rulesetsFlow.collectAsStateWithLifecycle()
    val routingIsLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val domainStrategy by viewModel.domainStrategy.collectAsStateWithLifecycle()
    val isLoading = routingIsLoading || assetIsLoading
    var geoExpanded by rememberSaveable { mutableStateOf(false) }
    var rulesExpanded by rememberSaveable { mutableStateOf(true) }
    var showAddMenu by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var showPresetDialog by remember { mutableStateOf(false) }

    val domainStrategies = stringArrayResource(R.array.routing_domain_strategy).toList()
    val lazyListState = rememberLazyListState()
    val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
        // Only rule keys may be passed to the routing ViewModel.
        val fromIndex = rulesets.indexOfFirst { it.id == from.key }
        val toIndex = rulesets.indexOfFirst { it.id == to.key }
        if (fromIndex >= 0 && toIndex >= 0 && fromIndex != toIndex) {
            viewModel.move(fromIndex, toIndex)
        }
    }
    val arrowRotation by animateFloatAsState(
        targetValue = if (rulesExpanded) 180f else 0f,
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "routingRulesArrow"
    )

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.routing_settings_title),
                titleMaxLines = 1,
                titleOverflow = TextOverflow.Ellipsis,
                onBackClick = onBackClick,
                isLoading = isLoading,
                actions = {
                    Box {
                        IconButton(onClick = { showAddMenu = true }) {
                            Icon(
                                painterResource(R.drawable.ic_add_24dp),
                                contentDescription = stringResource(R.string.acc_add_rule)
                            )
                        }
                        DropdownMenu(
                            expanded = showAddMenu,
                            onDismissRequest = { showAddMenu = false },
                            containerColor = MaterialTheme.colorScheme.surface
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.routing_settings_add_rule)) },
                                enabled = !routingIsLoading,
                                onClick = {
                                    showAddMenu = false
                                    onAddRule()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.routing_settings_add_asset_file)) },
                                enabled = !assetIsLoading,
                                onClick = {
                                    showAddMenu = false
                                    onAddAssetFile()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.routing_settings_add_asset_url)) },
                                enabled = !assetIsLoading,
                                onClick = {
                                    showAddMenu = false
                                    onAddAssetUrl()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.routing_settings_scan_asset_qr)) },
                                enabled = !assetIsLoading,
                                onClick = {
                                    showAddMenu = false
                                    onScanAssetQr()
                                }
                            )
                        }
                    }
                    IconButton(
                        onClick = {
                            geoExpanded = true
                            onDownloadGeoAssets()
                        },
                        enabled = !assetIsLoading
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_cloud_download_24dp),
                            contentDescription = stringResource(R.string.acc_download_file)
                        )
                    }
                    Box {
                        IconButton(onClick = { showMenu = true }, enabled = !routingIsLoading) {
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
            item(key = "geo_assets") {
                geoSection(geoExpanded) { geoExpanded = it }
                Spacer(modifier = Modifier.height(14.dp))
            }
            item(key = "routing_rules_section") {
                RoutingSettingsCard(
                    shape = if (rulesExpanded && rulesets.isNotEmpty()) {
                        RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp, bottomStart = 0.dp, bottomEnd = 0.dp)
                    } else {
                        RoundedCornerShape(12.dp)
                    },
                    verticalPadding = 0.dp
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { rulesExpanded = !rulesExpanded }
                            .padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RoutingSettingsAccent()
                        Text(
                            text = stringResource(R.string.routing_rules_title),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Icon(
                            painter = painterResource(R.drawable.ic_expand_more_24dp),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .size(24.dp)
                                .rotate(arrowRotation)
                        )
                    }
                    AnimatedVisibility(
                        visible = rulesExpanded,
                        enter = expandVertically(animationSpec = tween(220, easing = FastOutSlowInEasing)),
                        exit = shrinkVertically(animationSpec = tween(220, easing = FastOutSlowInEasing))
                    ) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f)
                        ) {
                            SettingsListItem(
                                icon = painterResource(R.drawable.ic_layers_24dp),
                                title = stringResource(R.string.routing_settings_domain_strategy),
                                entries = domainStrategies,
                                values = domainStrategies,
                                selectedValue = domainStrategy,
                                onSelected = onDomainStrategySelected,
                                enabled = !routingIsLoading
                            )
                        }
                    }
                }
            }

            if (rulesExpanded) {
                itemsIndexed(
                    items = rulesets,
                    key = { _, ruleset -> ruleset.id }
                ) { index, ruleset ->
                    ReorderableItem(reorderableState, key = ruleset.id, enabled = !routingIsLoading) { isDragging ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shadowElevation = if (isDragging) 4.dp else 0.dp
                        ) {
                            val dragHandleModifier = with(this@ReorderableItem) {
                                reorderableDragHandle(enabled = !routingIsLoading)
                            }
                            val ruleShape = when {
                                rulesets.size == 1 -> RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp, topStart = 0.dp, topEnd = 0.dp)
                                index == 0 -> RoundedCornerShape(0.dp)
                                index == rulesets.lastIndex -> RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp, topStart = 0.dp, topEnd = 0.dp)
                                else -> RoundedCornerShape(0.dp)
                            }
                            RoutingSettingsCard(
                                shape = ruleShape,
                                verticalPadding = 0.dp,
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)
                            ) {
                                if (index > 0) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(horizontal = 12.dp),
                                        thickness = 0.5.dp,
                                        color = MaterialTheme.colorScheme.outlineVariant
                                    )
                                }
                                RoutingRulesetItem(
                                    ruleset = ruleset,
                                    enabled = !routingIsLoading,
                                    dragHandleModifier = dragHandleModifier,
                                    onEdit = { onEditRule(index) },
                                    onEnabledChange = { checked ->
                                        val updated = ruleset.copy(enabled = checked)
                                        viewModel.update(index, updated)
                                    }
                                )
                            }
                        }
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
    dragHandleModifier: Modifier,
    onEdit: () -> Unit,
    onEnabledChange: (Boolean) -> Unit
) {
    val outboundTag = ruleset.outboundTag.orEmpty()
    val tagLabel: String
    val tagColor: Color
    val tagTextColor: Color
    when (outboundTag.lowercase()) {
        "direct" -> {
            tagLabel = "Direct"
            tagColor = Color(0xFF3DDC55)
            tagTextColor = Color(0xFF202124)
        }
        "proxy" -> {
            tagLabel = "Proxy"
            tagColor = Color(0xFFF38020)
            tagTextColor = Color(0xFF202124)
        }
        "block" -> {
            tagLabel = "Block"
            tagColor = Color(0xFFE5243B)
            tagTextColor = Color.White
        }
        else -> {
            tagLabel = outboundTag.ifBlank { "—" }
            tagColor = Color(0xFF9E9E9E)
            tagTextColor = Color(0xFF202124)
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            modifier = Modifier
                .width(60.dp)
                .then(dragHandleModifier),
            shape = CircleShape,
            color = tagColor
        ) {
            Text(
                text = tagLabel,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 5.dp),
                style = MaterialTheme.typography.labelMedium,
                color = tagTextColor,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(
            modifier = Modifier.weight(1f)
        ) {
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
            val domainIpInfo = (ruleset.domain ?: ruleset.ip ?: ruleset.process ?: ruleset.port)?.toString().orEmpty()
            if (domainIpInfo.isNotEmpty()) {
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = domainIpInfo,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        IconButton(
            onClick = onEdit,
            enabled = enabled,
            modifier = Modifier.size(48.dp)
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_edit_24dp),
                contentDescription = stringResource(R.string.acc_edit)
            )
        }
        Switch(
            checked = ruleset.enabled,
            onCheckedChange = onEnabledChange,
            enabled = enabled,
            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.onSecondary,
                checkedTrackColor = MaterialTheme.colorScheme.secondary
            )
        )
    }
}
