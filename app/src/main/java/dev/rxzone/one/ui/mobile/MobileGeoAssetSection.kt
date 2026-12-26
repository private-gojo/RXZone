package dev.rxzone.one.ui.mobile

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.rxzone.one.R
import dev.rxzone.one.vm.UserAssetUiState
import dev.rxzone.one.ui.mobile.compose.DeleteConfirmDialog
import dev.rxzone.one.ui.mobile.compose.ItemDivider
import dev.rxzone.one.ui.mobile.compose.SettingsListItem

private enum class GeoAssetAddAction(val label: Int) {
    File(R.string.menu_item_add_file),
    Url(R.string.menu_item_add_url),
    QRCode(R.string.menu_item_scan_qrcode)
}

@Composable
internal fun MobileGeoAssetSection(
    uiState: UserAssetUiState,
    geoFilesSource: String,
    geoFilesSourcesList: List<String>,
    isLoading: Boolean,
    onGeoSourceSelected: (String) -> Unit,
    onAddFileClick: () -> Unit,
    onAddUrlClick: () -> Unit,
    onAddQrcodeClick: () -> Unit,
    onDownloadClick: () -> Unit,
    onEditAsset: (String) -> Unit,
    onRemoveAsset: (String, String) -> Unit
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var showAddMenu by rememberSaveable { mutableStateOf(false) }
    var deleteGuid by rememberSaveable { mutableStateOf<String?>(null) }
    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "geoAssetSectionArrow"
    )

    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { expanded = !expanded }, modifier = Modifier.weight(1f)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Geo Source", modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium)
                }
            }
            androidx.compose.foundation.layout.Box {
                IconButton(onClick = { showAddMenu = true }) {
                    Icon(painterResource(R.drawable.ic_add_24dp), contentDescription = stringResource(R.string.acc_add_asset))
                }
                DropdownMenu(expanded = showAddMenu, onDismissRequest = { showAddMenu = false }) {
                    GeoAssetAddAction.entries.forEach { action ->
                        DropdownMenuItem(
                            text = { Text(stringResource(action.label)) },
                            onClick = {
                                showAddMenu = false
                                when (action) {
                                    GeoAssetAddAction.File -> onAddFileClick()
                                    GeoAssetAddAction.Url -> onAddUrlClick()
                                    GeoAssetAddAction.QRCode -> onAddQrcodeClick()
                                }
                            }
                        )
                    }
                }
            }
            IconButton(onClick = onDownloadClick, enabled = !isLoading) {
                Icon(painterResource(R.drawable.ic_cloud_download_24dp), contentDescription = stringResource(R.string.acc_download_file))
            }
            IconButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "⌃" else "⌄", modifier = Modifier.rotate(arrowRotation), style = MaterialTheme.typography.titleLarge)
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(animationSpec = tween(220, easing = FastOutSlowInEasing)),
            exit = shrinkVertically(animationSpec = tween(220, easing = FastOutSlowInEasing))
        ) {
            Column(Modifier.fillMaxWidth()) {
                SettingsListItem(
                    title = "Geo file asset (optional)",
                    entries = geoFilesSourcesList,
                    values = geoFilesSourcesList,
                    selectedValue = geoFilesSource,
                    onSelected = onGeoSourceSelected
                )
                uiState.assets.forEach { asset ->
                    UserAssetItem(
                        item = asset,
                        fileMetadata = uiState.fileMetadata[asset.guid],
                        installedSource = uiState.installedSources[asset.assetUrl.remarks],
                        selectedGeoSource = geoFilesSource,
                        downloadState = uiState.downloadStates[asset.guid],
                        onEdit = { onEditAsset(asset.guid) },
                        onDeleteClick = { deleteGuid = asset.guid }
                    )
                    ItemDivider()
                }
            }
        }
    }

    uiState.assets.firstOrNull { it.guid == deleteGuid }?.let { asset ->
        DeleteConfirmDialog(
            message = stringResource(R.string.confirm_delete_asset_file),
            itemName = asset.assetUrl.remarks,
            onConfirm = {
                deleteGuid = null
                onRemoveAsset(asset.guid, asset.assetUrl.remarks)
            },
            onDismiss = { deleteGuid = null }
        )
    }
}
