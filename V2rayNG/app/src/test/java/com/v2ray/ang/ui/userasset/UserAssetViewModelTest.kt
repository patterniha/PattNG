package com.v2ray.ang.ui.userasset

import android.app.Application
import com.tencent.mmkv.MMKV
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.AssetUrlCache
import com.v2ray.ang.dto.entities.AssetUrlItem
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.vm.UserAssetViewModel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.mockito.MockMakers
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever
import java.io.File
import java.nio.file.Files

class UserAssetViewModelTest {
    private val viewModel = UserAssetViewModel(mock(Application::class.java))

    @Test
    fun builtInIdentitySurvivesReloadAndSourceChange() {
        val first = viewModel.buildAssetList(null, "first/source")
        val reloaded = viewModel.buildAssetList(emptyList(), "second/source")

        assertEquals(4, first.size)
        assertEquals(first.size, first.map { it.guid }.distinct().size)
        assertEquals(first.map { it.guid }, reloaded.map { it.guid })
        assertTrue(reloaded.all { it.assetUrl.locked == true })
        assertEquals(
            AppConfig.GEOIP_ONLY_CN_PRIVATE_URL,
            reloaded.single { it.assetUrl.remarks == AppConfig.GEOIP_ONLY_CN_PRIVATE_DAT }.assetUrl.url,
        )
        // Psiphon's server list stands beside the geo files, at the address its client downloads it from.
        assertEquals(
            AppConfig.PSIPHON_SERVERS_URL,
            reloaded.single { it.assetUrl.remarks == AppConfig.PSIPHON_SERVERS_DAT }.assetUrl.url,
        )
    }

    @Test
    fun savedAssetKeepsItsIdentityAndReplacesMatchingBuiltIn() {
        val saved = AssetUrlCache("saved-guid", AssetUrlItem(AppConfig.GEOSITE_DAT, "https://example.invalid/geosite.dat"))
        val custom = AssetUrlCache("custom-guid", AssetUrlItem("custom.dat", "file"))
        val builtIns = viewModel.buildAssetList(emptyList(), "source")
        val rows = viewModel.buildAssetList(listOf(saved, custom), "source")

        assertEquals(5, rows.size)
        assertEquals(saved, rows.single { it.assetUrl.remarks == saved.assetUrl.remarks })
        assertEquals(custom, rows.single { it.guid == custom.guid })
        assertEquals(
            builtIns.filter { it.assetUrl.remarks != AppConfig.GEOSITE_DAT }.map { it.guid },
            rows.filter { it.assetUrl.locked == true }.map { it.guid },
        )
    }

    @Test
    fun replaceAssetFileMovesTempFileIntoPlace() {
        val dir = Files.createTempDirectory("v2rayng-asset-").toFile()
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
        val dir = Files.createTempDirectory("v2rayng-asset-").toFile()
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
    fun aSavedPsiphonListReplacesTheBuiltInOne() {
        val mirror = AssetUrlCache("mirror-guid", AssetUrlItem(AppConfig.PSIPHON_SERVERS_DAT, "https://example.invalid/server_list_compressed"))
        val rows = viewModel.buildAssetList(listOf(mirror), "source")

        assertEquals(mirror, rows.single { it.assetUrl.remarks == AppConfig.PSIPHON_SERVERS_DAT })
        assertEquals(3, rows.count { it.assetUrl.locked == true })
    }

    @Test
    fun downloadGeoFilesUpdatesDownloadingItemStateAndResets() {
        val dir = Files.createTempDirectory("v2rayng-asset-test-").toFile()
        try {
            val progressItems = mutableListOf<String>()
            val downloadingStates = mutableListOf<String?>()
            runBlocking {
                viewModel.downloadGeoFiles(dir, 0) { remarks ->
                    progressItems.add(remarks)
                    downloadingStates.add(viewModel.uiState.value.downloadingItem)
                }
            }
            assertEquals(viewModel.uiState.value.assets.map { it.assetUrl.remarks }, progressItems)
            assertEquals(progressItems, downloadingStates)
            assertEquals(null, viewModel.uiState.value.downloadingItem)
        } finally {
            dir.deleteRecursively()
        }
    }

    companion object {
        /**
         * PattNG: the settings storage as a subclass-mocked handle, as CoreOutboundBuilderTest makes one. The view model
         * reads the geo files source as it is made, and MMKV.initialize never runs in unit tests, so that the read threw
         * unless a test class that binds the storage happened to run first. The handle answers every read with the default
         * passed to it, as an empty store does, and as those of CoreOutboundBuilderTest, CoreConfigManagerTest and
         * SubscriptionIndexTest do: whichever binds the storage first, the others read the same.
         */
        private val settings: MMKV = Mockito.mock(MMKV::class.java, Mockito.withSettings().mockMaker(MockMakers.SUBCLASS))

        @BeforeAll
        @JvmStatic
        fun initializeSettingsStorage() {
            // The storages of MmkvManager are lazy: the static mock must stand when the settings one is first read.
            mockStatic(MMKV::class.java).use {
                it.`when`<MMKV> { MMKV.mmkvWithID("SETTING", MMKV.MULTI_PROCESS_MODE) }.thenReturn(settings)
                MmkvManager.decodeSettingsBool("test-initialize", false)
            }
            whenever(settings.decodeBool(any(), any())).thenAnswer { it.getArgument<Boolean>(1) }
            whenever(settings.decodeString(any(), any<String>())).thenAnswer { it.getArgument<String?>(1) }
        }
    }
}
