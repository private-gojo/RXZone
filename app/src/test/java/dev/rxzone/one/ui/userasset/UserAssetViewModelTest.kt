package dev.rxzone.one.ui.userasset

import android.app.Application
import dev.rxzone.one.AppConfig
import dev.rxzone.one.dto.entities.AssetUrlCache
import dev.rxzone.one.dto.entities.AssetUrlItem
import dev.rxzone.one.vm.AssetDownloadState
import dev.rxzone.one.vm.isDownloadableAsset
import dev.rxzone.one.vm.UserAssetViewModel
import dev.rxzone.one.util.GeoAssetValidator
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import java.io.File
import java.nio.file.Files

class UserAssetViewModelTest {
    private val viewModel = UserAssetViewModel(mock(Application::class.java))

    @Test
    fun builtInIdentitySurvivesReloadAndSourceChange() {
        val first = viewModel.buildAssetList(null, "first/source")
        val reloaded = viewModel.buildAssetList(emptyList(), "second/source")

        assertEquals(3, first.size)
        assertEquals(first.size, first.map { it.guid }.distinct().size)
        assertEquals(first.map { it.guid }, reloaded.map { it.guid })
        assertTrue(reloaded.all { it.assetUrl.locked == true })
        assertEquals(
            AppConfig.GEOIP_ONLY_CN_PRIVATE_URL,
            reloaded.single { it.assetUrl.remarks == AppConfig.GEOIP_ONLY_CN_PRIVATE_DAT }.assetUrl.url,
        )
    }

    @Test
    fun savedAssetKeepsItsIdentityAndReplacesMatchingBuiltIn() {
        val saved = AssetUrlCache("saved-guid", AssetUrlItem(AppConfig.GEOSITE_DAT, "https://example.invalid/geosite.dat"))
        val custom = AssetUrlCache("custom-guid", AssetUrlItem("custom.dat", "file"))
        val builtIns = viewModel.buildAssetList(emptyList(), "source")
        val rows = viewModel.buildAssetList(listOf(saved, custom), "source")

        assertEquals(4, rows.size)
        assertEquals(saved, rows.single { it.assetUrl.remarks == saved.assetUrl.remarks })
        assertEquals(custom, rows.single { it.guid == custom.guid })
        assertEquals(
            builtIns.filter { it.assetUrl.remarks != AppConfig.GEOSITE_DAT }.map { it.guid },
            rows.filter { it.assetUrl.locked == true }.map { it.guid },
        )
    }

