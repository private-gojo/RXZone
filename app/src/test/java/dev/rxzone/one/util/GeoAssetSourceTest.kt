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
        assertNull(assetSourceDisplay(AppConfig.GEOIP_DAT, null, "owner/repo"))
        assertTrue(assetSourceDisplay(AppConfig.GEOIP_DAT, "other/repo", "owner/repo")!!.differsFromSelected)
        assertTrue(assetSourceDisplay(AppConfig.GEOSITE_DAT, "other/repo", "owner/repo")!!.differsFromSelected)
        assertFalse(assetSourceDisplay(AppConfig.GEOIP_DAT, "owner/repo", "owner/repo")!!.differsFromSelected)
        assertFalse(assetSourceDisplay(AppConfig.GEOIP_ONLY_CN_PRIVATE_DAT, "other/repo", "owner/repo")!!.differsFromSelected)
    }

    @Test
    fun localAndBuiltInLabelsArePreservedAsExplicitSources() {
        assertEquals(LOCAL_ASSET_SOURCE, sourceLabelForAssetUrl("file"))
        assertEquals(BUILT_IN_ASSET_SOURCE, BUILT_IN_ASSET_SOURCE)
    }
}
