package dev.rxzone.one.ui.mobile

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rxzone.one.AppConfig
import dev.rxzone.one.R
import dev.rxzone.one.dto.entities.AssetUrlItem
import dev.rxzone.one.extension.toast
import dev.rxzone.one.extension.toastError
import dev.rxzone.one.extension.toastSuccess
import dev.rxzone.one.handler.MmkvManager
import dev.rxzone.one.helper.QRCodeScanContract
import dev.rxzone.one.ui.mobile.base.HelperBaseComponentActivity
import dev.rxzone.one.ui.mobile.compose.AppTopBar
import dev.rxzone.one.ui.mobile.compose.NavigationBarsBottomPadding
import dev.rxzone.one.ui.mobile.compose.verticalScrollbar
import dev.rxzone.one.util.LogUtil
import dev.rxzone.one.util.Utils
import dev.rxzone.one.vm.UserAssetUiState
import dev.rxzone.one.vm.UserAssetViewModel
import java.io.File

private enum class RoutingDataAddAction(@StringRes val labelRes: Int) {
    AddFile(R.string.routing_settings_add_asset_file),
    AddUrl(R.string.routing_settings_add_asset_url),
    ScanQr(R.string.routing_settings_scan_asset_qr)
}

class RoutingDataActivity : HelperBaseComponentActivity() {
    private val assetViewModel: UserAssetViewModel by viewModels()
    private val extDir by lazy { File(Utils.userAssetPath(this)) }
    private val assetQrScanner = registerForActivityResult(QRCodeScanContract()) { url ->
        if (url != null) importAsset(url)
    }

    @Composable
    override fun ScreenContent() {
        val assetUiState by assetViewModel.uiState.collectAsStateWithLifecycle()
        val assetSource by assetViewModel.geoFilesSource.collectAsStateWithLifecycle()
        val assetBusy by assetViewModel.isLoading.collectAsStateWithLifecycle()

        RoutingDataScreen(
            uiState = assetUiState,
            geoFilesSource = assetSource,
            assetIsLoading = assetBusy,
            onBackClick = { finish() },
            onAddAssetFile = ::showAssetFileChooser,
            onAddAssetUrl = { startActivity(Intent(this, UserAssetUrlActivity::class.java)) },
            onScanAssetQr = { assetQrScanner.launch(Unit) },
            onDownloadGeoAssets = { assetViewModel.downloadGeoFilesAndRefresh(extDir) },
            onGeoSourceSelected = { assetViewModel.setGeoFilesSource(it, extDir) },
            onEditAsset = { guid ->
                startActivity(Intent(this, UserAssetUrlActivity::class.java).putExtra("assetId", guid))
            },
            onRemoveAsset = { guid, name -> assetViewModel.removeAsset(guid, name, extDir) },
            onCancelDownload = { guid -> assetViewModel.cancelDownload(guid) }
        )
    }

    override fun onResume() {
        super.onResume()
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
private fun RoutingDataScreen(
    uiState: UserAssetUiState,
    geoFilesSource: String,
    assetIsLoading: Boolean,
    onBackClick: () -> Unit,
    onAddAssetFile: () -> Unit,
    onAddAssetUrl: () -> Unit,
    onScanAssetQr: () -> Unit,
    onDownloadGeoAssets: () -> Unit,
    onGeoSourceSelected: (String) -> Unit,
    onEditAsset: (String) -> Unit,
    onRemoveAsset: (String, String) -> Unit,
    onCancelDownload: (String) -> Unit
) {
    var expanded by rememberSaveable { mutableStateOf(true) }
    var showAddMenu by remember { mutableStateOf(false) }
    val lazyListState = rememberLazyListState()

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.routing_data_title),
                titleMaxLines = 1,
                titleOverflow = TextOverflow.Ellipsis,
                onBackClick = onBackClick,
                isLoading = assetIsLoading,
                actions = {
                    Box {
                        IconButton(onClick = { showAddMenu = true }, enabled = !assetIsLoading) {
                            Icon(
                                painterResource(R.drawable.ic_add_24dp),
                                contentDescription = stringResource(R.string.acc_add_rule)
                            )
                        }
                        DropdownMenu(
                            expanded = showAddMenu,
                            onDismissRequest = { showAddMenu = false }
                        ) {
                            RoutingDataAddAction.entries.forEach { action ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(action.labelRes)) },
                                    enabled = !assetIsLoading,
                                    onClick = {
                                        showAddMenu = false
                                        when (action) {
                                            RoutingDataAddAction.AddFile -> onAddAssetFile()
                                            RoutingDataAddAction.AddUrl -> onAddAssetUrl()
                                            RoutingDataAddAction.ScanQr -> onScanAssetQr()
                                        }
                                    }
                                )
                            }
                        }
                    }
                    IconButton(onClick = onDownloadGeoAssets, enabled = !assetIsLoading) {
                        Icon(
                            painterResource(R.drawable.ic_cloud_download_24dp),
                            contentDescription = stringResource(R.string.acc_download_file)
                        )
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
            item(key = "routing_assets") {
                MobileGeoAssetSection(
                    uiState = uiState,
                    geoFilesSource = geoFilesSource,
                    geoFilesSourcesList = AppConfig.GEO_FILES_SOURCES,
                    expanded = expanded,
                    onExpandedChange = { expanded = it },
                    onGeoSourceSelected = onGeoSourceSelected,
                    onEditAsset = onEditAsset,
                    onRemoveAsset = onRemoveAsset,
                    onCancelDownload = onCancelDownload
                )
            }
        }
    }
}
