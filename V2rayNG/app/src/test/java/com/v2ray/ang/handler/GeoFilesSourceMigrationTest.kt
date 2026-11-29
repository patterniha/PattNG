package com.v2ray.ang.handler

import com.v2ray.ang.AppConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Unit tests for SettingsManager.movedGeoFilesSource: which saved geo files source moves where at startup. */
class GeoFilesSourceMigrationTest {
    @Test
    fun aSavedChocolate4uSourceMovesToFdeghysForkOfIt() {
        val moved = SettingsManager.movedGeoFilesSource("Chocolate4U/Iran-v2ray-rules")
        assertEquals("FDeghy/Iran-v2ray-rules", moved)
        // A source of the list, which the Asset files screen then shows as picked.
        assertTrue(moved in AppConfig.GEO_FILES_SOURCES)
    }

    @Test
    fun noOtherSourceMoves() {
        for (stored in listOf(null, "") + AppConfig.GEO_FILES_SOURCES) {
            assertNull(SettingsManager.movedGeoFilesSource(stored), "$stored")
        }
    }
}
