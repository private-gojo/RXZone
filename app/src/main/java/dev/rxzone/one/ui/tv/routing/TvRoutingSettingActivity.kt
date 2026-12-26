package dev.rxzone.one.ui.tv.routing

import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import dev.rxzone.one.R
import dev.rxzone.one.enums.RoutingType
import dev.rxzone.one.extension.toast
import dev.rxzone.one.ui.mobile.base.HelperBaseComponentActivity
import dev.rxzone.one.ui.tv.assets.TvAddAssetAction
import dev.rxzone.one.ui.tv.assets.TvGeoAssetSection
import dev.rxzone.one.ui.tv.assets.TvUserAssetUrlActivity
import dev.rxzone.one.ui.tv.scanner.TvQrScanContract
import dev.rxzone.one.util.Utils
import dev.rxzone.one.vm.RoutingSettingsViewModel
import dev.rxzone.one.vm.UserAssetViewModel
import java.io.File
import kotlinx.coroutines.launch

class TvRoutingSettingActivity : HelperBaseComponentActivity() {
    private val viewModel: RoutingSettingsViewModel by viewModels()
    private val assetViewModel: UserAssetViewModel by viewModels()
    private val extDir by lazy { File(Utils.userAssetPath(this)) }
    private val assetQrScanner = registerForActivityResult(TvQrScanContract()) { url ->
        if (url != null) {
            if (Utils.isValidUrl(url)) openSourceEditor(scannedUrl = url)
            else toast(R.string.toast_invalid_url)
        }
    }
    private val qrScanner = registerForActivityResult(TvQrScanContract()) { result ->
        if (result != null) viewModel.importRulesets(result)
    }
    private var editorNavigation by mutableStateOf(RoutingEditorNavigation.Idle)
    private val editorLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        editorNavigation = RoutingEditorNavigation.Returned
    }

    override fun onResume() {
        super.onResume()
        viewModel.reloadInBackground()
        assetViewModel.reload(extDir)
    }

    @Composable
    override fun ScreenContent() {
        val rules by viewModel.rulesetsFlow.collectAsStateWithLifecycle()
        val loading by viewModel.isLoading.collectAsStateWithLifecycle()
        val strategy by viewModel.domainStrategy.collectAsStateWithLifecycle()
        val assetState by assetViewModel.uiState.collectAsStateWithLifecycle()
        val assetSource by assetViewModel.geoFilesSource.collectAsStateWithLifecycle()
        val assetBusy by assetViewModel.isLoading.collectAsStateWithLifecycle()
        TvRoutingSettingScreen(rules, loading, strategy, editorNavigation, { editorNavigation = RoutingEditorNavigation.Idle }, ::dispatch) { header, moveUp, moveDown ->
            TvGeoAssetSection(
                uiState = assetState,
                source = assetSource,
                busy = assetBusy,
                headerFocusRequester = header,
                onMoveUpToToolbar = moveUp,
                onMoveDownToRouting = moveDown,
                onSetSource = { assetViewModel.setGeoFilesSource(it, extDir) },
                onDownload = { assetViewModel.downloadGeoFilesAndRefresh(extDir) },
                onAdd = ::addAsset,
                onEdit = { openSourceEditor(assetId = it) },
                onDelete = { asset ->
                    assetViewModel.removeAsset(asset.guid, asset.assetUrl.remarks, extDir).join()
                    assetViewModel.uiState.value.assets.none { it.guid == asset.guid }
                }
            )
        }
    }

    private fun addAsset(action: TvAddAssetAction) {
        when (action) {
            TvAddAssetAction.File -> launchFileChooser { uri -> uri?.let { assetViewModel.importLocalAsset(it, extDir) } }
            TvAddAssetAction.Url -> openSourceEditor()
            TvAddAssetAction.QRCode -> assetQrScanner.launch(Unit)
        }
    }

    private fun openSourceEditor(assetId: String? = null, scannedUrl: String? = null) {
        startActivity(Intent(this, TvUserAssetUrlActivity::class.java)
            .putExtra(TvUserAssetUrlActivity.EXTRA_ASSET_ID, assetId)
            .putExtra(TvUserAssetUrlActivity.EXTRA_SCANNED_URL, scannedUrl))
    }

    private fun dispatch(action: TvRoutingListAction) {
        when (action) {
            TvRoutingListAction.Back -> finish()
            TvRoutingListAction.Add -> afterEdits { openEditor(null) }
            is TvRoutingListAction.Edit -> afterEdits { openEditor(action.id) }
            is TvRoutingListAction.Enable -> viewModel.setRuleEnabled(action.id, action.enabled)
            is TvRoutingListAction.Delete -> viewModel.removeRule(action.id)
            is TvRoutingListAction.Move -> viewModel.moveRule(action.id, action.offset)
            is TvRoutingListAction.Strategy -> viewModel.setDomainStrategy(action.value)
            is TvRoutingListAction.Preset -> afterEdits { viewModel.importPredefined(action.preset.type) }
            TvRoutingListAction.ImportClipboard -> afterEdits { viewModel.importFromClipboard() }
            TvRoutingListAction.ExportClipboard -> afterEdits { viewModel.exportToClipboard() }
            TvRoutingListAction.ImportQrCode -> afterEdits { qrScanner.launch(Unit) }
        }
    }

    private fun afterEdits(action: () -> Unit) {
        if (viewModel.isLoading.value) return
        lifecycleScope.launch {
            viewModel.awaitRuleEdits()
            if (!viewModel.isLoading.value && !isFinishing) action()
        }
    }

    private fun openEditor(id: String?) {
        if (editorNavigation == RoutingEditorNavigation.Editing) return
        editorNavigation = RoutingEditorNavigation.Editing
        editorLauncher.launch(TvRoutingEditActivity.createIntent(this, id))
    }
}

internal enum class RoutingEditorNavigation { Idle, Editing, Returned }

internal sealed interface TvRoutingListAction {
    data object Back : TvRoutingListAction
    data object Add : TvRoutingListAction
    data class Edit(val id: String) : TvRoutingListAction
    data class Enable(val id: String, val enabled: Boolean) : TvRoutingListAction
    data class Delete(val id: String) : TvRoutingListAction
    data class Move(val id: String, val offset: Int) : TvRoutingListAction
    data class Strategy(val value: String) : TvRoutingListAction
    data class Preset(val preset: TvRoutingPreset) : TvRoutingListAction
    data object ImportClipboard : TvRoutingListAction
    data object ImportQrCode : TvRoutingListAction
    data object ExportClipboard : TvRoutingListAction
}

internal enum class TvRoutingPreset(val type: RoutingType, @StringRes val label: Int) {
    ChinaWhitelist(RoutingType.WHITE, R.string.routing_preset_china_whitelist),
    ChinaBlacklist(RoutingType.BLACK, R.string.routing_preset_china_blacklist),
    Global(RoutingType.GLOBAL, R.string.routing_preset_global),
    IranWhitelist(RoutingType.WHITE_IRAN, R.string.routing_preset_iran_whitelist),
    RussiaWhitelist(RoutingType.WHITE_RUSSIA, R.string.routing_preset_russia_whitelist)
}
