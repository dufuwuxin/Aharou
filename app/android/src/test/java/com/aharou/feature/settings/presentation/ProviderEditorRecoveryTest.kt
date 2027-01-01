package com.aharou.feature.settings.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.aharou.R
import com.aharou.core.theme.AIEditorTheme
import com.aharou.core.translation.OfflineTranslation
import com.aharou.core.translation.TranslationEntryPoint
import com.aharou.core.translation.TranslationModelState
import com.aharou.core.util.LogLevel
import com.aharou.feature.agent.domain.ocr.TessdataState
import com.aharou.feature.agent.domain.ocr.TessdataStatus
import com.aharou.feature.agent.domain.skill.SkillMoveResult
import com.aharou.feature.agent.domain.skill.market.SkillTranslation
import com.aharou.feature.plugin.presentation.PluginViewModel
import com.aharou.feature.settings.data.local.ProviderLibraryPreferences
import com.aharou.feature.settings.data.repository.ProxyConfig
import com.aharou.feature.settings.data.repository.StartupSessionMode
import com.aharou.feature.settings.data.account.AccountProviderManager
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.FallbackTarget
import com.aharou.feature.settings.domain.model.ProviderDashboardState
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.presentation.component.AccountProviderEntryPoint
import com.aharou.feature.settings.presentation.component.SettingsScreen
import com.aharou.feature.settings.presentation.component.SettingsSection
import com.aharou.feature.terminal.data.repository.TerminalSettings
import dagger.hilt.android.EntryPointAccessors
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp")
@ConscryptMode(ConscryptMode.Mode.OFF)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class ProviderEditorRecoveryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val attempts = mutableListOf<AIProviderConfig>()
    private var exits = 0
    private var stored = fixture()

    @Before fun isolateServices() {
        val translation = mockk<OfflineTranslation>(relaxed = true)
        every { translation.enabled } returns MutableStateFlow(false)
        every { translation.modelState } returns MutableStateFlow(TranslationModelState.READY)
        val translationEntry = mockk<TranslationEntryPoint>()
        every { translationEntry.translation() } returns translation
        val accounts = mockk<AccountProviderManager>(relaxed = true)
        every { accounts.kind(any()) } returns null
        every { accounts.normalizeConfig(any()) } answers { firstArg<AIProviderConfig>() }
        val accountEntry = mockk<AccountProviderEntryPoint>()
        every { accountEntry.accountProviderManager() } returns accounts
        mockkStatic(EntryPointAccessors::class)
        every { EntryPointAccessors.fromApplication(any(), TranslationEntryPoint::class.java) } returns translationEntry
        every { EntryPointAccessors.fromApplication(any(), AccountProviderEntryPoint::class.java) } returns accountEntry
        compose.activity.getSharedPreferences("provider_library", 0).edit().clear().commit()
        ProviderLibraryPreferences.initialize(compose.activity)
    }

    @After fun clearServices() {
        unmockkStatic(EntryPointAccessors::class)
    }

    @Test fun savedSettingsEditorRetainsModelsAndFallbackChainWhenRenamedAfterRestore() {
        val initial = fixture()
        val settings = settingsModel(initial)
        coEvery { settings.saveProvider(any(), null) } coAnswers {
            stored = firstArg()
            attempts += stored
            Unit
        }
        val owner = pluginOwner()
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            Services(owner) {
                SettingsScreen(settings, onNavigateBack = { exits++ }, standaloneSection = SettingsSection.Providers)
            }
        }
        compose.onNodeWithTag("providers_library_search").performTextInput(initial.baseUrl)
        compose.onNodeWithTag("providers_library_list").performScrollToNode(hasText(initial.name))
        compose.onNodeWithText(initial.name).performClick()
        compose.onNode(hasSetTextAction() and hasText(initial.name)).performScrollTo()
        compose.runOnIdle { assertEquals(emptyList<AIProviderConfig>(), attempts) }

        // Recreate the real SettingsScreen composition through its saved-state registry.
        // No Activity rotation and no test-owned editingProvider state survive this boundary.
        restoration.emulateSavedInstanceStateRestore()
        compose.onNode(hasSetTextAction() and hasText(compose.activity.getString(R.string.common_name)))
            .performScrollTo().performTextReplacement("Restored fixture renamed")
        back()
        compose.runOnIdle {
            val saved = attempts.single()
            assertEquals("Restore must edit the original connection", initial.id, saved.id)
            assertEquals("Restore must retain original model inventory", initial.models, saved.models)
            assertEquals("Restore must retain the ordered fallback chain", initial.fallbackChain, saved.fallbackChain)
            assertEquals(initial.copy(name = "Restored fixture renamed"), stored)
        }
    }

    @Test fun failedWriteKeepsDraftAndRetriesExactlyOnceOnBack() {
        val initial = fixture()
        val settings = settingsModel(initial)
        val first = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { settings.saveProvider(any(), null) } coAnswers {
            attempts += firstArg<AIProviderConfig>()
            if (attempts.size == 1) first.await()
        }
        val owner = pluginOwner()
        compose.setContent {
            Services(owner) {
                SettingsScreen(settings, onNavigateBack = { exits++ }, standaloneSection = SettingsSection.Providers)
            }
        }
        compose.onNodeWithTag("providers_library_search").performTextInput(initial.baseUrl)
        compose.onNodeWithTag("providers_library_list").performScrollToNode(hasText(initial.name))
        compose.onNodeWithText(initial.name).performClick()
        compose.onNode(hasSetTextAction() and hasText(initial.name)).performScrollTo().performTextReplacement("Draft")
        back()
        compose.onNode(hasSetTextAction() and hasText("Draft")).assertExists()
        compose.runOnIdle { first.completeExceptionally(java.io.IOException("offline")) }
        compose.onNodeWithText(compose.activity.getString(R.string.provider_write_failed)).assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.common_retry)).performClick()
        compose.onNodeWithTag("providers_library_list").assertExists()
        compose.runOnIdle {
            assertEquals(listOf(initial.copy(name = "Draft"), initial.copy(name = "Draft")), attempts)
        }
    }

    private fun back() = compose.onNodeWithContentDescription(
        compose.activity.getString(R.string.common_back)
    ).performClick()

    @Composable private fun Services(owner: ViewModelStoreOwner, content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
            AIEditorTheme { content() }
        }
    }

    private fun pluginOwner(): ViewModelStoreOwner {
        val plugins = mockk<PluginViewModel>(relaxed = true)
        every { plugins.providers } returns MutableStateFlow(emptyList())
        return object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore().apply {
                put(
                    "androidx.lifecycle.ViewModelProvider.DefaultKey:${PluginViewModel::class.java.canonicalName}",
                    plugins
                )
            }
        }
    }

    @Test fun listToggleSurvivesUntouchedDraftButExplicitEditorToggleWins() {
        val initial = fixture()
        val settings = settingsModel(initial)
        val latestProviders = MutableStateFlow(listOf(initial))
        every { settings.providers } returns latestProviders
        val overrides = mutableListOf<Boolean?>()
        coEvery { settings.saveProvider(any(), null) } coAnswers {
            overrides += null
            stored = firstArg<AIProviderConfig>().copy(isEnabled = stored.isEnabled)
        }
        coEvery { settings.saveProvider(any(), true) } coAnswers {
            overrides += true
            stored = firstArg<AIProviderConfig>().copy(isEnabled = true)
        }
        val owner = pluginOwner()
        compose.setContent {
            Services(owner) {
                SettingsScreen(settings, onNavigateBack = { exits++ }, standaloneSection = SettingsSection.Providers)
            }
        }
        compose.onNodeWithTag("providers_library_search").performTextInput(initial.baseUrl)
        compose.onNodeWithTag("providers_library_list").performScrollToNode(hasText(initial.name))
        compose.onNodeWithText(initial.name).performClick()
        compose.onNode(hasSetTextAction() and hasText(initial.name)).performScrollTo().performTextReplacement("Renamed fixture")
        compose.runOnIdle {
            stored = stored.copy(isEnabled = false)
            latestProviders.value = listOf(initial.copy(isEnabled = false))
        }
        back()
        compose.runOnIdle {
            assertEquals(listOf<Boolean?>(null), overrides)
            assertEquals(false, stored.isEnabled)
        }

        compose.onNodeWithTag("providers_library_list").performScrollToNode(hasText(initial.name))
        compose.onNodeWithText(initial.name).performClick()
        val enabled = compose.onNodeWithTag("provider_detail_enabled")
        enabled.performScrollTo().performClick()
        back()
        compose.runOnIdle {
            assertEquals(listOf(null, true), overrides)
            assertEquals(true, stored.isEnabled)
        }
    }

    private fun editorModel(initial: AIProviderConfig): SettingsViewModel {
        val settings = mockk<SettingsViewModel>(relaxed = true)
        every { settings.fetchState } returns MutableStateFlow(FetchState.Idle)
        every { settings.autoRemoveStaleModels } returns MutableStateFlow(false)
        every { settings.testResults } returns MutableStateFlow(emptyMap())
        every { settings.providers } returns MutableStateFlow(listOf(initial))
        every { settings.testing } returns MutableStateFlow(emptySet())
        every { settings.proxyTestState } returns MutableStateFlow(SettingsViewModel.ProxyTestUiState.Idle)
        every { settings.dashboardTestState } returns MutableStateFlow(ProviderDashboardState.Idle)
        every { settings.dashboardScripts } returns MutableStateFlow(emptyList())
        every { settings.modelMetadata } returns MutableStateFlow(emptyMap())
        return settings
    }

    private fun settingsModel(initial: AIProviderConfig): SettingsViewModel = editorModel(initial).also { settings ->
        // SettingsScreen collects these public states even when only Providers is visible.
        every { settings.logLevel } returns MutableStateFlow(LogLevel.NONE)
        every { settings.logViewerState } returns MutableStateFlow(LogViewerUiState())
        every { settings.mcpEntries } returns MutableStateFlow(emptyList())
        every { settings.mcpStatuses } returns MutableStateFlow(emptyList())
        every { settings.mcpReloading } returns MutableStateFlow(false)
        every { settings.skills } returns MutableStateFlow(emptyList())
        every { settings.skillSaveState } returns MutableStateFlow(SkillSaveRequest(0, SkillSaveState.Idle))
        every { settings.skillImportState } returns MutableStateFlow(SkillImportState.Idle)
        every { settings.skillExportState } returns MutableStateFlow(SkillExportState.Idle)
        every { settings.skillDeleting } returns MutableStateFlow(null)
        every { settings.skillMoveResult } returns MutableStateFlow<SkillMoveResult?>(null)
        every { settings.marketSources } returns MutableStateFlow<List<Pair<String, String>>>(emptyList())
        every { settings.marketSourceId } returns MutableStateFlow("")
        every { settings.marketSkills } returns MutableStateFlow<List<MarketSkillUi>>(emptyList())
        every { settings.marketTranslations } returns MutableStateFlow<Map<String, SkillTranslation>>(emptyMap())
        every { settings.marketCategories } returns MutableStateFlow<Map<String, List<String>>>(emptyMap())
        every { settings.marketLoading } returns MutableStateFlow(false)
        every { settings.marketAlert } returns MutableStateFlow<MarketAlert?>(null)
        every { settings.marketDetail } returns MutableStateFlow<MarketDetailUi?>(null)
        every { settings.subAgents } returns MutableStateFlow(emptyList())
        every { settings.subAgentSaveState } returns MutableStateFlow(SubAgentSaveState.Idle)
        every { settings.skillBindingSaveState } returns MutableStateFlow(SkillBindingSaveState())
        every { settings.subAgentDeleting } returns MutableStateFlow(null)
        every { settings.globalRules } returns MutableStateFlow(emptyList())
        every { settings.projectRules } returns MutableStateFlow(emptyList())
        every { settings.currentProjectName } returns MutableStateFlow("")
        every { settings.disableSafetyInterception } returns MutableStateFlow(false)
        every { settings.keepaliveEnabled } returns MutableStateFlow(false)
        every { settings.screenOnEnabled } returns MutableStateFlow(false)
        every { settings.agentSoundEnabled } returns MutableStateFlow(false)
        every { settings.startupSessionMode } returns MutableStateFlow(StartupSessionMode.NEW_SESSION)
        every { settings.firstByteTimeoutSec } returns MutableStateFlow(60)
        every { settings.streamIdleTimeoutSec } returns MutableStateFlow(60)
        every { settings.maxNetworkRetries } returns MutableStateFlow(0)
        every { settings.enterToSend } returns MutableStateFlow(false)
        every { settings.sendFileMaxSizeMb } returns MutableStateFlow(10)
        every { settings.deleteExternalWorkspaceSessions } returns MutableStateFlow(false)
        every { settings.backgroundImagePath } returns MutableStateFlow(null)
        every { settings.backgroundAlpha } returns MutableStateFlow(1f)
        every { settings.languageTag } returns MutableStateFlow("zh")
        every { settings.defaultModelProviderId } returns MutableStateFlow("")
        every { settings.visionProviderId } returns MutableStateFlow("")
        every { settings.visionModel } returns MutableStateFlow("")
        every { settings.compactionProviderId } returns MutableStateFlow("")
        every { settings.compactionModel } returns MutableStateFlow("")
        every { settings.titleProviderId } returns MutableStateFlow("")
        every { settings.titleModel } returns MutableStateFlow("")
        every { settings.imageGenProviderId } returns MutableStateFlow("")
        every { settings.imageGenModel } returns MutableStateFlow("")
        every { settings.memoryProviderId } returns MutableStateFlow("")
        every { settings.memoryModel } returns MutableStateFlow("")
        every { settings.ocrForTextOnlyModels } returns MutableStateFlow(false)
        every { settings.tessdataStatus } returns MutableStateFlow(TessdataStatus(emptyList()))
        every { settings.tessdataState } returns MutableStateFlow(TessdataState.Idle)
        every { settings.profiles } returns MutableStateFlow(emptyList())
        every { settings.activeProfileId } returns MutableStateFlow("")
        every { settings.defaultContainerId } returns MutableStateFlow("")
        every { settings.containerOsMap } returns MutableStateFlow(emptyMap())
        every { settings.tokenStats } returns MutableStateFlow(TokenStatsUiState())
        every { settings.containerAnnouncementText } returns MutableStateFlow("")
        every { settings.containerAnnouncementOutdated } returns MutableStateFlow(false)
        every { settings.imageCatalog } returns MutableStateFlow(emptyList())
        every { settings.containerImageDownload } returns MutableStateFlow(ContainerImageDownloadUiState.Idle)
        every { settings.containerReset } returns MutableStateFlow(null)
        every { settings.imageSourceOptions } returns MutableStateFlow(emptyList())
        every { settings.selectedImageSource } returns MutableStateFlow("")
        every { settings.downloadedImages } returns MutableStateFlow(emptyMap())
        every { settings.sourceUnavailableIds } returns MutableStateFlow(emptySet())
        every { settings.terminalSettings } returns MutableStateFlow(TerminalSettings())
        every { settings.proxyConfig } returns MutableStateFlow(ProxyConfig())
    }

    private fun fixture() = AIProviderConfig(
        id = "provider-recovery-fixture",
        name = "Recovery fixture",
        type = ProviderType.OPENAI,
        apiKey = "test-key",
        baseUrl = "https://restore-fixture.invalid/v1",
        defaultModel = "test-model-a",
        models = listOf("test-model-a", "test-model-b"),
        selectedModel = "test-model-b",
        customHeaders = mapOf("X-Fixture" to "recovery"),
        fallbackChain = listOf(
            FallbackTarget("test-backup-a", "test-model-c"),
            FallbackTarget("test-backup-b", "test-model-d")
        ),
        fallbackProviderId = "test-backup-a",
        fallbackModel = "test-model-c",
    )
}
