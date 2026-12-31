package com.aharou.feature.settings.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.aharou.R
import com.aharou.core.theme.AIEditorTheme
import com.aharou.core.translation.OfflineTranslation
import com.aharou.core.translation.TranslationEntryPoint
import com.aharou.core.translation.TranslationModelState
import com.aharou.core.ui.AppTextField
import com.aharou.feature.plugin.presentation.PluginViewModel
import com.aharou.feature.settings.data.account.AccountProviderKind
import com.aharou.feature.settings.data.account.AccountProviderManager
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.FallbackTarget
import com.aharou.feature.settings.domain.model.KeyRotationStrategy
import com.aharou.feature.settings.domain.model.ProviderDashboardState
import com.aharou.feature.settings.domain.model.ProviderKey
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.model.ProxyType
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import com.aharou.feature.settings.data.local.ProviderPreset
import com.aharou.feature.settings.presentation.component.AccountProviderEntryPoint
import com.aharou.feature.settings.presentation.component.ProviderConnectionSummary
import com.aharou.feature.settings.presentation.component.ProviderEditorScreen
import dagger.hilt.android.EntryPointAccessors
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import androidx.compose.ui.test.assertIsNotEnabled
import com.aharou.feature.agent.domain.middleware.RequestMiddleware
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertTrue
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
class ProviderEditorNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val saves = mutableListOf<AIProviderConfig>()
    private var exits = 0
    private lateinit var reopen: (AIProviderConfig) -> Unit

    @Before fun isolateServices() {
        val translation = mockk<OfflineTranslation>(relaxed = true)
        every { translation.enabled } returns MutableStateFlow(false)
        every { translation.modelState } returns MutableStateFlow(TranslationModelState.READY)
        val translationEntry = mockk<TranslationEntryPoint>()
        every { translationEntry.translation() } returns translation
        val accounts = mockk<AccountProviderManager>(relaxed = true)
        every { accounts.kind(any()) } answers {
            if (firstArg<String>() == "https://account.invalid") AccountProviderKind.LOOMY else null
        }
        every { accounts.normalizeConfig(any()) } answers { firstArg<AIProviderConfig>() }
        val providerRepository = mockk<AIProviderRepository>(relaxed = true)
        val accountEntry = mockk<AccountProviderEntryPoint>()
        every { accountEntry.accountProviderManager() } returns accounts
        every { accountEntry.providerRepository() } returns providerRepository
        mockkStatic(EntryPointAccessors::class)
        every { EntryPointAccessors.fromApplication(any(), TranslationEntryPoint::class.java) } returns translationEntry
        every { EntryPointAccessors.fromApplication(any(), AccountProviderEntryPoint::class.java) } returns accountEntry
    }

    @After fun clearServices() = unmockkStatic(EntryPointAccessors::class)

    @Test fun apiKeyVisibilityToggleHas48dpTargetAndPreservesKey() {
        val initial = fixture().copy(multiKeyEnabled = false)
        open(initial)
        val show = compose.activity.getString(R.string.provider_show_api_key)
        val hide = compose.activity.getString(R.string.provider_hide_api_key)
        val keyField = compose.onNode(hasSetTextAction() and hasText(
            compose.activity.getString(R.string.provider_api_key)
        ))
        val unchangedKey = SemanticsMatcher.expectValue(
            SemanticsProperties.InputText, AnnotatedString(initial.apiKey)
        )
        keyField.performScrollTo().assert(unchangedKey)
        keyField.assertIsNotFocused()
        keyField.assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
        compose.onNodeWithContentDescription(show).assertIsDisplayed().assertHasClickAction()
            .assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp).performClick()
        compose.onNodeWithContentDescription(show).assertDoesNotExist()
        keyField.assert(unchangedKey)
        keyField.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Password))
        keyField.assertIsNotFocused()
        compose.onNodeWithContentDescription(hide).assertIsDisplayed().assertHasClickAction()
            .assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp).performClick()
        compose.onNodeWithContentDescription(hide).assertDoesNotExist()
        compose.onNodeWithContentDescription(show).assertIsDisplayed().assertHasClickAction()
            .assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
        keyField.assert(unchangedKey)
        keyField.assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
        keyField.assertIsNotFocused()
        compose.runOnIdle { assertEquals(emptyList<AIProviderConfig>(), saves) }
        back()
        compose.runOnIdle {
            assertTrue(saves.isEmpty())
            assertEquals(1, exits)
        }
    }

    @Test fun apiKeyVisibilityTogglePreservesFocusedSelectionAndSubsequentEdit() {
        val initial = fixture().copy(multiKeyEnabled = false)
        open(initial)
        val show = compose.activity.getString(R.string.provider_show_api_key)
        val hide = compose.activity.getString(R.string.provider_hide_api_key)
        val keyField = compose.onNode(hasSetTextAction() and hasText(
            compose.activity.getString(R.string.provider_api_key)
        ))
        val selection = TextRange(2, 7)
        val selectedRange = SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, selection)
        val unchangedKey = SemanticsMatcher.expectValue(
            SemanticsProperties.InputText, AnnotatedString(initial.apiKey)
        )
        keyField.performScrollTo().performClick()
        keyField.performTextInputSelection(selection)
        keyField.assertIsFocused().assert(selectedRange).assert(unchangedKey)
        compose.onNodeWithContentDescription(show).performClick()
        keyField.assertIsFocused().assert(selectedRange).assert(unchangedKey)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Password))
        compose.onNodeWithContentDescription(hide).performClick()
        keyField.assertIsFocused().assert(selectedRange).assert(unchangedKey)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
        keyField.performTextInput("updated")
        val editedKey = initial.apiKey.replaceRange(selection.start, selection.end, "updated")
        keyField.assertIsFocused().assert(SemanticsMatcher.expectValue(
            SemanticsProperties.InputText, AnnotatedString(editedKey)
        ))
        compose.runOnIdle { assertTrue(saves.isEmpty()) }
        back()
        compose.runOnIdle {
            assertEquals(1, saves.size)
            assertEquals(editedKey, saves.single().apiKey)
            assertEquals(1, exits)
        }
    }

    @Test fun sharedTextFieldKeepsStringContractAcrossExternalUpdatesAndRejectedEdits() {
        val value = mutableStateOf("seed")
        val acceptEdits = mutableStateOf(true)
        val edits = mutableListOf<String>()
        compose.setContent {
            AIEditorTheme {
                AppTextField(
                    value = value.value,
                    onValueChange = {
                        edits += it
                        if (acceptEdits.value) value.value = it
                    },
                    modifier = Modifier.testTag("shared_text_field")
                )
            }
        }
        val field = compose.onNodeWithTag("shared_text_field")
        field.assertIsNotFocused()
        compose.runOnIdle { value.value = "ABCDE" }
        field.assertIsNotFocused().assert(SemanticsMatcher.expectValue(
            SemanticsProperties.InputText, AnnotatedString("ABCDE")
        ))
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
        field.performClick()
        field.performTextInputSelection(TextRange(1, 4))
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
        field.performTextInput("x")
        field.assertIsFocused().assert(SemanticsMatcher.expectValue(
            SemanticsProperties.InputText, AnnotatedString("AxE")
        ))
        compose.runOnIdle {
            assertEquals(listOf("AxE"), edits)
            acceptEdits.value = false
            value.value = "reset"
        }
        field.assertIsFocused().assert(SemanticsMatcher.expectValue(
            SemanticsProperties.InputText, AnnotatedString("reset")
        ))
        field.performTextReplacement("rejected")
        field.assertIsFocused().assert(SemanticsMatcher.expectValue(
            SemanticsProperties.InputText, AnnotatedString("reset")
        ))
        field.performTextInputSelection(TextRange(1, 3))
        compose.runOnIdle { assertEquals(listOf("AxE", "rejected"), edits) }
        field.performTextInput("Y")
        field.assertIsFocused().assert(SemanticsMatcher.expectValue(
            SemanticsProperties.InputText, AnnotatedString("reset")
        ))
        compose.runOnIdle {
            assertEquals(listOf("AxE", "rejected", "rYet"), edits)
            value.value = "Z"
        }
        field.assertIsFocused().assert(SemanticsMatcher.expectValue(
            SemanticsProperties.InputText, AnnotatedString("Z")
        )).assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(1)))
        compose.runOnIdle { assertEquals(listOf("AxE", "rejected", "rYet"), edits) }
    }

    @Test fun modelShortcutScrollsToInlineSectionAndKeepsDraftUntilSave() {
        val initial = fixture()
        open(initial)
        compose.onNodeWithTag("provider_detail_tabs").assertDoesNotExist()
        compose.onNodeWithTag("provider_detail_enabled").assertIsOn().performClick().assertIsOff()
            .performClick().assertIsOn()
        compose.runOnIdle { assertEquals(emptyList<AIProviderConfig>(), saves) }
        compose.onNode(hasSetTextAction() and hasText(initial.name))
            .performScrollTo().performTextReplacement("Renamed fixture")
        compose.onNodeWithTag("provider_detail_models").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText(
            compose.activity.getString(R.string.provider_models_count, initial.models.size)
        ).assertIsDisplayed()
        compose.onNode(hasSetTextAction() and hasText("Renamed fixture")).performScrollTo().assertIsDisplayed()
        back()
        compose.runOnIdle {
            assertEquals(initial.copy(name = "Renamed fixture"), saves.single())
            assertEquals(1, exits)
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun smallWindowModelShortcutAndDraftSurviveViewportShrinkUntilSave() {
        val models = (1..20).map { "small-window-model-$it" }
        val initial = fixture().copy(models = models, defaultModel = models.first(), selectedModel = models.first())
        val draft = "Small-window draft"
        // Resize a measured viewport rather than claim synthetic IME delivery to Compose.
        val viewportHeight = mutableStateOf(480.dp)
        open(initial, viewportHeight)
        compose.runOnIdle {
            val decor = compose.activity.window.decorView
            val density = decor.resources.displayMetrics.density
            assertEquals(360f, decor.width / density, 0.5f)
            assertEquals(640f, decor.height / density, 0.5f)
        }
        compose.onNodeWithTag("provider_test_viewport")
            .assertWidthIsEqualTo(360.dp).assertHeightIsEqualTo(480.dp)
        compose.onNodeWithTag("provider_detail_models").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText(
            compose.activity.getString(R.string.provider_models_count, models.size)
        ).assertIsDisplayed()
        compose.onNode(hasSetTextAction() and hasText(initial.name))
            .performScrollTo().performClick().performTextReplacement(draft)
        compose.onNode(hasSetTextAction() and hasText(draft)).assertIsFocused().assertTextContains(draft)
        compose.runOnIdle {
            assertTrue(saves.isEmpty())
            assertEquals(0, exits)
            viewportHeight.value = 280.dp
        }
        compose.onNodeWithTag("provider_test_viewport")
            .assertWidthIsEqualTo(360.dp).assertHeightIsEqualTo(280.dp)
        val list = compose.onNodeWithTag("provider_editor_content")
        list.performScrollToNode(hasText(models.last()))
        val lastModel = compose.onNodeWithText(models.last()).assertIsDisplayed()
        val listBounds = list.getUnclippedBoundsInRoot()
        val lastBounds = lastModel.getUnclippedBoundsInRoot()
        assertTrue(lastBounds.top >= listBounds.top)
        assertTrue(lastBounds.bottom <= listBounds.bottom)
        compose.runOnIdle {
            assertTrue(saves.isEmpty())
            assertEquals(0, exits)
        }
        back()
        compose.runOnIdle {
            assertEquals(initial.copy(name = draft), saves.single())
            assertEquals(1, exits)
        }
    }

    @Test fun manyModelsAndKeyManagementRemainReachableOnSinglePage() {
        val models = (1..12).map { "fixture-model-$it" }
        open(fixture().copy(models = models, defaultModel = models.first(), selectedModel = models.first()))
        compose.onNodeWithTag("provider_detail_tabs").assertDoesNotExist()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(models.last()))
        compose.onNodeWithText(models.last()).assertIsDisplayed()
        compose.onNodeWithTag("provider_editor_content").performScrollToNode(
            hasTestTag("provider_detail_section_connection")
        )
        val connection = compose.onNodeWithTag("provider_detail_section_connection")
        connection.assertIsDisplayed()
        if (connection.fetchSemanticsNode().config[SemanticsProperties.StateDescription] ==
            compose.activity.getString(R.string.provider_detail_state_collapsed)
        ) connection.performClick()
        compose.onNodeWithTag("provider_editor_content").performScrollToNode(
            hasText(compose.activity.getString(R.string.provider_multi_key_manage))
        )
        compose.onNodeWithText(compose.activity.getString(R.string.provider_multi_key_manage))
            .assertIsDisplayed().performClick()
        compose.onNodeWithTag("provider_editor_content").performScrollToNode(
            hasText(compose.activity.getString(R.string.provider_multi_key_add))
        )
        compose.onNodeWithText(compose.activity.getString(R.string.provider_multi_key_add))
            .performClick()
        val thirdKeyLabel = compose.activity.getString(R.string.provider_multi_key_item, 3)
        assertTrue(compose.onAllNodesWithText(thirdKeyLabel).fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun proxyFieldsAndConnectivityTestStayInsideConnectionSection() {
        open(fixture())
        compose.onNodeWithTag("provider_editor_content").performScrollToNode(
            hasTestTag("provider_detail_section_connection")
        )
        val connection = compose.onNodeWithTag("provider_detail_section_connection")
        connection.assertIsDisplayed()
        if (connection.fetchSemanticsNode().config[SemanticsProperties.StateDescription] ==
            compose.activity.getString(R.string.provider_detail_state_collapsed)
        ) connection.performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.proxy_title))
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.proxy_enable))
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.proxy_username))
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.proxy_test_title))
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("provider_detail_tabs").assertDoesNotExist()
    }

    @Test fun expandingEditingAndCollapsingMiddlewareKeepsDraftUntilBackSave() {
        val initial = fixture()
        open(initial)
        val section = compose.onNodeWithTag("provider_detail_section_middleware")
        compose.onNodeWithTag("provider_detail_tabs").assertDoesNotExist()
        section.performScrollTo().assert(SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, compose.activity.getString(R.string.provider_detail_state_collapsed)
        ))
        compose.onNode(hasSetTextAction() and hasText(initial.requestMiddleware)).assertDoesNotExist()
        section.assertIsDisplayed().performClick()
        section.assert(SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, compose.activity.getString(R.string.provider_detail_state_expanded)
        ))
        val changed = "{\"params\":{\"temperature\":0.4}}"
        compose.onNode(hasSetTextAction() and hasText(initial.requestMiddleware))
            .performScrollTo().performTextReplacement(changed)
        section.performScrollTo().performClick()
        section.assert(SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, compose.activity.getString(R.string.provider_detail_state_collapsed)
        ))
        compose.onNode(hasSetTextAction() and hasText(changed)).assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<AIProviderConfig>(), saves) }
        section.performClick()
        compose.onNode(hasSetTextAction() and hasText(changed)).performScrollTo().assertIsDisplayed()
        back()
        compose.runOnIdle { assertEquals(initial.copy(requestMiddleware = changed), saves.single()) }
    }

    @Test fun overviewEnableSwitchKeepsPluginReferenceAndHiddenConfiguration() {
        val initial = fixture().copy(pluginProviderRef = "fixture-plugin:provider")
        open(initial)
        compose.onNodeWithTag("provider_detail_enabled").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.provider_detail_source_plugin)).assertExists()
        back()
        compose.runOnIdle {
            assertEquals(initial.copy(isEnabled = false), saves.single())
            assertEquals(initial.pluginProviderRef, saves.single().pluginProviderRef)
        }
    }

    @Test fun listSummaryShowsEffectiveModelAndConfiguredLimitWithoutConnectivityClaims() {
        val initial = fixture()
        compose.setContent { AIEditorTheme { ProviderConnectionSummary(initial) } }
        compose.onNodeWithTag("provider_detail_model_summary_${initial.id}")
            .assertTextContains(
                compose.activity.getString(
                    R.string.provider_detail_current_model,
                    initial.effectiveModel
                )
            )
        compose.onNodeWithTag("provider_detail_runtime_summary_${initial.id}")
            .assertTextContains(
                compose.activity.getString(
                    R.string.provider_detail_limit_count,
                    initial.maxConcurrentRequests
                ),
                substring = true
            )
            .assertTextContains(compose.activity.getString(R.string.provider_detail_proxy_custom), substring = true)
    }

    private fun removeModel(model: String) {
        compose.onNodeWithTag("provider_editor_content")
            .performScrollToNode(hasText(model))
        val modelRow = compose.onNode(hasClickAction() and hasText(model)).assertIsDisplayed()
        val rowBounds = modelRow.fetchSemanticsNode().boundsInRoot
        modelRow.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        val deletes = compose.onAllNodesWithText(compose.activity.getString(R.string.common_delete))
        val target = deletes.fetchSemanticsNodes().indices.first {
            deletes[it].fetchSemanticsNode().boundsInRoot.center.y in rowBounds.top..rowBounds.bottom
        }
        deletes[target].performClick()
        compose.waitForIdle()
    }

    @Test fun removingSelectedModelFallsBackAndClearingModelsClearsSelection() {
        open(fixture().copy(
            models = listOf("fixture-model", "fixture-second", "fixture-third"),
            defaultModel = "fixture-second",
            selectedModel = "fixture-third"
        ))

        removeModel("fixture-third")
        compose.runOnIdle {
            assertEquals(listOf("fixture-model", "fixture-second"), saves.last().models)
            assertEquals("fixture-second", saves.last().defaultModel)
            assertEquals("fixture-model", saves.last().selectedModel)
        }

        removeModel("fixture-model")
        compose.runOnIdle {
            assertEquals(listOf("fixture-second"), saves.last().models)
            assertEquals("fixture-second", saves.last().defaultModel)
            assertEquals("fixture-second", saves.last().selectedModel)
        }

        removeModel("fixture-second")
        compose.runOnIdle {
            assertEquals(emptyList<String>(), saves.last().models)
            assertEquals("", saves.last().defaultModel)
            assertEquals("", saves.last().selectedModel)
        }
    }

    @Test fun newProviderWithPresetModelsSavesFirstModelAsDefault() {
        val preset = ProviderPreset(
            id = "fixture-preset", name = "Fixture preset", type = ProviderType.OPENAI.name,
            baseUrl = "https://fixture.invalid/v1", models = listOf("preset-model-a", "preset-model-b"))
        openNew(preset)
        back()
        compose.runOnIdle {
            assertEquals(1, saves.size)
            assertEquals("preset-model-a", saves.single().defaultModel)
            assertEquals("preset-model-a", saves.single().selectedModel)
        }
    }

    @Test fun newBlankProviderCanClearLastSavedModel() {
        openNew(null)
        compose.onNodeWithContentDescription(
            compose.activity.getString(R.string.provider_add_model)
        ).performClick()
        compose.onNode(hasSetTextAction() and hasText(
            compose.activity.getString(R.string.provider_model_name)
        )).performScrollTo().performTextInput("blank-model")
        compose.onNodeWithText(compose.activity.getString(R.string.common_add)).performClick()
        compose.waitForIdle()
        assertEquals(listOf("blank-model"), saves.single().models)

        removeModel("blank-model")
        compose.runOnIdle {
            assertEquals(emptyList<String>(), saves.last().models)
            assertEquals("", saves.last().defaultModel)
            assertEquals("", saves.last().selectedModel)
        }
        val savesAfterDelete = saves.size
        back()
        compose.runOnIdle {
            assertEquals(savesAfterDelete, saves.size)
            assertEquals(emptyList<String>(), saves.last().models)
            assertEquals("", saves.last().defaultModel)
            assertEquals("", saves.last().selectedModel)
        }
    }

    private fun openNew(preset: ProviderPreset?) {
        val visible = mutableStateOf(true)
        val settings = mockk<SettingsViewModel>(relaxed = true)
        every { settings.fetchState } returns MutableStateFlow(FetchState.Idle)
        every { settings.autoRemoveStaleModels } returns MutableStateFlow(false)
        every { settings.testResults } returns MutableStateFlow(emptyMap())
        every { settings.providers } returns MutableStateFlow(emptyList())
        every { settings.testing } returns MutableStateFlow(emptySet())
        every { settings.proxyTestState } returns MutableStateFlow(SettingsViewModel.ProxyTestUiState.Idle)
        every { settings.dashboardTestState } returns MutableStateFlow(ProviderDashboardState.Idle)
        every { settings.dashboardScripts } returns MutableStateFlow(emptyList())
        every { settings.modelMetadata } returns MutableStateFlow(emptyMap())
        val plugins = mockk<PluginViewModel>(relaxed = true)
        every { plugins.providers } returns MutableStateFlow(emptyList())
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore().apply {
                put(
                    "androidx.lifecycle.ViewModelProvider.DefaultKey:${PluginViewModel::class.java.canonicalName}",
                    plugins
                )
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                AIEditorTheme {
                    if (visible.value) {
                        ProviderEditorScreen(settings, null, { exits++; visible.value = false },
                            { saves += it }, presetPrefill = preset)
                    }
                }
            }
        }
    }

    private fun open(initial: AIProviderConfig, viewportHeight: State<Dp>? = null) {
        val editing = mutableStateOf(initial)
        val visible = mutableStateOf(true)
        reopen = { next -> compose.runOnIdle { editing.value = next; visible.value = true } }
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
        val plugins = mockk<PluginViewModel>(relaxed = true)
        every { plugins.providers } returns MutableStateFlow(emptyList())
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore().apply {
                put(
                    "androidx.lifecycle.ViewModelProvider.DefaultKey:${PluginViewModel::class.java.canonicalName}",
                    plugins
                )
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                AIEditorTheme {
                    if (visible.value) {
                        key(editing.value) {
                            Box(
                                modifier = viewportHeight?.let {
                                    Modifier.fillMaxWidth().height(it.value).testTag("provider_test_viewport")
                                } ?: Modifier
                            ) {
                                ProviderEditorScreen(settings, editing.value, { exits++; visible.value = false },
                                    { saves += it })
                            }
                        }
                    }
                }
            }
        }
    }

    private fun back() = compose.onNodeWithContentDescription(
        compose.activity.getString(R.string.common_back)
    ).performClick()

    @Test
    fun openaiShortcutSavesFalseAndPreservesNestedRaw() {
        val raw = """{"enabled":false,"modelMap":{"alias":"actual"},"future":{"keep":[false,null]}}"""
        open(fixture().copy(type = ProviderType.OPENAI, requestMiddleware = raw))
        compose.onNodeWithTag("provider_detail_section_middleware").performScrollTo().performClick()
        compose.onNodeWithTag("provider_parallel_tool_calls").performScrollTo().performClick()
        compose.onNodeWithText("禁用").performClick()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.runOnIdle {
            val saved = RequestMiddleware.shortcutRoot(saves.single().requestMiddleware)
            assertEquals(JsonPrimitive(false), saved["parallelToolCalls"])
            assertEquals(
                RequestMiddleware.shortcutRoot(raw),
                kotlinx.serialization.json.JsonObject(saved - "parallelToolCalls")
            )
        }
    }

    @Test
    fun openaiShortcutDefaultClearsExplicitFalse() {
        open(fixture().copy(type = ProviderType.OPENAI, requestMiddleware = """{"parallelToolCalls":false}"""))
        compose.onNodeWithTag("provider_detail_section_middleware").performScrollTo().performClick()
        compose.onNodeWithTag("provider_parallel_tool_calls").performScrollTo().performClick()
        compose.onNodeWithText("跟随服务端").performClick()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.runOnIdle {
            assertEquals(
                null,
                RequestMiddleware.parseConfig(saves.single().requestMiddleware)?.parallelToolCalls
            )
        }
    }

    @Test
    fun cacheHourPreferenceSavesWithoutEnablingBreakpoints() {
        open(fixture().copy(type = ProviderType.ANTHROPIC, anthropicCacheBreakpoints = false, requestMiddleware = "{}"))
        compose.onNodeWithTag("provider_detail_section_middleware").performScrollTo().performClick()
        compose.onNodeWithTag("provider_anthropic_cache_one_hour").performScrollTo().performClick()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.runOnIdle {
            assertEquals(true, RequestMiddleware.parseConfig(saves.single().requestMiddleware)?.anthropicCacheOneHour)
            assertEquals(false, saves.single().anthropicCacheBreakpoints)
        }
    }

    @Test
    fun malformedRawDisablesShortcutInsteadOfResettingIt() {
        open(fixture().copy(type = ProviderType.OPENAI, requestMiddleware = "{"))
        compose.onNodeWithTag("provider_detail_section_middleware").performScrollTo().performClick()
        compose.onNodeWithTag("provider_parallel_tool_calls").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("请求中间件 JSON、字段类型或版本无效。请先修正原文，快捷设置不会覆盖原配置。").assertExists()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.runOnIdle { assertTrue(saves.all { it.requestMiddleware == "{" }) }
    }

    @Test fun geminiHidesNativeShortcuts() = assertNoShortcut(ProviderType.GEMINI)
    @Test fun localHidesNativeShortcuts() = assertNoShortcut(ProviderType.LOCAL)

    @Test
    fun shortcutPreferencesSurviveReopenAndStayIsolatedAcrossRoutes() {
        open(fixture().copy(type = ProviderType.ANTHROPIC, anthropicCacheBreakpoints = false, requestMiddleware = "{}"))
        compose.onNodeWithTag("provider_detail_section_middleware").performScrollTo().performClick()
        compose.onNodeWithText(
            compose.activity.getString(R.string.provider_cache_one_hour_inactive_description)
        ).assertExists()
        compose.onNodeWithTag("provider_anthropic_cache_one_hour").performScrollTo().performClick()
        back()
        val persisted = compose.runOnIdle {
            assertEquals(1, saves.size)
            assertEquals(false, saves.single().anthropicCacheBreakpoints)
            saves.single()
        }
        reopen(persisted)
        compose.onNodeWithTag("provider_detail_section_middleware").performScrollTo().performClick()
        compose.onNodeWithTag("provider_anthropic_cache_one_hour").performScrollTo().assertIsOn()
        reopen(fixture().copy(id = "other-native", type = ProviderType.ANTHROPIC, requestMiddleware = "{}"))
        compose.onNodeWithTag("provider_detail_section_middleware").performScrollTo().performClick()
        compose.onNodeWithTag("provider_anthropic_cache_one_hour").performScrollTo().assertIsOff()
        reopen(persisted.copy(id = "account-provider", baseUrl = "https://account.invalid"))
        compose.onNodeWithTag("provider_detail_section_middleware").performScrollTo().performClick()
        compose.onNodeWithTag("provider_anthropic_cache_one_hour").assertDoesNotExist()
        compose.onNodeWithTag("provider_parallel_tool_calls").assertDoesNotExist()
        reopen(persisted.copy(id = "plugin-provider", pluginProviderRef = "fixture-plugin:provider"))
        compose.onNodeWithTag("provider_detail_section_middleware").performScrollTo().performClick()
        compose.onNodeWithTag("provider_anthropic_cache_one_hour").assertDoesNotExist()
        compose.onNodeWithTag("provider_parallel_tool_calls").assertDoesNotExist()
        reopen(persisted)
        compose.onNodeWithTag("provider_detail_section_middleware").performScrollTo().performClick()
        compose.onNodeWithTag("provider_anthropic_cache_one_hour").performScrollTo().assertIsOn()
        compose.runOnIdle { assertEquals(1, saves.size) }
    }

    private fun assertNoShortcut(type: ProviderType) {
        open(fixture().copy(type = type))
        compose.onNodeWithTag("provider_detail_section_middleware").performScrollTo().performClick()
        compose.onNodeWithTag("provider_parallel_tool_calls").assertDoesNotExist()
        compose.onNodeWithTag("provider_anthropic_cache_one_hour").assertDoesNotExist()
    }

    private fun fixture() = AIProviderConfig(
        id = "provider-navigation-fixture",
        name = "Fixture provider",
        type = ProviderType.OPENAI,
        apiKey = "fixture-key",
        multiKeyEnabled = true,
        apiKeys = listOf(ProviderKey("fixture-key", 2), ProviderKey("fixture-other-key", 3)),
        keyRotationStrategy = KeyRotationStrategy.ROUND_ROBIN,
        keyCooldownMinutes = 7,
        keySwitchStatusCodes = listOf(401, 429),
        baseUrl = "https://fixture.invalid/v1",
        defaultModel = "fixture-model",
        models = listOf("fixture-model", "fixture-second"),
        selectedModel = "fixture-second",
        useFullUrl = true,
        useResponseApi = true,
        anthropicCacheBreakpoints = false,
        openaiChatCacheKey = true,
        maxConcurrentRequests = 7,
        dashboardScriptPath = "fixture-dashboard.py",
        dashboardRefreshInterval = 10,
        customHeaders = mapOf("X-Fixture" to "fixture-value"),
        sortOrder = 4,
        proxyEnabled = true,
        proxyType = ProxyType.HTTP,
        proxyHost = "fixture.invalid",
        proxyPort = 1080,
        proxyUsername = "fixture-user",
        proxyPassword = "fixture-password",
        scriptParams = mapOf("fixture" to "value"),
        customIcon = "",
        fallbackChain = listOf(FallbackTarget("fixture-backup", "fixture-model")),
        fallbackProviderId = "fixture-backup",
        fallbackModel = "fixture-model",
        requestMiddleware = "{\"params\":{\"temperature\":0.2}}"
    )
}
