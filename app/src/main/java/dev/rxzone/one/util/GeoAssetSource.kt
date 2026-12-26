package dev.rxzone.one.util

import dev.rxzone.one.AppConfig
import java.net.URI

internal const val LOCAL_ASSET_SOURCE = "Local file"
internal const val BUILT_IN_ASSET_SOURCE = "Built-in"

internal data class AssetSourceDisplay(
    val label: String,
    val differsFromSelected: Boolean
)

internal fun assetSourcePreferenceKey(filename: String): String = "geo_asset_source:$filename"

internal fun sourceLabelForAssetUrl(url: String): String? {
    if (url == "file") return LOCAL_ASSET_SOURCE
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    val host = uri.host?.lowercase() ?: return null
    if (host == "github.com" || host == "www.github.com" || host == "raw.githubusercontent.com") {
        val segments = uri.path.orEmpty().split('/').filter { it.isNotBlank() }
        if (segments.size >= 2) return "${segments[0]}/${segments[1].removeSuffix(".git")}"
    }
    return host
}

internal fun isSelectorGeoAssetSource(source: String): Boolean = source in AppConfig.GEO_FILES_SOURCES

internal fun assetSourceDisplay(
    filename: String,
    installedSource: String?,
    selectedSource: String
): AssetSourceDisplay? {
    val label = installedSource?.takeIf { it.isNotBlank() } ?: return null
    val differs = filename != AppConfig.GEOIP_ONLY_CN_PRIVATE_DAT &&
        (filename == AppConfig.GEOSITE_DAT || filename == AppConfig.GEOIP_DAT) &&
        isSelectorGeoAssetSource(label) && label != selectedSource
    return AssetSourceDisplay(label, differs)
}