    @Test
    fun replaceAssetFileMovesTempFileIntoPlace() {
        val dir = Files.createTempDirectory("rxzone-asset-").toFile()
        try {
            val temp = File(dir, "asset_temp").apply { writeText("new") }
            val target = File(dir, "asset")

            assertTrue(viewModel.replaceAssetFile(temp, target))
            assertEquals("new", target.readText())
            assertFalse(temp.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun replaceAssetFileReportsFailureAndRemovesTempFile() {
        val dir = Files.createTempDirectory("rxzone-asset-").toFile()
        try {
            val temp = File(dir, "asset_temp").apply { writeText("new") }
            val target = File(File(dir, "missing"), "asset")

            assertFalse(viewModel.replaceAssetFile(temp, target))
            assertFalse(temp.exists())
            assertFalse(target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun localFileAssetsAreExcludedFromDownloadRuns() {
        val assets = listOf(
            AssetUrlCache("local", AssetUrlItem("local.dat", "file")),
            AssetUrlCache("remote", AssetUrlItem("remote.dat", "https://example.com/remote.dat")),
        )

        assertEquals(listOf("remote"), assets.filter { isDownloadableAsset(it.assetUrl) }.map { it.guid })
        assertFalse(isDownloadableAsset(assets.first().assetUrl))
        assertTrue(isDownloadableAsset(assets.last().assetUrl))
    }

    @Test
    fun downloadGeoFilesUpdatesDownloadingItemStateAndResets() {
        val dir = Files.createTempDirectory("rxzone-asset-test-").toFile()
        try {
            val progressItems = mutableListOf<String>()
            runBlocking {
                viewModel.downloadGeoFiles(dir, 0) { remarks ->
                    progressItems.add(remarks)
                }
            }
            assertEquals(viewModel.uiState.value.assets.map { it.assetUrl.remarks }, progressItems)
            assertEquals(emptyMap<String, AssetDownloadState>(), viewModel.uiState.value.downloadStates)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun geoAssetValidatorAcceptsGeoIpAndGeoSiteProtobufFiles() {
        val dir = Files.createTempDirectory("rxzone-geo-valid-").toFile()
        try {
            val geoIp = File(dir, AppConfig.GEOIP_DAT).apply { writeBytes(validGeoIp()) }
            val geoIpPrivate = File(dir, AppConfig.GEOIP_ONLY_CN_PRIVATE_DAT).apply { writeBytes(validGeoIp()) }
            val geoSite = File(dir, AppConfig.GEOSITE_DAT).apply { writeBytes(validGeoSite()) }

            assertTrue(GeoAssetValidator.isValid(geoIp, geoIp.name))
            assertTrue(GeoAssetValidator.isValid(geoIpPrivate, geoIpPrivate.name))
            assertTrue(GeoAssetValidator.isValid(geoSite, geoSite.name))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun geoAssetValidatorRejectsEmptyHtmlTruncatedAndWrongStructure() {
        val dir = Files.createTempDirectory("rxzone-geo-invalid-").toFile()
        try {
            val empty = File(dir, "empty.bin").apply { writeBytes(byteArrayOf()) }
            val html = File(dir, "html.bin").apply { writeText("<html>error</html>") }
            val truncated = File(dir, "truncated.bin").apply { writeBytes(byteArrayOf(0x0a, 0x05, 0x0a)) }
            val wrongRoot = File(dir, "wrong-root.bin").apply { writeBytes(field(2, byteArrayOf(0x0a, 0x02, 0x55, 0x53))) }
            val emptyEntry = File(dir, "empty-entry.bin").apply { writeBytes(field(1, byteArrayOf())) }

            assertFalse(GeoAssetValidator.isValid(empty, AppConfig.GEOIP_DAT))
            assertFalse(GeoAssetValidator.isValid(html, AppConfig.GEOIP_DAT))
            assertFalse(GeoAssetValidator.isValid(truncated, AppConfig.GEOIP_DAT))
            assertFalse(GeoAssetValidator.isValid(wrongRoot, AppConfig.GEOIP_DAT))
            assertFalse(GeoAssetValidator.isValid(emptyEntry, AppConfig.GEOIP_DAT))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun invalidGeoDownloadPreservesExistingAssetAndRemovesTempFile() {
        val dir = Files.createTempDirectory("rxzone-geo-preserve-").toFile()
        try {
            val target = File(dir, AppConfig.GEOIP_DAT).apply { writeText("previous-valid-content") }
            val temp = File(dir, "geoip_temp").apply { writeText("<html>rate limited</html>") }

            assertFalse(viewModel.installValidatedGeoAsset(temp, target, AppConfig.GEOIP_DAT))
            assertEquals("previous-valid-content", target.readText())
            assertFalse(temp.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun validGeoDownloadReplacesExistingAsset() {
        val dir = Files.createTempDirectory("rxzone-geo-replace-").toFile()
        try {
            val target = File(dir, AppConfig.GEOIP_DAT).apply { writeText("old") }
            val expected = validGeoIp()
            val temp = File(dir, "geoip_temp").apply { writeBytes(expected) }

            assertTrue(viewModel.installValidatedGeoAsset(temp, target, AppConfig.GEOIP_DAT))
            assertEquals(expected.toList(), target.readBytes().toList())
            assertFalse(temp.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun validGeoIp(): ByteArray {
        val cidr = field(1, byteArrayOf(10, 0, 0, 1)) + fieldVarint(2, 32)
        val entry = field(1, "US".toByteArray()) + field(2, cidr)
        return field(1, entry)
    }

    private fun validGeoSite(): ByteArray {
        val domain = fieldVarint(1, 0) + field(2, "example.com".toByteArray())
        val entry = field(1, "CN".toByteArray()) + field(2, domain)
        return field(1, entry)
    }

    private fun field(number: Int, value: ByteArray): ByteArray =
        varint((number shl 3 or 2).toLong()) + varint(value.size.toLong()) + value

    private fun fieldVarint(number: Int, value: Long): ByteArray =
        varint((number shl 3).toLong()) + varint(value)

    private fun varint(value: Long): ByteArray {
        var remaining = value
        val result = mutableListOf<Byte>()
        while ((remaining and 0x7f.inv().toLong()) != 0L) {
            result += ((remaining.toInt() and 0x7f) or 0x80).toByte()
            remaining = remaining ushr 7
        }
        result += remaining.toByte()
        return result.toByteArray()
    }

}
