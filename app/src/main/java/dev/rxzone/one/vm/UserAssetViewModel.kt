package dev.rxzone.one.vm

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.viewModelScope
import dev.rxzone.one.AppConfig
import dev.rxzone.one.R
import dev.rxzone.one.dto.UrlContentRequest
import dev.rxzone.one.dto.entities.AssetUrlCache
import dev.rxzone.one.dto.entities.AssetUrlItem
import dev.rxzone.one.extension.concatUrl
import dev.rxzone.one.handler.MmkvManager
import dev.rxzone.one.handler.SettingsManager
import dev.rxzone.one.util.HttpUtil
import dev.rxzone.one.util.GeoAssetValidator
import dev.rxzone.one.util.BUILT_IN_ASSET_SOURCE
import dev.rxzone.one.util.LOCAL_ASSET_SOURCE
import dev.rxzone.one.util.assetSourcePreferenceKey
import dev.rxzone.one.util.sourceLabelForAssetUrl
import dev.rxzone.one.util.LogUtil
import dev.rxzone.one.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call

internal data class AssetFileMetadata(val length: Long, val lastModified: Long)

private class AssetDownloadControl {
    val cancelled = AtomicBoolean(false)
    val call = AtomicReference<Call?>(null)
    var installStarted = false
}

private enum class AssetDownloadOutcome { Success, Failed, Cancelled }

internal sealed class AssetDownloadState {
    data class Downloading(val percent: Int?, val bytesRead: Long) : AssetDownloadState()
    data object Checking : AssetDownloadState()
    data object Completed : AssetDownloadState()
    data object Failed : AssetDownloadState()
}

internal data class UserAssetUiState(
    val assets: List<AssetUrlCache> = emptyList(),
    val fileMetadata: Map<String, AssetFileMetadata> = emptyMap(),
    val downloadStates: Map<String, AssetDownloadState> = emptyMap(),
    val installedSources: Map<String, String> = emptyMap()
)

class UserAssetViewModel(application: Application) : BaseViewModel(application) {
    private val builtInGeoFiles = listOf(AppConfig.GEOSITE_DAT, AppConfig.GEOIP_DAT, AppConfig.GEOIP_ONLY_CN_PRIVATE_DAT)

    private val _uiState = MutableStateFlow(UserAssetUiState())
    internal val uiState: StateFlow<UserAssetUiState> = _uiState.asStateFlow()

    private val _geoFilesSource = MutableStateFlow(loadGeoFilesSource())
    val geoFilesSource: StateFlow<String> = _geoFilesSource.asStateFlow()

    private var reloadJob: Job? = null
    private val activeDownloads = ConcurrentHashMap<String, AssetDownloadControl>()

    internal var downloadFile: (
        UrlContentRequest,
        File,
        ((Long, Long?) -> Unit)?,
        ((Call) -> Unit)?
    ) -> Boolean = { request, target, progress, onCall ->
        HttpUtil.downloadToFile(request, target, progress, onCall)
    }

    fun cancelDownload(guid: String): Boolean {
        val control = activeDownloads[guid] ?: return false
        synchronized(control) {
            if (control.installStarted) return false
            control.cancelled.set(true)
            control.call.get()?.cancel()
        }
        return true
    }

    private fun loadGeoFilesSource(): String {
        return MmkvManager.decodeSettingsString(AppConfig.PREF_GEO_FILES_SOURCES) ?: AppConfig.GEO_FILES_SOURCES.first()
    }

    fun setGeoFilesSource(source: String, extDir: File) {
        MmkvManager.encodeSettings(AppConfig.PREF_GEO_FILES_SOURCES, source)
        _geoFilesSource.value = source
        reload(source, extDir)
    }

    fun reload(extDir: File): Job {
        return reload(_geoFilesSource.value, extDir)
    }

