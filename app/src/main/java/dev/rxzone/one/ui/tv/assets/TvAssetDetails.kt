package dev.rxzone.one.ui.tv.assets

import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.rxzone.one.AppConfig
import dev.rxzone.one.R
import dev.rxzone.one.dto.entities.AssetUrlCache
import dev.rxzone.one.util.assetSourceDisplay
import dev.rxzone.one.vm.AssetDownloadState
import dev.rxzone.one.vm.AssetFileMetadata
import java.text.SimpleDateFormat
import java.util.Date

internal enum class TvAddAssetAction(@StringRes val title: Int) {
    File(R.string.menu_item_add_file), Url(R.string.menu_item_add_url), QRCode(R.string.menu_item_scan_qrcode)
}

internal fun AssetUrlCache.canEdit() = assetUrl.locked != true && assetUrl.url != "file"

@Composable
internal fun AssetDetails(asset: AssetUrlCache, metadata: AssetFileMetadata?, installedSource: String?, selectedSource: String,
    downloadState: AssetDownloadState?, modifier: Modifier) {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val description = if (metadata == null) stringResource(R.string.msg_file_not_found) else remember(context, locale, metadata) {
        val size = Formatter.formatFileSize(context, metadata.length)
        val skeleton = if (DateFormat.is24HourFormat(context)) "yMMMdHm" else "yMMMdhm"
        val date = SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, skeleton), locale).format(Date(metadata.lastModified))
        "$size  •  $date"
    }
    val sourceDisplay = assetSourceDisplay(asset.assetUrl.remarks, installedSource, selectedSource)
    Column(modifier.semantics(mergeDescendants = true) {}.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(asset.assetUrl.remarks, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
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
                    Text(stringResource(R.string.asset_source_differs_from_selected),
                        style = MaterialTheme.typography.bodySmall, color = Color(0xFFFF9800), modifier = Modifier.padding(start = 6.dp))
                }
            }
        }
        when (val state = downloadState) {
            is AssetDownloadState.Downloading -> {
                if (state.percent == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
                    Text(stringResource(R.string.asset_downloaded_mb, state.bytesRead / 1048576f), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    val progress by animateFloatAsState(targetValue = state.percent / 100f,
                        animationSpec = tween(durationMillis = 300, easing = FastOutSlowInEasing), label = "tvAssetDownloadProgress")
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                    Text(stringResource(R.string.asset_download_percent, state.percent), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            AssetDownloadState.Checking -> Text(stringResource(R.string.asset_download_checking), style = MaterialTheme.typography.bodySmall)
            AssetDownloadState.Completed -> Text(stringResource(R.string.asset_download_completed), style = MaterialTheme.typography.bodySmall)
            AssetDownloadState.Failed -> Text(stringResource(R.string.asset_download_failed), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            null -> Unit
        }
    }
}
