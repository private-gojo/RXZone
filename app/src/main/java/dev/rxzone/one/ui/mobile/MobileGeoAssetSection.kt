package dev.rxzone.one.ui.mobile

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.rxzone.one.R
import dev.rxzone.one.vm.UserAssetUiState
import dev.rxzone.one.ui.mobile.compose.DeleteConfirmDialog
import dev.rxzone.one.ui.mobile.compose.ItemDivider
import dev.rxzone.one.ui.mobile.compose.SelectListDialog

@Composable
internal fun MobileGeoAssetSection(
    uiState: UserAssetUiState,
    geoFilesSource: String,
    geoFilesSourcesList: List<String>,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onGeoSourceSelected: (String) -> Unit,
    onEditAsset: (String) -> Unit,
    onRemoveAsset: (String, String) -> Unit,
    onCancelDownload: (String) -> Unit
) {
    var showSourceDialog by rememberSaveable { mutableStateOf(false) }
    var deleteGuid by rememberSaveable { mutableStateOf<String?>(null) }
    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "geoAssetSectionArrow"
    )

    RoutingSettingsCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onExpandedChange(!expanded) }
                .padding(vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RoutingSettingsAccent()
            Text(
                text = stringResource(R.string.routing_assets_title),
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
            visible = expanded,
            enter = expandVertically(animationSpec = tween(220, easing = FastOutSlowInEasing)),
            exit = shrinkVertically(animationSpec = tween(220, easing = FastOutSlowInEasing))
        ) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f))
                        .clickable { showSourceDialog = true }
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_globe_location_pin_24dp),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.size(8.dp))
                    Text(
                        text = geoFilesSource,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                uiState.assets.forEach { asset ->
                    UserAssetItem(
                        item = asset,
                        fileMetadata = uiState.fileMetadata[asset.guid],
                        installedSource = uiState.installedSources[asset.assetUrl.remarks],
                        selectedGeoSource = geoFilesSource,
                        downloadState = uiState.downloadStates[asset.guid],
                        onEdit = { onEditAsset(asset.guid) },
                        onDeleteClick = { deleteGuid = asset.guid },
                        onCancelDownload = { onCancelDownload(asset.guid) }
                    )
                    ItemDivider()
                }
            }
        }
    }

    if (showSourceDialog) {
        SelectListDialog(
            title = stringResource(R.string.geo_assets_title),
            options = geoFilesSourcesList,
            optionText = { it },
            selectedOption = geoFilesSource,
            onSelected = {
                showSourceDialog = false
                onGeoSourceSelected(it)
            },
            onDismiss = { showSourceDialog = false },
            showRadio = true
        )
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
