package com.aharou.feature.plugin.presentation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.ZipInputStream
import java.io.File

class PluginOfficialMarketPanelTest {
    @Test fun onlyFiveBundledArm64ToolsAreInstallableAndOthersHaveNoButton() {
        val entries = officialPluginEntries(
            "taixu-android-cli.txplugin", "taixu-lazygit.txplugin", "taixu-yazi.txplugin",
            "taixu-term-devtools.txplugin", "taixu-rtk-suite-offline.txplugin",
        ) { null }
        val bundled = entries.filter { it.status == OfficialPluginStatus.AVAILABLE }
        assertEquals(setOf("android-cli", "lazygit", "yazi", "term-devtools", "rtk-suite-offline"), bundled.map { it.id }.toSet())
        assertTrue(bundled.all { !it.assetPath.isNullOrBlank() && it.downloadBytes != null && it.downloadBytes > 0 && !it.license.isNullOrBlank() })
        assertEquals(8, entries.count { it.status == OfficialPluginStatus.BLOCKED })
        assertTrue(entries.none { it.assetPath == null && it.status == OfficialPluginStatus.AVAILABLE })
    }

    @Test fun eachInstallableEntryMapsToItsPackageManifestIdAndVerifiedMember() {
        val entries = officialPluginEntries(
            "taixu-android-cli.txplugin", "taixu-lazygit.txplugin", "taixu-yazi.txplugin",
            "taixu-term-devtools.txplugin", "taixu-rtk-suite-offline.txplugin",
        ) { null }
        for (entry in entries.filter { it.status == OfficialPluginStatus.AVAILABLE }) {
            val file = File("app/src/main/assets/${entry.assetPath}").takeIf(File::isFile)
                ?: File("src/main/assets/${entry.assetPath}")
            assertTrue("${entry.id} asset is present", file.isFile)
            val manifest = ZipInputStream(file.inputStream()).use { archive ->
                val first = archive.nextEntry ?: error("empty package")
                assertEquals("manifest.json", first.name)
                archive.bufferedReader().readText()
            }
            assertTrue("${entry.id} package manifest ID", manifest.contains("\"id\": \"${entry.manifestId}\""))
            assertNotNull(entry.license)
            assertNotNull(entry.source)
            assertNotNull(entry.dependencies)
            assertNotNull(entry.permissions)
        }
    }

    @Test fun installationVisibilityIsDrivenByPackagePresenceNotReleaseLabels() {
        val directory = officialPluginEntries("taixu-yazi.txplugin") { null }
        assertTrue(directory.first { it.id == "yazi" }.status == OfficialPluginStatus.AVAILABLE)
        assertFalse(directory.first { it.id == "android-cli" }.status == OfficialPluginStatus.AVAILABLE)
        val blocked = directory.first { it.id == "android-suite-offline" }
        assertEquals(OfficialPluginStatus.BLOCKED, blocked.status)
        assertNotNull(blocked.id)
    }
}
