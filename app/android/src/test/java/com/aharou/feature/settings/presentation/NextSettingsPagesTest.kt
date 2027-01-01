package com.aharou.feature.settings.presentation

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.aharou.R
import com.aharou.core.theme.AIEditorTheme
import com.aharou.core.translation.OfflineTranslation
import com.aharou.core.translation.TranslationEntryPoint
import com.aharou.core.translation.TranslationModelState
import com.aharou.feature.settings.data.local.ProviderLibraryPreferences
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.model.ModelRouteStrategy
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.presentation.component.ModelRouteGroupsSection
import com.aharou.feature.settings.presentation.component.ProvidersSection
import dagger.hilt.android.EntryPointAccessors
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w411dp-h891dp")
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
@org.robolectric.annotation.SQLiteMode(org.robolectric.annotation.SQLiteMode.Mode.LEGACY)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.LEGACY)
class NextSettingsPagesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val provider =
        AIProviderConfig(
            "p",
            "OpenAI",
            ProviderType.OPENAI,
            "fixture",
            baseUrl = "https://example.invalid",
            defaultModel = "first",
            models = listOf("first", "second")
        )

    @Before fun isolateTranslationEntryPoint() {
        val translation = mockk<OfflineTranslation>(relaxed = true)
        every { translation.enabled } returns MutableStateFlow(false)
        every { translation.modelState } returns MutableStateFlow(TranslationModelState.READY)
        val entryPoint = mockk<TranslationEntryPoint>()
        every { entryPoint.translation() } returns translation
        mockkStatic(EntryPointAccessors::class)
        every { EntryPointAccessors.fromApplication(any(), TranslationEntryPoint::class.java) } returns entryPoint
    }

    @After fun clearTranslationEntryPoint() { unmockkStatic(EntryPointAccessors::class) }

    @Test fun routeEditorSavesClickOrderAndCanSelectTheCreatedGroup() {
        val groups = MutableStateFlow(emptyList<ModelRouteGroup>())
        val selected = MutableStateFlow("")
        val model = mockk<ModelRouteGroupViewModel>()
        every { model.groups } returns groups
        every { model.readError } returns MutableStateFlow(false)
        every { model.selectedGroupId } returns selected
        var saved = emptyList<ModelRouteMember>()
        coEvery { model.create(any(), any(), any()) } coAnswers {
            saved = secondArg()
            ModelRouteGroup("g", firstArg(), saved, thirdArg()).also { groups.value = listOf(it) }
        }
        coEvery { model.select("g") } coAnswers { selected.value = "g"; groups.value.single() }
        compose.setContent { AIEditorTheme { ModelRouteGroupsSection(listOf(provider), {}, model) } }
        compose.onNodeWithTag("route_group_create").performClick()
        compose.onNodeWithTag("route_group_name").performTextInput("ordered")
        compose.onNodeWithTag("route_group_strategy_selector").performClick()
        compose.onNodeWithTag("route_group_strategy_weighted").performClick()
        compose.onNodeWithText("OpenAI").performScrollTo().performClick()
        compose.onNodeWithTag("route_model_p_second").performScrollTo().performClick()
        compose.onNodeWithTag("route_model_p_first").performScrollTo().performClick()
        compose.onNodeWithTag("route_group_weight_up_0").performScrollTo().performClick()
        compose.onNodeWithTag("route_group_editor_models").performScrollToNode(hasText("模型 1 · second"))
        compose.onNodeWithText("模型 1 · second").assertIsDisplayed()
        compose.onNodeWithTag("route_group_move_up_0").assertIsNotEnabled()
        compose.onNodeWithTag("route_group_move_up_1").performScrollTo().assertIsEnabled()
        compose.onNodeWithTag("route_group_save").performClick()
        compose.waitForIdle()
        assertEquals(listOf(ModelRouteMember("p", "second", 2), ModelRouteMember("p", "first", 1)), saved)
        assertEquals(ModelRouteStrategy.WEIGHTED, groups.value.single().strategy)
        compose.onNodeWithTag("route_group_select_g").performScrollTo().performClick()
        compose.waitForIdle()
        coVerify(exactly = 1) { model.select("g") }
        compose.onNodeWithTag("route_group_select_g").assertIsNotEnabled()
    }

    @Test fun editingRepeatedRouteMembersKeepsDistinctSlotsAndRemovesOnlyOne() {
        val first = ModelRouteMember("p", "first", 2)
        val second = ModelRouteMember("p", "second", 1)
        val group =
            ModelRouteGroup(
                "repeated",
                "weighted",
                listOf(first, second, first.copy(weight = 3)),
                strategy = ModelRouteStrategy.WEIGHTED
            )
        val groups = MutableStateFlow(listOf(group))
        val model = mockk<ModelRouteGroupViewModel>()
        every { model.groups } returns groups
        every { model.readError } returns MutableStateFlow(false)
        every { model.selectedGroupId } returns MutableStateFlow("")
        var saved = emptyList<ModelRouteMember>()
        coEvery { model.update("repeated", any(), any(), any()) } coAnswers {
            saved = thirdArg()
            group.copy(name = secondArg(), models = saved, strategy = arg(3)).also { groups.value = listOf(it) }
        }
        compose.setContent { AIEditorTheme { ModelRouteGroupsSection(listOf(provider), {}, model) } }
        compose.onNodeWithText("weighted").performClick()
        compose.onNodeWithTag("route_group_editor_models").performScrollToNode(hasText("模型 1 · first"))
        compose.onNodeWithText("模型 1 · first").assertIsDisplayed()
        compose.onNodeWithText("3. first").assertIsDisplayed()
        compose.onNodeWithTag("route_group_remove_2").performScrollTo().performClick()
        compose.onNodeWithTag("route_group_save").performClick()
        compose.waitForIdle()
        assertEquals(listOf(first, second), saved)
    }

    @Test fun routeReadErrorKeepsListAndDraftButBlocksWritesUntilRecovery() {
        val group = ModelRouteGroup("g", "Saved route", listOf(ModelRouteMember("p", "first")))
        val groups = MutableStateFlow(listOf(group))
        val readError = MutableStateFlow(false)
        val model = mockk<ModelRouteGroupViewModel>()
        every { model.groups } returns groups
        every { model.readError } returns readError
        every { model.selectedGroupId } returns MutableStateFlow("")
        val draft = "Unsaved route"
        coEvery { model.update(group.id, draft, group.models, group.strategy) } coAnswers {
            group.copy(name = draft).also { groups.value = listOf(it) }
        }
        compose.setContent { AIEditorTheme { ModelRouteGroupsSection(listOf(provider), {}, model) } }

        val row = compose.onNodeWithText(group.name)
        val create = compose.onNodeWithTag("route_group_create")
        val select = compose.onNodeWithTag("route_group_select_g")
        val delete = compose.onNodeWithTag("route_group_delete_g")
        val confirm = compose.onNodeWithTag("route_group_delete_confirm")
        val error = compose.onNodeWithText(compose.activity.getString(R.string.route_group_read_failed))
        delete.performClick()
        confirm.assertIsEnabled()
        compose.runOnIdle { readError.value = true }
        confirm.assertIsNotEnabled()
        compose.runOnIdle { readError.value = false }
        confirm.assertIsEnabled()
        compose.runOnIdle { readError.value = true }
        compose.onNodeWithText(compose.activity.getString(R.string.common_cancel)).performClick()

        error.assertIsDisplayed()
        row.assertIsDisplayed().assertHasNoClickAction()
        val member = compose.activity.getString(R.string.route_group_member, 1, provider.name, "first")
        compose.onNodeWithText(member, substring = true).assertIsDisplayed()
        create.assertIsNotEnabled()
        select.assertIsNotEnabled()
        delete.assertIsNotEnabled()
        compose.onNodeWithText(compose.activity.getString(R.string.common_back)).assertIsEnabled()

        compose.runOnIdle { readError.value = false }
        error.assertDoesNotExist()
        create.assertIsEnabled()
        select.assertIsEnabled()
        delete.assertIsEnabled()
        row.performClick()

        val name = compose.onNodeWithTag("route_group_name")
        val save = compose.onNodeWithTag("route_group_save")
        name.performTextReplacement(draft)
        save.assertIsEnabled()
        compose.runOnIdle { readError.value = true }
        error.assertIsDisplayed()
        save.assertIsNotEnabled()
        name.assertTextContains(draft)
        compose.onNodeWithText(compose.activity.getString(R.string.common_cancel)).assertIsEnabled()

        compose.runOnIdle { readError.value = false }
        error.assertDoesNotExist()
        name.assertTextContains(draft)
        save.assertIsEnabled().performClick()
        compose.onNodeWithText(draft).assertIsDisplayed()
        coVerify(exactly = 1) { model.update(group.id, draft, group.models, group.strategy) }
    }

    @Test fun pendingEditorIsMountedAfterTheManagementTabWasSelected() {
        val state = androidx.compose.runtime.mutableStateOf(ToolsUiState(loading = false))
        val tools = mockk<ToolsViewModel>(relaxed = true)
        val scripts = mockk<com.aharou.feature.settings.presentation.component.ScriptToolsViewModel>()
        every { scripts.definitions } returns MutableStateFlow(emptyList())
        compose.setContent { AIEditorTheme {
            com.aharou.feature.settings.presentation.component.UnifiedToolsSection(state.value, tools, scripts,
                false, {}, false, {}, {}, {}, {}, {}, {}, {})
        } }
        compose.onNodeWithTag("tools_tab_manage").performScrollTo().performClick()
        compose.runOnIdle { state.value = state.value.copy(editor = ToolEditorTarget()) }
        compose.onNodeWithText(compose.activity.getString(R.string.tools_editor_create_title)).assertIsDisplayed()
    }

    @Test fun providerBrandsAddConnectionAndHideWithoutDisablingTheProvider() {
        ProviderLibraryPreferences.initialize(compose.activity)
        ProviderLibraryPreferences.setHidden(emptySet())
        var added = ""
        compose.setContent { AIEditorTheme {
            ProvidersSection(
                providers = listOf(provider),
                onEdit = {},
                onDelete = {},
                onReorder = { _, _ -> },
                currentProviderId = "",
                testing = emptySet(),
                testResults = emptyMap(),
                onEnabledChange = { _, _ -> },
                onTest = { _, _ -> },
                onAdd = { added = it.name },
            )
        } }
        compose.onNodeWithTag("providers_show_hidden").performClick()
        compose.onNodeWithTag("providers_library_list").performScrollToKey("brand:openai")
        compose.onNodeWithTag("provider_visibility_openai").assertIsOn()
        compose.onNodeWithTag("providers_show_hidden").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("providers_library_search").performTextClearance()
        compose.waitForIdle()
        compose.onNodeWithTag("providers_library_list").performScrollToKey("brand:openai")
        compose.onNodeWithTag("provider_brand_openai").performClick()
        compose.onNodeWithTag("provider_add_url_openai").performScrollTo().performClick()
        assertTrue(added.isNotBlank())
        compose.onNodeWithText(compose.activity.getString(R.string.providers_hide_type)).performClick()
        compose.waitUntil(timeoutMillis = 5_000) { "openai" in ProviderLibraryPreferences.hiddenTypes.value }
        assertTrue("openai" in ProviderLibraryPreferences.hiddenTypes.value)
        assertTrue(provider.isEnabled)
        compose.onNodeWithTag("providers_show_hidden").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("provider_brand_openai").performScrollTo().assertExists()
        ProviderLibraryPreferences.setHidden(emptySet())
    }
}