    fun reload(geoFilesSource: String, extDir: File): Job {
        reloadJob?.cancel()
        return viewModelScope.launch(Dispatchers.IO) {
            val snapshot = buildAssetList(MmkvManager.decodeAssetUrls(), geoFilesSource)
            val files = extDir.listFiles().orEmpty().associateBy { it.name }
            val metadata = snapshot.mapNotNull { asset ->
                files[asset.assetUrl.remarks]?.let { file ->
                    asset.guid to AssetFileMetadata(file.length(), file.lastModified())
                }
            }.toMap()
            val installedSources = snapshot.mapNotNull { asset ->
                val filename = asset.assetUrl.remarks
                if (files[filename] == null) return@mapNotNull null
                MmkvManager.decodeSettingsString(assetSourcePreferenceKey(filename))
                    ?.takeIf { it.isNotBlank() }
                    ?.let { filename to it }
            }.toMap()
            ensureActive()
            _uiState.update { it.copy(assets = snapshot, fileMetadata = metadata, installedSources = installedSources) }
        }.also { reloadJob = it }
    }

    fun initAssets(extDir: File): Job {
        return viewModelScope.launch(Dispatchers.IO) {
            SettingsManager.initAssets(app, app.assets) { filename ->
                recordInstalledSource(filename, BUILT_IN_ASSET_SOURCE)
            }
            reload(_geoFilesSource.value, extDir).join()
        }
    }

    fun removeAsset(guid: String, name: String, extDir: File): Job {
        return viewModelScope.launch(Dispatchers.IO) {
            extDir.listFiles()?.find { it.name == name }?.delete()
            MmkvManager.removeAssetUrl(guid)
            initAssets(extDir).join()
        }
    }

