package dev.rxzone.one.ui.tv.assets

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.rxzone.one.AppConfig
import dev.rxzone.one.R
import dev.rxzone.one.dto.entities.AssetUrlCache
import dev.rxzone.one.ui.tv.compose.TvActionDialog
import dev.rxzone.one.ui.tv.compose.TvDeleteConfirmDialog
import dev.rxzone.one.ui.tv.compose.TvIconButton
import dev.rxzone.one.ui.tv.compose.dpadClickable
import dev.rxzone.one.ui.tv.compose.dpadFocusOutline
import dev.rxzone.one.ui.tv.compose.dpadOrderedFocusNavigation
import dev.rxzone.one.ui.tv.compose.dpadVerticalFocusNavigation
import dev.rxzone.one.ui.tv.compose.rememberDpadFocusTargets
import dev.rxzone.one.ui.tv.compose.requestFocusWhenReady
import dev.rxzone.one.ui.tv.settings.TvSettingsListDialog
import dev.rxzone.one.vm.AssetDownloadState
import dev.rxzone.one.vm.UserAssetUiState
import kotlinx.coroutines.launch

private enum class GeoControl { Header, Add, Download, Source, Details, Edit, Delete }
private enum class GeoPanel { Add, Source }

private class GeoAssetTargets {
    val details = FocusRequester()
    val edit = FocusRequester()
    val delete = FocusRequester()
}

