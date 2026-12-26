package dev.rxzone.one.util

import dev.rxzone.one.AppConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GeoAssetSourceTest {
    @Test
    fun githubUrlsResolveToOwnerAndRepositoryOnly() {
        assertEquals("owner/repo", sourceLabelForAssetUrl("https://github.com/owner/repo/releases/download/v1/geoip.dat?token=secret"))
        assertEquals("owner/repo", sourceLabelForAssetUrl("https://raw.githubusercontent.com/owner/repo/master/geoip.dat?token=secret"))
    }

    @Test
    fun otherUrlsResolveToHostOnly() {
        assertEquals("cdn.example.com", sourceLabelForAssetUrl("https://cdn.example.com/assets/geoip.dat?token=secret"))
    }

    @Test
    fun localAndInvalidSourcesAreHandled() {
        assertEquals(LOCAL_ASSET_SOURCE, sourceLabelForAssetUrl("file"))
        assertNull(sourceLabelForAssetUrl("not a URL"))
    }

    @Test
    fun missingSourceIsNotInferredAndOnlyGeoIpAndGeoSiteCanShowMismatch() {
        val selected = AppConfig.GEO_FILES_SOURCES.first()
        val other = AppConfig.GEO_FILES_SOURCES.last()
        assertNull(assetSourceDisplay(AppConfig.GEOIP_DAT, null, selected))
        assertTrue(assetSourceDisplay(AppConfig.GEOIP_DAT, other, selected)!!.differsFromSelected)
        assertTrue(assetSourceDisplay(AppConfig.GEOSITE_DAT, other, selected)!!.differsFromSelected)
        assertFalse(assetSourceDisplay(AppConfig.GEOIP_DAT, selected, selected)!!.differsFromSelected)
        assertFalse(assetSourceDisplay(AppConfig.GEOIP_ONLY_CN_PRIVATE_DAT, other, selected)!!.differsFromSelected)
    }

    @Test
    fun mismatchHintRequiresOneOfTheThreeSelectorSources() {
        val selected = AppConfig.GEO_FILES_SOURCES.first()
        val other = AppConfig.GEO_FILES_SOURCES.last()
        assertTrue(assetSourceDisplay(AppConfig.GEOIP_DAT, other, selected)!!.differsFromSelected)
        assertFalse(assetSourceDisplay(AppConfig.GEOIP_DAT, BUILT_IN_ASSET_SOURCE, selected)!!.differsFromSelected)
        assertFalse(assetSourceDisplay(AppConfig.GEOIP_DAT, LOCAL_ASSET_SOURCE, selected)!!.differsFromSelected)
        assertFalse(assetSourceDisplay(AppConfig.GEOIP_DAT, "custom.example.com", selected)!!.differsFromSelected)
    }

    @Test
    fun mismatchHintDoesNotShowWhenInstalledSourceMatchesSelection() {
        AppConfig.GEO_FILES_SOURCES.forEach { source ->
            assertFalse(assetSourceDisplay(AppConfig.GEOIP_DAT, source, source)!!.differsFromSelected)
        }
    }
}
