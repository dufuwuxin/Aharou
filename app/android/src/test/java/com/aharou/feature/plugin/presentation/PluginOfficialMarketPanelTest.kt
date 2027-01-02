package com.aharou.feature.plugin.presentation

import android.app.Application
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import com.aharou.R
import com.aharou.core.util.FileLogger
import com.aharou.core.util.ProcessIdentity
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.container.LinuxContainerEngine
import com.aharou.feature.agent.domain.container.RuntimeProcessStore
import com.aharou.feature.agent.domain.container.RuntimeProcessRecord
import com.aharou.feature.plugin.data.PluginRecord
import com.aharou.feature.plugin.data.PluginRecordStore
import com.aharou.feature.plugin.domain.PluginManager
import com.aharou.feature.plugin.runtime.HostPluginRuntime
import com.aharou.feature.plugin.domain.model.HostRuntimeSpec
import com.aharou.feature.plugin.domain.model.InstalledPlugin
import com.aharou.feature.plugin.domain.model.PluginManifest
import com.aharou.feature.plugin.domain.model.PluginStatus
import com.aharou.feature.plugin.domain.model.ProcessPluginSpec
import com.aharou.feature.settings.presentation.ExtensionsViewModel
import com.aharou.feature.settings.presentation.TranslationSettingsTestApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.File
import java.util.zip.ZipInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class PluginOfficialMarketPanelTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test fun onlyFiveBundledArm64ToolsAreInstallableAndOthersHaveNoButton() {
        val entries = officialPluginEntries(
            "taixu-android-cli.txplugin", "taixu-lazygit.txplugin", "taixu-yazi.txplugin",
            "taixu-term-devtools.txplugin", "taixu-rtk-suite-offline.txplugin",
        ) { null }
        val bundled = entries.filter { it.status == OfficialPluginStatus.AVAILABLE }
        assertEquals(setOf("android-cli", "lazygit", "yazi", "term-devtools", "rtk-suite-offline"), bundled.map {
            it
            .id }.toSet())
        assertTrue(bundled.all { !it.assetPath.isNullOrBlank() && it.downloadBytes != null && it.downloadBytes > 0 &&
            it
            .license != null })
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
            assertTrue("${entry.id} is ARM64", "ARM64" in manifest.getValue("architectures").jsonArray.map {
                it
                .jsonPrimitive.content })

            val sourceText = context.getString(requireNotNull(entry.source))
            val licenseText = context.getString(requireNotNull(entry.license))
            val dependencyText = context.getString(requireNotNull(entry.dependencies))
            val permissionsText = context.getString(requireNotNull(entry.permissions))
            val version = manifest.getValue("version").jsonPrimitive.content
            assertEquals("${entry.id} update version", version, entry.bundledVersion)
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
            val declaredPermissions = manifest["permissions"]?.jsonArray.orEmpty().joinToString(" ") {
                it
                .jsonPrimitive
                .content }
            if ("NETWORK" in declaredPermissions) assertTrue("${entry.id} install network", "联网" in permissionsText)
            if ("Git remotes" in declaredPermissions) assertTrue("${entry.id} Git remote", "Git 远端" in permissionsText)
            if ("plugin data directory" in declaredPermissions) assertTrue("${entry.id} package write",
                "插件数据目录" in permissionsText)
            if ("Python 3" in declaredPermissions) assertTrue("${entry.id} Python install",
                "Python 3" in permissionsText)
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

    @Test
    @Config(application = TranslationSettingsTestApplication::class)
    fun settingsSectionShowsOfficialMarketByDefaultAndRestoresManualTabSelection() {
        // Preloaded mocks keep the real section off Hilt and remote markets in this activity.
        val sectionOwner = object : ViewModelStoreOwner {
            override val viewModelStore = compose.activity.viewModelStore
        }
        val factory = viewModelFactory {
            initializer {
                mockk<PluginViewModel>(relaxUnitFun = true) {
                    every { plugins } returns MutableStateFlow(emptyList())
                    every { hostView } returns MutableStateFlow(null)
                    every { hostPanelOpen } returns MutableStateFlow(false)
                    every { compileOutput } returns MutableStateFlow("")
                    every { busyId } returns MutableStateFlow(null)
                    every { event } returns MutableStateFlow(null)
                }
            }
            initializer {
                mockk<ExtensionsViewModel>(relaxUnitFun = true) {
                    every { busyId } returns MutableStateFlow(null)
                    every { event } returns MutableStateFlow(null)
                }
            }
            initializer {
                mockk<OperitMarketViewModel>(relaxUnitFun = true) {
                    every { state } returns MutableStateFlow(OperitMarketState())
                }
            }
            initializer {
                mockk<DshMarketViewModel>(relaxUnitFun = true) {
                    every { state } returns MutableStateFlow(DshMarketState())
                }
            }
            initializer {
                mockk<PluginPromptViewModel>(relaxUnitFun = true) {
                    every { draft } returns MutableStateFlow(null)
                }
            }
            initializer { mockk<NpmMarketViewModel>(relaxUnitFun = true) }
            initializer { mockk<RevericMarketViewModel>(relaxUnitFun = true) }
        }
        compose.runOnUiThread {
            val provider = ViewModelProvider.create(sectionOwner, factory)
            provider[PluginViewModel::class]
            provider[ExtensionsViewModel::class]
            provider[OperitMarketViewModel::class]
            provider[DshMarketViewModel::class]
            provider[PluginPromptViewModel::class]
            provider[NpmMarketViewModel::class]
            provider[RevericMarketViewModel::class]
        }
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalViewModelStoreOwner provides sectionOwner) {
                    PluginSettingsSection()
                }
            }
        }

        val search = compose.onNodeWithTag("plugin_official_search")
        compose.onNodeWithText(compose.activity.getString(R.string.plugin_official_tab))
            .assertIsSelected().assertIsDisplayed()
        search.assertIsDisplayed()

        val installedTab = compose.onNode(
            hasText(compose.activity.getString(R.string.plugin_tab_installed)) and
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab),
        )
        installedTab.performScrollTo().performClick().assertIsSelected()
        restoration.emulateSavedInstanceStateRestore()
        installedTab.assertIsSelected()
        search.assertDoesNotExist()
    }

    @Test
    fun officialMarketSearchAndFilterOnlyShowMatchingEntriesAndCanClear() {
        var installs = 0
        compose.setContent {
            MaterialTheme {
                PluginOfficialMarketPanel(
                    entries = listOf(
                        OfficialPluginEntry(
                            id = "android-cli",
                            capability = R.string.plugin_official_android_cli,
                            status = OfficialPluginStatus.AVAILABLE,
                            assetPath = "plugins/taixu-android-cli.txplugin",
                            manifestId = "taixu.android-cli",
                        ),
                        OfficialPluginEntry(
                            id = "lazygit",
                            capability = R.string.plugin_official_lazygit,
                            status = OfficialPluginStatus.AVAILABLE,
                            assetPath = "plugins/taixu-lazygit.txplugin",
                            manifestId = "taixu.lazygit",
                        ),
                    ),
                    installedVersions = emptyMap(),
                    installedPlugins = emptyList(),
                    busy = false,
                    onInstall = { installs++ },
                    onLaunch = {},
                    onStop = {},
                )
            }
        }

        compose.onNodeWithTag("plugin_official_search").performTextInput("Android")
        compose.onNodeWithText("android-cli").assertIsDisplayed()
        compose.onNodeWithText("lazygit").assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.plugin_official_clear_filter)).performClick()
        compose.onNodeWithText("lazygit").assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.plugin_official_install, "android-cli"))
            .performClick()
        assertEquals(1, installs)
        compose.onNodeWithText(compose.activity.getString(R.string.plugin_official_filter_installed)).performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.plugin_official_no_results)).assertIsDisplayed()
    }

    @Test
    fun officialMarketDetailsExpandAndRuntimeButtonsUseLiveInstalledState() {
        val entry = OfficialPluginEntry(
            id = "lazygit",
            capability = R.string.plugin_official_lazygit,
            status = OfficialPluginStatus.AVAILABLE,
            assetPath = "plugins/taixu-lazygit.txplugin",
            manifestId = "taixu.lazygit",
            source = R.string.plugin_official_lazygit_source,
            license = R.string.plugin_official_lazygit_license,
            dependencies = R.string.plugin_official_lazygit_dependencies,
            permissions = R.string.plugin_official_lazygit_permissions,
        )
        val installed = InstalledPlugin(
            manifest = PluginManifest(
                id = entry.manifestId,
                name = "Lazygit",
                version = "0.66.2",
                schemaVersion = 2,
                launchType = "pty",
                launchCommand = "lazygit",
                plugin = ProcessPluginSpec(execution = "PROCESS", integrity = emptyMap()),
            ),
            hostDir = "/plugins/lazygit",
            installedAt = 1L,
            status = PluginStatus.STOPPED,
        )
        val live = mutableStateOf(listOf(installed))
        var launches = 0
        var stops = 0

        compose.setContent {
            MaterialTheme {
                PluginOfficialMarketPanel(
                    entries = listOf(entry),
                    installedVersions = emptyMap(),
                    installedPlugins = live.value,
                    busy = false,
                    onInstall = {},
                    onLaunch = {
                        launches++
                        live.value = listOf(installed.copy(status = PluginStatus.RUNNING))
                    },
                    onStop = {
                        stops++
                        live.value = listOf(installed.copy(status = PluginStatus.STOPPED))
                    },
                )
            }
        }

        compose.onNodeWithText(compose.activity.getString(R.string.plugin_official_action_start)).performClick()
        assertEquals(1, launches)
        compose.onNodeWithText(compose.activity.getString(R.string.plugin_official_action_stop)).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.plugin_official_details_expand)).performClick()
        compose.onNodeWithText(compose.activity.getString(
            R.string.plugin_official_license,
            compose.activity.getString(R.string.plugin_official_lazygit_license),
        )).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.plugin_official_action_stop))
            .performScrollTo().performClick()
        assertEquals(1, stops)
    }

    @Test
    fun runtimeActionsFollowSupportedPluginManagerBranchesOnly() {
        val nonCanonicalPty = InstalledPlugin(
            manifest = PluginManifest(
                id = "taixu.legacy-pty",
                name = "Legacy label only",
                version = "1.0",
                launchType = "pty",
                launchCommand = "legacy-tool",
            ),
            hostDir = "/plugins/legacy-pty",
            installedAt = 1L,
            status = PluginStatus.STOPPED,
        )
        val hostPlugin = InstalledPlugin(
            manifest = PluginManifest(
                id = "host.js",
                name = "Host JavaScript",
                version = "1.0",
                hostRuntime = HostRuntimeSpec(runtime = "js", entry = "plugin.js"),
            ),
            hostDir = "/plugins/host.js",
            installedAt = 1L,
            status = PluginStatus.STOPPED,
        )
        var launches = 0

        compose.setContent {
            MaterialTheme {
                PluginOfficialMarketPanel(
                    entries = listOf(
                        OfficialPluginEntry(
                            id = "legacy-pty",
                            capability = R.string.plugin_official_term_devtools,
                            status = OfficialPluginStatus.BLOCKED,
                            manifestId = nonCanonicalPty.manifest.id,
                        ),
                        OfficialPluginEntry(
                            id = "host-js",
                            capability = R.string.plugin_official_lazygit,
                            status = OfficialPluginStatus.BLOCKED,
                            manifestId = hostPlugin.manifest.id,
                        ),
                    ),
                    installedVersions = emptyMap(),
                    installedPlugins = listOf(nonCanonicalPty, hostPlugin),
                    busy = false,
                    onInstall = {},
                    onLaunch = { launches++ },
                    onStop = {},
                )
            }
        }

        compose.onNodeWithText(compose.activity.getString(R.string.plugin_official_runtime_unavailable))
            .assertExists()
        compose.onAllNodesWithText(compose.activity.getString(R.string.plugin_official_action_start))
            .assertCountEquals(1).onFirst().performClick()
        assertEquals(1, launches)
    }

    @Test
    fun updateRequiresNewerBundleAndExplicitConfirmationWithoutAutoRetry() {
        val entry = officialPluginEntries("taixu-lazygit.txplugin") { null }.single { it.id == "lazygit" }
        val version = mutableStateOf("0.65.0")
        val busy = mutableStateOf(false)
        val installedPlugins = mutableStateOf(emptyList<InstalledPlugin>())
        val requests = mutableListOf<String>()
        val confirm = compose.activity.getString(R.string.plugin_market_confirm_update)
        compose.setContent {
            MaterialTheme {
                PluginOfficialMarketPanel(
                    entries = listOf(entry),
                    installedVersions = mapOf(entry.manifestId to version.value),
                    busy = busy.value,
                    installedPlugins = installedPlugins.value,
                    onInstall = { requests.add(it) },
                )
            }
        }
        compose.onAllNodesWithText(confirm).assertCountEquals(0)
        compose.onNodeWithText(compose.activity.getString(R.string.plugin_official_details_expand)).performClick()
        compose.onNodeWithText(confirm).performScrollTo().performClick()
        compose.runOnIdle { busy.value = true }
        compose.onNodeWithText(confirm).assertIsNotEnabled()
        compose.runOnIdle { busy.value = false }
        compose.onNodeWithText(confirm).assertExists()
        compose.runOnIdle { assertEquals(listOf(entry.assetPath), requests) }
        for (local in listOf("0.66.2", "0.70.0", "0.65-rc", "")) {
            compose.runOnIdle { version.value = local }
            compose.onAllNodesWithText(confirm).assertCountEquals(0)
        }
        val running = InstalledPlugin(
            manifest = PluginManifest(id = entry.manifestId, name = "Lazygit", version = "0.65.0"),
            hostDir = "plugins/lazygit",
            installedAt = 1L,
            status = PluginStatus.RUNNING,
        )
        compose.runOnIdle {
            version.value = "0.65.0"
            installedPlugins.value = listOf(running)
        }
        compose.onAllNodesWithText(confirm).assertCountEquals(0)
        compose.onNodeWithText(compose.activity.getString(R.string.plugin_official_stop_to_update)).assertExists()
    }

    @Test
    fun runningHostPluginCannotBeReplacedByAnOfficialUpdateAfterAStaleStatusSnapshot() = runBlocking {
        val work = temporaryFolder.newFolder("official-update")
        try {
            mockkObject(FileLogger)
            every { FileLogger.i(any(), any()) } just Runs
            every { FileLogger.d(any(), any()) } just Runs
            every { FileLogger.w(any(), any(), any()) } just Runs
            every { FileLogger.e(any(), any(), any()) } just Runs
            val id = "taixu.lazygit"
            val installer = mockk<ContainerInstaller>()
            every { installer.aharouDir } returns File(work, "aharou")
            val engine = mockk<LinuxContainerEngine>(relaxed = true)
            every { engine.isContainerInstalled() } returns true
            val records = mockk<PluginRecordStore>(relaxed = true)
            val installedRecord = PluginRecord(id, "Lazygit", "0.65.0", 1L)
            every { records.get(id) } returns installedRecord
            val runtime = mockk<HostPluginRuntime>(relaxed = true)
            every { runtime.isLoaded(id) } returns true
            val manager = PluginManager(engine, installer, records, mockk(relaxed = true), runtime)
            val installed = PluginManifest(id = id, name = "Lazygit", version = "0.65.0").copy(
                hostRuntime = HostRuntimeSpec("js", "old.js"), installSteps = emptyList(),
                verifyCommand = "", uninstallSteps = emptyList(),
            )
            val update = installed.copy(version = "0.66.2", hostRuntime = HostRuntimeSpec("js", "new.js"))
            val installedDir = manager.hostDir(id)
            installedDir.mkdirs()
            File(installedDir, "manifest.json").writeText(Json.encodeToString(installed))
            File(installedDir, "payload/old.js").apply { parentFile!!.mkdirs(); writeText("old running plugin") }
            val archive = File(work, "lazygit.txplugin")
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(Json.encodeToString(update).toByteArray())
                zip.closeEntry()
            }

            val result = manager.importAndInstallPackage(archive)
            assertTrue(result.isFailure)
            assertEquals("插件正在运行，请先停止后再更新", result.exceptionOrNull()?.message)
            assertEquals(installed, manager.readManifest(id))
            assertEquals("old running plugin", File(installedDir, "payload/old.js").readText())
            verify(exactly = 0) { records.remove(id) }
            verify(exactly = 0) { records.save(any()) }
        } finally {
            unmockkObject(FileLogger)
        }
    }

    @Test
    fun clearingOldProcessGenerationKeepsNewLedgerEntryWithReusedPid() {
        val filesDir = temporaryFolder.newFolder("runtime-ledger")
        val context = mockk<Context>()
        every { context.filesDir } returns filesDir
        val store = RuntimeProcessStore(context)
        store.record(314159, 100L, "old")
        store.record(314159, 200L, "new")

        store.clear(ProcessIdentity.Handle(314159, 100L))

        val records = Json.parseToJsonElement(File(filesDir, "aharou/runtime-processes.json").readText())
            .jsonObject["records"]!!.jsonArray
        assertEquals(listOf(200L), records.map { it.jsonObject["startTimeTicks"]!!.jsonPrimitive.content.toLong() })
    }

    @Test
    fun staleRuntimeLedgerRejectsOfficialUpdateWhenStatusSnapshotIsStopped() = runBlocking {
        val work = temporaryFolder.newFolder("stale-runtime-update")
        try {
            mockkObject(FileLogger)
            every { FileLogger.i(any(), any()) } just Runs
            every { FileLogger.d(any(), any()) } just Runs
            every { FileLogger.w(any(), any(), any()) } just Runs
            every { FileLogger.e(any(), any(), any()) } just Runs
            val id = "taixu.lazygit"
            val installer = mockk<ContainerInstaller>()
            every { installer.aharouDir } returns File(work, "aharou")
            val engine = mockk<LinuxContainerEngine>(relaxed = true)
            every { engine.isContainerInstalled() } returns true
            val records = mockk<PluginRecordStore>(relaxed = true)
            val installed = PluginManifest(id = id, name = "Lazygit", version = "0.65.0")
            every { records.get(id) } returns PluginRecord(id, "Lazygit", "0.65.0", 1L)
            val processes = mockk<RuntimeProcessStore>(relaxed = true)
            every { processes.stale() } returns listOf(
                RuntimeProcessRecord(42, 7L, "boot", 1L, "plugin:$id"),
            )
            val manager = PluginManager(engine, installer, records, processes)
            val update = installed.copy(version = "0.66.2")
            val installedDir = manager.hostDir(id)
            installedDir.mkdirs()
            File(installedDir, "manifest.json").writeText(Json.encodeToString(installed))
            File(installedDir, "payload/old.js").apply { parentFile!!.mkdirs(); writeText("old plugin") }
            val archive = File(work, "lazygit.txplugin")
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(Json.encodeToString(update).toByteArray())
                zip.closeEntry()
            }

            val result = manager.importAndInstallPackage(archive)
            assertTrue(result.isFailure)
            assertEquals("插件正在运行，请先停止后再更新", result.exceptionOrNull()?.message)
            assertEquals(installed, manager.readManifest(id))
            assertEquals("old plugin", File(installedDir, "payload/old.js").readText())
            verify(exactly = 0) { records.remove(id) }
            verify(exactly = 0) { records.save(any()) }
        } finally {
            unmockkObject(FileLogger)
        }
    }

    @Test
    fun missingManifestWithExistingRecordRejectsOfficialUpdate() = runBlocking {
        val work = temporaryFolder.newFolder("missing-manifest-update")
        try {
            mockkObject(FileLogger)
            every { FileLogger.i(any(), any()) } just Runs
            every { FileLogger.d(any(), any()) } just Runs
            every { FileLogger.w(any(), any(), any()) } just Runs
            every { FileLogger.e(any(), any(), any()) } just Runs
            val id = "taixu.lazygit"
            val installer = mockk<ContainerInstaller>()
            every { installer.aharouDir } returns File(work, "aharou")
            val engine = mockk<LinuxContainerEngine>(relaxed = true)
            every { engine.isContainerInstalled() } returns true
            val records = mockk<PluginRecordStore>(relaxed = true)
            every { records.get(id) } returns PluginRecord(id, "Lazygit", "0.65.0", 1L)
            val runtime = mockk<HostPluginRuntime>(relaxed = true)
            every { runtime.isLoaded(id) } returns true
            val manager = PluginManager(engine, installer, records, mockk(relaxed = true), runtime)
            val update = PluginManifest(id = id, name = "Lazygit", version = "0.66.2")
            val archive = File(work, "lazygit.txplugin")
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(Json.encodeToString(update).toByteArray())
                zip.closeEntry()
            }

            val result = manager.importAndInstallPackage(archive)
            assertTrue(result.isFailure)
            assertEquals("插件安装记录存在但清单缺失，请先停止并修复插件状态", result.exceptionOrNull()?.message)
            verify(exactly = 0) { records.remove(id) }
            verify(exactly = 0) { records.save(any()) }
        } finally {
            unmockkObject(FileLogger)
        }
    }

    @Test
    fun officialMarketBusyStateDisablesInstallAndRuntimeActions() {
        val available = OfficialPluginEntry(
            id = "android-cli",
            capability = R.string.plugin_official_android_cli,
            status = OfficialPluginStatus.AVAILABLE,
            assetPath = "plugins/taixu-android-cli.txplugin",
            manifestId = "taixu.android-cli",
        )
        val installed = InstalledPlugin(
            manifest = PluginManifest(
                id = available.manifestId,
                name = "Android CLI",
                version = "1.0",
                schemaVersion = 2,
                launchType = "pty",
                launchCommand = "android",
                plugin = ProcessPluginSpec(execution = "PROCESS", integrity = emptyMap()),
            ),
            hostDir = "/plugins/android-cli",
            installedAt = 1L,
            status = PluginStatus.RUNNING,
        )
        val live = mutableStateOf(listOf(installed))

        compose.setContent {
            MaterialTheme {
                PluginOfficialMarketPanel(
                    entries = listOf(
                        available,
                        available.copy(
                            id = "lazygit",
                            capability = R.string.plugin_official_lazygit,
                            assetPath = "plugins/taixu-lazygit.txplugin",
                            manifestId = "taixu.lazygit",
                        ),
                    ),
                    installedVersions = emptyMap(),
                    installedPlugins = live.value,
                    busy = true,
                    onInstall = {},
                    onLaunch = {},
                    onStop = {},
                )
            }
        }

        compose.onNodeWithText(compose.activity.getString(R.string.plugin_official_action_stop)).assertIsNotEnabled()
        compose.onNodeWithText(compose.activity.getString(R.string.plugin_official_install, "lazygit"))
            .assertExists().assertIsNotEnabled()
        compose.runOnIdle { live.value = listOf(installed.copy(status = PluginStatus.STOPPED)) }
        compose.onNodeWithText(compose.activity.getString(R.string.plugin_official_action_start))
            .assertExists().assertIsNotEnabled()
    }
}