@Composable
internal fun TvGeoAssetSection(
    uiState: UserAssetUiState,
    source: String,
    busy: Boolean,
    headerFocusRequester: FocusRequester,
    onMoveUpToToolbar: () -> Unit,
    onMoveDownToRouting: () -> Unit,
    onSetSource: (String) -> Unit,
    onDownload: () -> Unit,
    onAdd: (TvAddAssetAction) -> Unit,
    onEdit: (String) -> Unit,
    onDelete: suspend (AssetUrlCache) -> Boolean
) {
    val assets = uiState.assets
    val addFocus = remember { FocusRequester() }
    val downloadFocus = remember { FocusRequester() }
    val sourceFocus = remember { FocusRequester() }
    val ids = remember(assets) { assets.map { it.guid } }
    val targets = rememberDpadFocusTargets(ids, ::GeoAssetTargets)
    val scope = rememberCoroutineScope()
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    var expanded by rememberSaveable { mutableStateOf(false) }
    var panel by rememberSaveable { mutableStateOf<GeoPanel?>(null) }
    var deleteId by rememberSaveable { mutableStateOf<String?>(null) }
    var lastControl by rememberSaveable { mutableStateOf(GeoControl.Header) }
    var lastAsset by rememberSaveable { mutableStateOf<String?>(null) }
    var restoreFocus by remember { mutableStateOf(true) }
    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "tvGeoAssetArrow"
    )

    fun rowTarget(asset: AssetUrlCache, control: GeoControl): FocusRequester {
        val row = targets.getValue(asset.guid)
        return when (control) {
            GeoControl.Edit -> if (asset.canEdit()) row.edit else row.delete
            GeoControl.Delete -> row.delete
            else -> row.details
        }
    }

    fun track(control: GeoControl, assetId: String? = null) = Modifier.onFocusChanged {
        if (it.isFocused && windowFocused) {
            lastControl = control
            lastAsset = assetId
        }
    }

    suspend fun requestLastFocus() {
        if (!expanded) {
            requestFocusWhenReady(headerFocusRequester)
            return
        }
        val asset = assets.firstOrNull { it.guid == lastAsset }
        val target = when (lastControl) {
            GeoControl.Header -> headerFocusRequester
            GeoControl.Add -> addFocus
            GeoControl.Download -> downloadFocus
            GeoControl.Source -> sourceFocus
            else -> asset?.let { rowTarget(it, lastControl) } ?: sourceFocus
        }
        requestFocusWhenReady(target, headerFocusRequester)
    }

    LaunchedEffect(windowFocused, assets, expanded, panel, deleteId, restoreFocus) {
        if (!windowFocused) {
            restoreFocus = true
            return@LaunchedEffect
        }
        if (restoreFocus && panel == null && deleteId == null) {
            requestLastFocus()
            restoreFocus = false
        }
    }

    val headerOrder = listOf(headerFocusRequester, addFocus, downloadFocus)
    val rowOrders = remember(assets, targets) {
        assets.map { asset ->
            val row = targets.getValue(asset.guid)
            listOfNotNull(row.details, row.edit.takeIf { asset.canEdit() }, row.delete)
        }
    }

    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f)
                    .then(track(GeoControl.Header))
                    .dpadOrderedFocusNavigation(headerFocusRequester, headerOrder)
                    .dpadVerticalFocusNavigation(
                        onMoveUp = { onMoveUpToToolbar(); true },
                        onMoveDown = { addFocus.requestFocus(); true }
                    )
                    .dpadFocusOutline(headerFocusRequester)
                    .dpadClickable {
                        if (expanded) {
                            expanded = false
                            headerFocusRequester.requestFocus()
                        } else {
                            expanded = true
                        }
                    }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.asset_geo_files_sources), Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium)
                Text("⌄", Modifier.rotate(arrowRotation), style = MaterialTheme.typography.titleLarge)
            }
            TvIconButton(
                painterResource(R.drawable.ic_add_24dp),
                stringResource(R.string.menu_item_add_asset),
                { panel = GeoPanel.Add; lastControl = GeoControl.Add; restoreFocus = true },
                track(GeoControl.Add).dpadOrderedFocusNavigation(addFocus, headerOrder)
                    .dpadVerticalFocusNavigation(
                        onMoveUp = { headerFocusRequester.requestFocus(); true },
                        onMoveDown = { downloadFocus.requestFocus(); true }
                    ),
                addFocus,
                contentDescription = stringResource(R.string.acc_add_asset)
            )
            TvIconButton(
                painterResource(R.drawable.ic_cloud_download_24dp),
                stringResource(R.string.menu_item_download_file),
                { if (!busy) onDownload() },
                track(GeoControl.Download).dpadOrderedFocusNavigation(downloadFocus, headerOrder)
                    .dpadVerticalFocusNavigation(
                        onMoveUp = { addFocus.requestFocus(); true },
                        onMoveDown = { if (expanded) sourceFocus.requestFocus() else onMoveDownToRouting(); true }
                    ),
                downloadFocus,
                contentDescription = stringResource(R.string.acc_download_file)
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(animationSpec = tween(220, easing = FastOutSlowInEasing)),
            exit = shrinkVertically(animationSpec = tween(220, easing = FastOutSlowInEasing))
        ) {
            Column(Modifier.fillMaxWidth().focusProperties { canFocus = expanded }) {
                Column(
                    Modifier.fillMaxWidth()
                        .then(track(GeoControl.Source))
                        .dpadOrderedFocusNavigation(sourceFocus, listOf(sourceFocus))
                        .dpadVerticalFocusNavigation(
                            onMoveUp = { downloadFocus.requestFocus(); true },
                            onMoveDown = {
                                val first = assets.firstOrNull()
                                if (first != null) rowTarget(first, GeoControl.Details).requestFocus()
                                else onMoveDownToRouting()
                                true
                            }
                        )
                        .dpadFocusOutline(sourceFocus)
                        .dpadClickable { panel = GeoPanel.Source; lastControl = GeoControl.Source; restoreFocus = true }
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    Text(stringResource(R.string.asset_geo_files_sources), style = MaterialTheme.typography.bodyLarge)
                    Text(source, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                assets.forEachIndexed { index, asset ->
                    val row = targets.getValue(asset.guid)
                    val order = rowOrders[index]
                    @Composable
                    fun navigation(control: GeoControl): Modifier {
                        val target = rowTarget(asset, control)
                        return track(control, asset.guid)
                            .dpadOrderedFocusNavigation(target, order)
                            .dpadVerticalFocusNavigation(
                                onMoveUp = {
                                    if (index > 0) rowTarget(assets[index - 1], control).requestFocus()
                                    else sourceFocus.requestFocus()
                                    true
                                },
                                onMoveDown = {
                                    if (index < assets.lastIndex) rowTarget(assets[index + 1], control).requestFocus()
                                    else onMoveDownToRouting()
                                    true
                                }
                            )
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        AssetDetails(
                            asset,
                            uiState.fileMetadata[asset.guid],
                            uiState.installedSources[asset.assetUrl.remarks],
                            source,
                            uiState.downloadStates[asset.guid],
                            navigation(GeoControl.Details).weight(1f)
                                .dpadFocusOutline(rowTarget(asset, GeoControl.Details)).focusable()
                        )
                        if (asset.canEdit()) {
                            TvIconButton(
                                painterResource(R.drawable.ic_edit_24dp),
                                stringResource(R.string.action_edit),
                                { lastControl = GeoControl.Edit; lastAsset = asset.guid; restoreFocus = true; onEdit(asset.guid) },
                                navigation(GeoControl.Edit),
                                row.edit,
                                contentDescription = stringResource(R.string.acc_edit)
                            )
                        }
                        TvIconButton(
                            painterResource(R.drawable.ic_delete_24dp),
                            stringResource(R.string.action_delete),
                            { if (!busy) deleteId = asset.guid },
                            navigation(GeoControl.Delete),
                            row.delete,
                            contentDescription = stringResource(R.string.acc_delete)
                        )
                    }
                }
            }
        }
    }

    when (panel) {
        GeoPanel.Add -> TvActionDialog(TvAddAssetAction.entries, { stringResource(it.title) }, onSelected = {
            panel = null
            lastControl = GeoControl.Add
            restoreFocus = true
            onAdd(it)
        }, onDismiss = { panel = null; lastControl = GeoControl.Add; restoreFocus = true })
        GeoPanel.Source -> TvSettingsListDialog(
            title = stringResource(R.string.asset_geo_files_sources),
            options = AppConfig.GEO_FILES_SOURCES.map { it to it },
            selectedValue = source,
            onSelected = {
                panel = null
                lastControl = GeoControl.Source
                restoreFocus = true
                if (it != source) onSetSource(it)
            },
            onDismiss = { panel = null; lastControl = GeoControl.Source; restoreFocus = true }
        )
        null -> Unit
    }

    assets.firstOrNull { it.guid == deleteId }?.let { asset ->
        TvDeleteConfirmDialog(
            message = stringResource(R.string.confirm_delete_asset_file),
            itemName = asset.assetUrl.remarks,
            onDismiss = { deleteId = null; lastControl = GeoControl.Delete; lastAsset = asset.guid; restoreFocus = true },
            onConfirm = {
                val index = assets.indexOf(asset)
                val neighbor = assets.getOrNull(index + 1) ?: assets.getOrNull(index - 1)
                deleteId = null
                scope.launch {
                    val deleted = onDelete(asset)
                    if (deleted) {
                        lastControl = if (neighbor == null) GeoControl.Source else GeoControl.Delete
                        lastAsset = neighbor?.guid
                    } else {
                        lastControl = GeoControl.Delete
                        lastAsset = asset.guid
                    }
                    restoreFocus = true
                }
            }
        )
    }
}
