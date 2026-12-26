package dev.rxzone.one.ui.mobile

import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.rxzone.one.R
import dev.rxzone.one.dto.entities.AssetUrlCache
import dev.rxzone.one.util.assetSourceDisplay
import dev.rxzone.one.vm.AssetDownloadState
import dev.rxzone.one.vm.AssetFileMetadata
import java.text.SimpleDateFormat
import java.util.Date

@Composable
internal fun UserAssetItem(
    item: AssetUrlCache,
    fileMetadata: AssetFileMetadata?,
    installedSource: String?,
    selectedGeoSource: String,
    downloadState: AssetDownloadState?,
    onEdit: () -> Unit,
    onDeleteClick: () -> Unit,
    onCancelDownload: () -> Unit
) {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val isDownloading = downloadState is AssetDownloadState.Downloading
    val propertiesText = if (fileMetadata != null) {
        val fileSize = Formatter.formatFileSize(context, fileMetadata.length)
        val skeleton = if (DateFormat.is24HourFormat(context)) "yMMMdHm" else "yMMMdhm"
        val formattedDate = SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, skeleton), locale)
            .format(Date(fileMetadata.lastModified))
        "$fileSize  •  $formattedDate"
    } else {
        stringResource(R.string.msg_file_not_found)
    }
    val showEditButton = item.assetUrl.locked != true && item.assetUrl.url != "file"
    val sourceDisplay = assetSourceDisplay(item.assetUrl.remarks, installedSource, selectedGeoSource)
    val showInstalledStatus = fileMetadata != null &&
        downloadState !is AssetDownloadState.Downloading &&
        downloadState != AssetDownloadState.Checking &&
        downloadState != AssetDownloadState.Failed

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_file_24dp),
            contentDescription = null,
            modifier = Modifier
                .padding(start = 4.dp, end = 8.dp)
                .size(22.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 6.dp)
        ) {
            Text(
                text = item.assetUrl.remarks,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = propertiesText,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            sourceDisplay?.let { display ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = when (display.label) {
                            "Local file" -> stringResource(R.string.asset_source_local_file)
                            "Built-in" -> stringResource(R.string.asset_source_built_in)
                            else -> display.label
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (display.differsFromSelected && downloadState !is AssetDownloadState.Downloading && downloadState != AssetDownloadState.Checking) {
                        Spacer(Modifier.size(6.dp))
                        Text(
                            stringResource(R.string.asset_source_differs_from_selected),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFFF9800)
                        )
                    }
                }
            }
            when (val state = downloadState) {
                is AssetDownloadState.Downloading -> {
                    Spacer(modifier = Modifier.height(4.dp))
                    if (state.percent == null) {
                        LinearProgressIndicator(
                            Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            color = MaterialTheme.colorScheme.secondary
                        )
                        Text(
                            stringResource(R.string.asset_downloaded_mb, state.bytesRead / 1048576f),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        val progress by animateFloatAsState(
                            targetValue = state.percent / 100f,
                            animationSpec = tween(durationMillis = 300, easing = FastOutSlowInEasing),
                            label = "assetDownloadProgress"
                        )
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            color = MaterialTheme.colorScheme.secondary
                        )
                        Text(
                            stringResource(R.string.asset_download_percent, state.percent),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                AssetDownloadState.Checking -> Text(
                    stringResource(R.string.asset_download_checking),
                    style = MaterialTheme.typography.bodySmall
                )
                AssetDownloadState.Failed -> Text(
                    stringResource(R.string.asset_download_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
                AssetDownloadState.Completed, null -> Unit
            }
        }

        if (showInstalledStatus) {
            Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = Color(0xFF4CAF50)
            )
        }
        if (showEditButton) {
            IconButton(onClick = onEdit, enabled = !isDownloading) {
                Icon(
                    painter = painterResource(R.drawable.ic_edit_24dp),
                    contentDescription = stringResource(R.string.acc_edit),
                    modifier = Modifier.size(22.dp)
                )
            }
        }
        if (isDownloading) {
            IconButton(onClick = onCancelDownload) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.action_cancel),
                    modifier = Modifier.size(22.dp),
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
        IconButton(onClick = onDeleteClick, enabled = !isDownloading) {
            Icon(
                painter = painterResource(R.drawable.ic_delete_24dp),
                contentDescription = stringResource(R.string.acc_delete),
                modifier = Modifier.size(22.dp)
            )
        }
    }
}