    fun importLocalAsset(uri: Uri, extDir: File) {
        if (isLoading.value) return
        launchLoading {
            val error = withContext(Dispatchers.IO) {
                try {
                    val resolver = app.contentResolver
                    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }?.takeIf(::isLocalAssetFileName) ?: return@withContext R.string.toast_asset_copy_failed
                    if (MmkvManager.decodeAssetUrls().any { it.assetUrl.remarks == name }) {
                        return@withContext R.string.msg_remark_is_duplicate
                    }

                    val temp = File.createTempFile("asset-", ".tmp", extDir)
                    try {
                        val input = resolver.openInputStream(uri) ?: throw IOException("No asset input stream")
                        input.use { stream -> temp.outputStream().use { stream.copyTo(it) } }
                        ensureActive()

                        val id = Utils.getUuid()
                        val item = AssetUrlItem(name, "file")
                        var installed = false
                        try {
                            MmkvManager.encodeAsset(id, item)
                            installed = MmkvManager.decodeAsset(id) == item && replaceAssetFile(temp, extDir.resolve(name))
                            if (!installed) throw IOException("Unable to install local asset")
                            recordInstalledSource(name, LOCAL_ASSET_SOURCE)
                        } finally {
                            if (!installed) MmkvManager.removeAssetUrl(id)
                        }
                    } finally {
                        temp.delete()
                    }
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Failed to import local asset", e)
                    R.string.toast_asset_copy_failed
                }
            }
            when (error) {
                null -> {
                    reload(extDir).join()
                    toastSuccess(R.string.toast_success)
                }
                R.string.msg_remark_is_duplicate -> toast(error)
                else -> toastError(error)
            }
        }
    }

    fun downloadGeoFilesAndRefresh(extDir: File) {
        toast(R.string.msg_downloading_content)
        launchLoading {
            val currentSource = _geoFilesSource.value
            reload(currentSource, extDir).join()

            val proxyUsername = SettingsManager.getSocksUsername()
            val proxyPassword = SettingsManager.getSocksPassword()
            val httpPort = SettingsManager.getHttpPort()

            val result = withContext(Dispatchers.IO) {
                downloadGeoFiles(extDir, httpPort, proxyUsername, proxyPassword)
            }

            if (result.successCount > 0) {
                toast(
                    getQuantityString(
                        R.plurals.title_update_asset_count,
                        result.successCount,
                        result.successCount
                    )
                )
            } else if (result.failureCount > 0 || result.cancelledCount == 0) {
                toastError(R.string.toast_failure)
            }

            reload(currentSource, extDir).join()
        }
    }

    internal fun buildAssetList(
        decodedAssets: List<AssetUrlCache>?,
        geoFilesSource: String
    ): List<AssetUrlCache> {
        val savedAssets = decodedAssets ?: emptyList()
        val builtInItems = builtInGeoFiles
            .filter { geoFile -> savedAssets.none { it.assetUrl.remarks == geoFile } }
            .map {
                AssetUrlCache(
                    // Built-in rows have no persisted GUID; keep their UI identity across reloads.
                    "builtin:$it",
                    AssetUrlItem(
                        it,
                        String.format(AppConfig.GITHUB_DOWNLOAD_URL, geoFilesSource).concatUrl(it),
                        locked = true
                    )
                )
            }
        // Force update URL for geoip-only-cn-private.dat
        return (builtInItems + savedAssets).map { cache ->
            if (cache.assetUrl.remarks == AppConfig.GEOIP_ONLY_CN_PRIVATE_DAT) {
                cache.copy(
                    assetUrl = cache.assetUrl.copy(
                        url = AppConfig.GEOIP_ONLY_CN_PRIVATE_URL
                    )
                )
            } else {
                cache
            }
        }
    }

    suspend fun downloadGeoFiles(
        extDir: File,
        httpPort: Int,
        proxyUsername: String? = null,
        proxyPassword: String? = null,
        onProgress: (suspend (String) -> Unit)? = null
    ): GeoDownloadResult = downloadGeoFiles(
        uiState.value.assets,
        extDir,
        httpPort,
        proxyUsername,
        proxyPassword,
        onProgress
    )

    internal suspend fun downloadGeoFiles(
        snapshot: List<AssetUrlCache>,
        extDir: File,
        httpPort: Int,
        proxyUsername: String? = null,
        proxyPassword: String? = null,
        onProgress: (suspend (String) -> Unit)? = null
    ): GeoDownloadResult {
        activeDownloads.clear()
        var successCount = 0
        var cancelledCount = 0
        val failures = mutableListOf<String>()
        _uiState.update { it.copy(downloadStates = emptyMap()) }

        snapshot.filter { isDownloadableAsset(it.assetUrl) }.forEach { cache ->
            val item = cache.assetUrl
            val control = AssetDownloadControl()
            activeDownloads[cache.guid] = control
            _uiState.update {
                it.copy(downloadStates = it.downloadStates + (cache.guid to AssetDownloadState.Downloading(0, 0L)))
            }
            try {
                onProgress?.invoke(item.remarks)
                val portsToTry = if (httpPort == 0) listOf(0) else listOf(httpPort, 0)
                var outcome = AssetDownloadOutcome.Failed
                for ((index, port) in portsToTry.withIndex()) {
                    if (control.cancelled.get()) {
                        outcome = AssetDownloadOutcome.Cancelled
                        break
                    }
                    if (index > 0) {
                        _uiState.update {
                            it.copy(downloadStates = it.downloadStates + (cache.guid to AssetDownloadState.Downloading(null, 0L)))
                        }
                    }
                    outcome = tryDownload(item, cache.guid, extDir, port, proxyUsername, proxyPassword, control)
                    if (outcome != AssetDownloadOutcome.Failed) break
                }
                when (outcome) {
                    AssetDownloadOutcome.Success -> successCount++
                    AssetDownloadOutcome.Cancelled -> {
                        cancelledCount++
                        _uiState.update { it.copy(downloadStates = it.downloadStates - cache.guid) }
                    }
                    AssetDownloadOutcome.Failed -> failures.add(item.remarks)
                }
            } finally {
                activeDownloads.remove(cache.guid, control)
            }
        }
        return GeoDownloadResult(successCount, failures.size, failures, cancelledCount)
    }

    private fun updateDownloadState(guid: String, state: AssetDownloadState) {
        _uiState.update { current -> current.copy(downloadStates = current.downloadStates + (guid to state)) }
    }

    private fun tryDownload(
        item: AssetUrlItem,
        guid: String,
        extDir: File,
        httpPort: Int,
        proxyUsername: String? = null,
        proxyPassword: String? = null,
        control: AssetDownloadControl
    ): AssetDownloadOutcome {
        val targetTemp = File(extDir, item.remarks + "_temp")
        val target = File(extDir, item.remarks)
        return try {
            val downloaded = downloadFile(
                UrlContentRequest(url = item.url, timeout = 15000, httpPort = httpPort,
                    proxyUsername = proxyUsername, proxyPassword = proxyPassword),
                targetTemp,
                { bytesRead, totalBytes ->
                    if (!control.cancelled.get()) {
                        val percent = totalBytes?.takeIf { it > 0L }
                            ?.let { ((bytesRead * 100L) / it).toInt().coerceIn(0, 99) }
                        val previous = uiState.value.downloadStates[guid] as? AssetDownloadState.Downloading
                        val shouldEmit = when {
                            percent != null -> previous?.percent != percent
                            previous?.percent != null -> true
                            else -> previous == null || previous.bytesRead / 104858L != bytesRead / 104858L
                        }
                        if (shouldEmit) updateDownloadState(guid, AssetDownloadState.Downloading(percent, bytesRead))
                    }
                },
                { call ->
                    control.call.set(call)
                    if (control.cancelled.get()) call.cancel()
                }
            )
            if (control.cancelled.get()) {
                AssetDownloadOutcome.Cancelled
            } else if (!downloaded) {
                updateDownloadState(guid, AssetDownloadState.Failed)
                AssetDownloadOutcome.Failed
            } else {
                val completedDownload = uiState.value.downloadStates[guid] as? AssetDownloadState.Downloading
                if (completedDownload?.percent != null) {
                    updateDownloadState(guid, AssetDownloadState.Downloading(100, targetTemp.length()))
                }
                if (control.cancelled.get()) return AssetDownloadOutcome.Cancelled
                updateDownloadState(guid, AssetDownloadState.Checking)
                val mayInstall = synchronized(control) {
                    if (control.cancelled.get()) {
                        false
                    } else {
                        control.installStarted = true
                        true
                    }
                }
                if (!mayInstall) return AssetDownloadOutcome.Cancelled
                val installed = installValidatedGeoAsset(targetTemp, target, item.remarks)
                if (installed) {
                    sourceLabelForAssetUrl(item.url)?.let { recordInstalledSource(item.remarks, it) }
                }
                updateDownloadState(guid, if (installed) AssetDownloadState.Completed else AssetDownloadState.Failed)
                if (installed) AssetDownloadOutcome.Success else AssetDownloadOutcome.Failed
            }
        } catch (e: Exception) {
            if (control.cancelled.get()) {
                AssetDownloadOutcome.Cancelled
            } else {
                LogUtil.e(AppConfig.TAG, "Failed to download geo file: ${item.remarks}", e)
                updateDownloadState(guid, AssetDownloadState.Failed)
                AssetDownloadOutcome.Failed
            }
        } finally {
            targetTemp.delete()
        }
    }

    fun recordLocalAssetInstalled(filename: String) {
        recordInstalledSource(filename, LOCAL_ASSET_SOURCE)
    }

    private fun recordInstalledSource(filename: String, source: String) {
        MmkvManager.encodeSettings(assetSourcePreferenceKey(filename), source)
    }

    internal fun installValidatedGeoAsset(temp: File, target: File, assetName: String): Boolean {
        if (!GeoAssetValidator.isValid(temp, assetName)) {
            runCatching { LogUtil.w(AppConfig.TAG, "Rejected invalid geo asset: $assetName") }
            temp.delete()
            return false
        }
        if (!replaceAssetFile(temp, target)) {
            LogUtil.e(AppConfig.TAG, "Failed to replace geo file: $assetName")
            return false
        }
        return true
    }

    internal fun replaceAssetFile(temp: File, target: File): Boolean {
        if (!temp.renameTo(target)) {
            temp.delete()
            return false
        }
        return true
    }

    data class GeoDownloadResult(
        val successCount: Int,
        val failureCount: Int,
        val failedAssets: List<String>,
        val cancelledCount: Int = 0
    )
}

internal fun isDownloadableAsset(item: AssetUrlItem): Boolean = item.url != "file"

internal fun isLocalAssetFileName(name: String): Boolean =
    name.isNotBlank() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it == '\u0000' }
