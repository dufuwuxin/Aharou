package com.aharou.feature.plugin.presentation

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aharou.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.zip.ZipInputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PluginOfficialMarketPanelTest {
    @Test fun onlyFiveBundledArm64ToolsAreInstallableAndOthersHaveNoButton() {
        val entries = officialPluginEntries(
            "taixu-android-cli.txplugin", "taixu-lazygit.txplugin", "taixu-yazi.txplugin",
            "taixu-term-devtools.txplugin", "taixu-rtk-suite-offline.txplugin",
        ) { null }
        val bundled = entries.filter { it.status == OfficialPluginStatus.AVAILABLE }
        assertEquals(setOf("android-cli", "lazygit", "yazi", "term-devtools", "rtk-suite-offline"), bundled.map { it.id }.toSet())
        assertTrue(bundled.all { !it.assetPath.isNullOrBlank() && it.downloadBytes != null && it.downloadBytes > 0 && it.license != null })
        assertEquals(8, entries.count { it.status == OfficialPluginStatus.BLOCKED })
        assertTrue(entries.none { it.assetPath == null && it.status == OfficialPluginStatus.AVAILABLE })
    }

    @Test fun eachInstallableEntryMatchesItsPackagedManifestAndDisclosureResources() {
        val entries = officialPluginEntries(
            "taixu-android-cli.txplugin", "taixu-lazygit.txplugin", "taixu-yazi.txplugin",
            "taixu-term-devtools.txplugin", "taixu-rtk-suite-offline.txplugin",
        ) { null }
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (entry in entries.filter { it.status == OfficialPluginStatus.AVAILABLE }) {
            val file = File("app/src/main/assets/${entry.assetPath}").takeIf(File::isFile)
                ?: File("src/main/assets/${entry.assetPath}")
            assertTrue("${entry.id} asset is present", file.isFile)
            val manifestText = ZipInputStream(file.inputStream()).use { archive ->
                val first = archive.nextEntry ?: error("empty package")
                assertEquals("manifest.json", first.name)
                archive.bufferedReader().readText()
            }
            val manifest = Json.parseToJsonElement(manifestText).jsonObject
            assertEquals("${entry.id} top-level manifest ID", entry.manifestId,
                manifest.getValue("id").jsonPrimitive.content)
            assertTrue("${entry.id} is ARM64", "ARM64" in manifest.getValue("architectures").jsonArray.map { it.jsonPrimitive.content })

            val sourceText = context.getString(requireNotNull(entry.source))
            val licenseText = context.getString(requireNotNull(entry.license))
            val dependencyText = context.getString(requireNotNull(entry.dependencies))
            val permissionsText = context.getString(requireNotNull(entry.permissions))
            val version = manifest.getValue("version").jsonPrimitive.content
            val publisher = manifest.getValue("publisher").jsonPrimitive.content
            val manifestLicense = manifest.getValue("license").jsonPrimitive.content
            assertTrue("${entry.id} source must disclose packaged version $version", version in sourceText)
            assertTrue("${entry.id} source must disclose packaged publisher $publisher", publisher in sourceText)
            assertTrue("${entry.id} license must identify packaged terms", when {
                manifestLicense.contains("Android SDK terms") -> "Google SDK" in licenseText
                manifestLicense.contains("Per-component") ->
                    "MIT" in licenseText && "Apache-2.0" in licenseText
                else -> Regex("[A-Za-z]+(?:-[A-Za-z0-9.]+)?").findAll(manifestLicense)
                    .map { it.value }
                    .filter { token -> token in setOf("MIT", "Apache-2.0", "BSD-3-Clause", "GPL-3.0") }
                    .all { token -> token in licenseText }
            })

            val pluginManifest = manifest.getValue("plugin").jsonObject
            val capabilities = pluginManifest.getValue("capabilities").jsonArray
                .map { it.jsonObject.getValue("name").jsonPrimitive.content }.toSet()
            if ("WORKSPACE_READ" in capabilities) assertTrue("${entry.id} workspace read", "工作区读取" in permissionsText)
            if ("WORKSPACE_WRITE" in capabilities) {
                assertTrue("${entry.id} workspace write", "写入" in permissionsText)
            }
            val declaredPermissions = manifest["permissions"]?.jsonArray.orEmpty().joinToString(" ") { it.jsonPrimitive.content }
            if ("NETWORK" in declaredPermissions) assertTrue("${entry.id} install network", "联网" in permissionsText)
            if ("Git remotes" in declaredPermissions) assertTrue("${entry.id} Git remote", "Git 远端" in permissionsText)
            if ("plugin data directory" in declaredPermissions) assertTrue("${entry.id} package write", "插件数据目录" in permissionsText)
            if ("Python 3" in declaredPermissions) assertTrue("${entry.id} Python install", "Python 3" in permissionsText)
            for (dependency in pluginManifest.getValue("dependencies").jsonArray) {
                val declaredDependency = dependency.jsonPrimitive.content
                if ("Python 3" in declaredDependency) {
                    assertTrue("${entry.id} dependency", "Python 3" in dependencyText)
                }
            }
        }
    }

    @Test fun eachInstallablePluginUsesItsDedicatedPermissionsString() {
        val entries = officialPluginEntries(
            "taixu-android-cli.txplugin", "taixu-lazygit.txplugin", "taixu-yazi.txplugin",
            "taixu-term-devtools.txplugin", "taixu-rtk-suite-offline.txplugin",
        ) { null }.associateBy { it.id }
        val expected = mapOf(
            "android-cli" to R.string.plugin_official_android_cli_permissions,
            "lazygit" to R.string.plugin_official_lazygit_permissions,
            "yazi" to R.string.plugin_official_yazi_permissions,
            "term-devtools" to R.string.plugin_official_term_devtools_permissions,
            "rtk-suite-offline" to R.string.plugin_official_rtk_permissions,
        )
        for ((id, permissionsRes) in expected) {
            assertEquals("$id permission disclosure", permissionsRes, entries[id]?.permissions)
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

    @Test fun installCardsDiscloseManifestWorkspaceAndNetworkCapabilities() {
        val entries = officialPluginEntries(
            "taixu-android-cli.txplugin", "taixu-lazygit.txplugin", "taixu-yazi.txplugin",
            "taixu-term-devtools.txplugin", "taixu-rtk-suite-offline.txplugin",
        ) { null }.associateBy { it.id }
        val expected = mapOf(
            "android-cli" to listOf("工作区读取", "写入插件数据目录", "安装期间联网下载"),
            "lazygit" to listOf("工作区读取与写入", "联网下载固定版本", "Git 远端"),
            "yazi" to listOf("工作区读取与写入", "安装期间联网下载", "Python 3"),
            "term-devtools" to listOf("工作区读取", "安装期间联网下载", "许可证"),
            "rtk-suite-offline" to listOf("工作区读取", "安装期间联网下载", "用户调用时"),
        )
        val context = ApplicationProvider.getApplicationContext<Context>()
        for ((id, disclosures) in expected) {
            val permissionsRes = requireNotNull(entries[id]).permissions
            val text = context.getString(requireNotNull(permissionsRes))
            assertTrue("$id permission disclosure must not be blank", text.isNotBlank())
            for (disclosure in disclosures) {
                assertTrue("$id must disclose $disclosure", disclosure in text)
            }
        }
    }
}
