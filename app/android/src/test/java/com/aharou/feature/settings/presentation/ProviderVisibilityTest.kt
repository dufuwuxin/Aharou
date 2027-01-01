package com.aharou.feature.settings.presentation

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.aharou.R
import com.aharou.core.theme.AIEditorTheme
import com.aharou.core.translation.OfflineTranslation
import com.aharou.core.translation.TranslationEntryPoint
import com.aharou.core.translation.TranslationModelState
import com.aharou.feature.settings.data.local.ProviderLibraryPreferences
import com.aharou.feature.settings.data.local.ProviderPreset
import com.aharou.feature.settings.data.remote.ModelTestResult
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.presentation.component.ProvidersSection
import dagger.hilt.android.EntryPointAccessors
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

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w411dp-h891dp")
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
@org.robolectric.annotation.SQLiteMode(org.robolectric.annotation.SQLiteMode.Mode.LEGACY)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.LEGACY)
class ProviderVisibilityTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before fun isolateTranslationEntryPoint() {
        val translation = mockk<OfflineTranslation>(relaxed = true)
        every { translation.enabled } returns MutableStateFlow(false)
        every { translation.modelState } returns MutableStateFlow(TranslationModelState.READY)
        val entryPoint = mockk<TranslationEntryPoint>()
        every { entryPoint.translation() } returns translation
        mockkStatic(EntryPointAccessors::class)
        every { EntryPointAccessors.fromApplication(any(), TranslationEntryPoint::class.java) } returns entryPoint
        ProviderLibraryPreferences.initialize(compose.activity)
    }

    @After fun resetVisibilityAndTranslation() {
        ProviderLibraryPreferences.setHidden(emptySet())
        unmockkStatic(EntryPointAccessors::class)
    }

    @Test fun visibilityManagerRestoresHiddenBrandsAndPreservesConfiguredConnections() {
        val hiddenBefore = setOf("openai", "unlisted_brand")
        ProviderLibraryPreferences.setHidden(hiddenBefore)
        val provider =
            AIProviderConfig(
                "fixture",
                "OpenAI fixture",
                ProviderType.OPENAI,
                "fixture",
                baseUrl = "https://example.invalid",
            defaultModel = "fixture-model", models = listOf("fixture-model"))
        var added: ProviderPreset? = null
        var edited: AIProviderConfig? = null
        compose.setContent { AIEditorTheme {
            ProvidersSection(
                providers = listOf(provider),
                onEdit = { edited = it },
                onDelete = { error("Visibility must not delete a connection") },
                onReorder = { _, _ -> error("Visibility must not reorder connections") },
                currentProviderId = "",
                testing = emptySet(),
                testResults = emptyMap(),
                onEnabledChange = { _, _ -> },
                onTest = { _, _ -> },
                onAdd = { added = it },
            )
        } }

        val search = compose.onNodeWithTag("providers_library_search")
        search.performTextInput("unmatched-fixture-query")
        compose.onNodeWithTag("provider_brand_openai").assertDoesNotExist()
        val manage = compose.onNodeWithTag("providers_show_hidden")
        manage.performClick()
        val list = compose.onNodeWithTag("providers_library_list")
        list.performScrollToKey("brand:openai")
        val openAiSwitch = compose.onNodeWithTag("provider_visibility_openai")
        openAiSwitch.assertIsOff().performClick()
        list.performScrollToKey("brand:deepseek")
        compose.onNodeWithTag("provider_visibility_deepseek").assertIsOn().performClick()
        val hiddenAfter = setOf("deepseek", "unlisted_brand")
        compose.waitUntil(timeoutMillis = 5_000) { ProviderLibraryPreferences.hiddenTypes.value == hiddenAfter }
        assertEquals(
            hiddenAfter,
            compose.activity.applicationContext.getSharedPreferences(
                "provider_library",
                Context.MODE_PRIVATE
            )
            .getStringSet("hidden_types", emptySet()))
        list.performScrollToKey("brand:openai")
        openAiSwitch.assertIsOn()

        manage.performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("provider_visibility_openai").assertDoesNotExist()
        compose.onNodeWithTag("provider_brand_openai").assertExists()
        search.performTextInput("  OpenAI  ")
        compose.onNodeWithTag("provider_brand_openai").assertExists()
        search.performTextClearance()
        list.performScrollToKey("brand:openai")
        compose.onNodeWithTag("provider_brand_openai").performClick()
        list.performScrollToKey("brand-actions:openai")
        compose.onNodeWithTag("provider_add_url_openai").performClick()
        compose.runOnIdle { assertEquals("OpenAI", added?.name) }
        list.performScrollToKey(provider.id)
        compose.onNode(hasText(provider.name) and hasClickAction()).performClick()
        compose.runOnIdle { assertEquals(provider, edited) }
    }

    @Test fun inPageAddOpensCustomProviderWithBlankFields() {
        var added: ProviderPreset? = null
        compose.setContent { AIEditorTheme {
            ProvidersSection(
                providers = emptyList(),
                onEdit = {},
                onDelete = {},
                onReorder = { _, _ -> },
                currentProviderId = "",
                testing = emptySet(),
                testResults = emptyMap(),
                onEnabledChange = { _, _ -> },
                onTest = { _, _ -> },
                onAdd = { added = it },
            )
        } }
        compose.onNodeWithText(compose.activity.getString(R.string.provider_library_empty_title)).assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.settings_add_provider)).performClick()
        compose.onNodeWithTag("provider_preset_search").performTextInput("  OpenAI  ")
        compose.onNodeWithText(compose.activity.getString(R.string.provider_preset_empty)).assertDoesNotExist()
        compose.onNodeWithTag("provider_preset_list").performScrollToKey("openai")
        compose.onNode(hasText("OpenAI", substring = false) and hasClickAction())
            .assertExists().performClick()
        compose.runOnIdle {
            assertEquals("OpenAI", added?.name)
            assertEquals(ProviderType.OPENAI.name, added?.type)
        }
        compose.onNodeWithText(compose.activity.getString(R.string.settings_add_provider)).performClick()
        compose.onNodeWithTag("provider_preset_search").performTextInput("unmatched-provider-query")
        compose.onNodeWithText(compose.activity.getString(R.string.provider_preset_empty)).assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.provider_custom)).performClick()
        compose.runOnIdle {
            assertEquals("", added?.name)
            assertEquals("", added?.baseUrl)
            assertEquals(ProviderType.OPENAI.name, added?.type)
        }
    }

    @Test fun failedProviderToggleShowsErrorAndKeepsSavedSwitchState() {
        val provider = AIProviderConfig(
            id = "fixture-failed-toggle",
            name = "OpenAI fixture",
            type = ProviderType.OPENAI,
            apiKey = "",
            defaultModel = "fixture-model",
            selectedModel = "fixture-model",
            baseUrl = "https://example.invalid",
            models = listOf("fixture-model"),
        )
        var attempts = 0
        compose.setContent { AIEditorTheme {
            ProvidersSection(
                providers = listOf(provider),
                onEdit = {},
                onDelete = {},
                onReorder = { _, _ -> },
                currentProviderId = provider.id,
                testing = emptySet(),
                testResults = emptyMap(),
                onEnabledChange = { id, isEnabled ->
                    assertEquals(provider.id, id)
                    assertEquals(false, isEnabled)
                    attempts++
                    throw java.io.IOException("offline")
                },
                onTest = { _, _ -> },
            )
        } }

        compose.onNodeWithTag("providers_library_search").performTextInput("fixture-model")
        val toggle = compose.onNodeWithTag("provider_enabled_${provider.id}")
        toggle.assertIsOn().performClick()
        compose.waitForIdle()
        compose.onNodeWithText(compose.activity.getString(R.string.provider_toggle_failed)).assertExists()
        toggle.assertIsOn()
        compose.runOnIdle { assertEquals(1, attempts) }
    }

    @Test fun currentProviderSwitchAndTestShowFakeFailureDetails() {
        val provider = AIProviderConfig(
            id = "fixture-current",
            name = "OpenAI fixture",
            type = ProviderType.OPENAI,
            apiKey = "",
            defaultModel = "fixture-model",
            selectedModel = "fixture-model",
            baseUrl = "https://example.invalid",
            models = listOf("fixture-model"),
        )
        var enabled: Boolean? = null
        var edited = false
        var testedModel = ""
        var testResults by mutableStateOf(emptyMap<Pair<String, String>, ModelTestResult>())
        compose.setContent { AIEditorTheme {
            ProvidersSection(
                providers = listOf(provider),
                onEdit = { edited = true },
                onDelete = {},
                onReorder = { _, _ -> },
                currentProviderId = provider.id,
                testing = emptySet(),
                testResults = testResults,
                onEnabledChange = { id, isEnabled ->
                    assertEquals(provider.id, id)
                    enabled = isEnabled
                },
                onTest = { target, model ->
                    assertEquals(provider.id, target.id)
                    testedModel = model
                    testResults = mapOf(
                        (target.id to model) to ModelTestResult(
                            success = false,
                            latencyMs = 0,
                            message = "HTTP 401 Unauthorized",
                            errorDetail = "fixture error detail",
                        )
                    )
                },
            )
        } }

        compose.onNodeWithTag("providers_library_search").performTextInput("fixture-model")
        compose.onNodeWithText(compose.activity.getString(R.string.provider_library_current)).assertExists()
        compose.onNodeWithTag("provider_enabled_${provider.id}").assertIsOn().performClick()
        compose.runOnIdle {
            assertEquals(false, enabled)
            assertEquals(false, edited)
        }
        compose.onNodeWithTag("provider_test_${provider.id}").performClick()
        compose.waitForIdle()
        assertEquals("fixture-model", testedModel)
        compose.onNodeWithText("HTTP 401", substring = true).performClick()
        compose.onNodeWithText("fixture error detail").assertExists()
    }

    @Test fun pluginConnectionOnlyShowsChatTestHint() {
        val model = "plugin-fixture-model"
        val provider = AIProviderConfig(
            id = "plugin-fixture",
            name = "OpenAI plugin fixture",
            type = ProviderType.OPENAI,
            apiKey = "",
            baseUrl = "https://plugin-fixture.invalid",
            defaultModel = model,
            models = listOf(model),
            selectedModel = model,
            pluginProviderRef = "fixture:provider",
        )
        compose.setContent { AIEditorTheme {
            ProvidersSection(
                providers = listOf(provider),
                onEdit = {},
                onDelete = {},
                onReorder = { _, _ -> },
                currentProviderId = provider.id,
                testing = emptySet(),
                testResults = mapOf((provider.id to model) to ModelTestResult(true, 1, "Old direct test")),
                onEnabledChange = { _, _ -> },
                onTest = { _, _ -> error("Plugin connection must not start a direct request") },
            )
        } }

        compose.onNodeWithTag("providers_library_list").performScrollToKey(provider.id)
        compose.onNodeWithText(compose.activity.getString(R.string.provider_plugin_test_unavailable)).assertExists()
        compose.onNodeWithTag("provider_test_${provider.id}").assertDoesNotExist()
        compose.onNodeWithText("Old direct test").assertDoesNotExist()
    }

    @Test fun identicalModelNamesKeepProviderTestResultsAndLoadingSeparate() {
        val model = "shared-model"
        val first = AIProviderConfig(
            id = "fixture-first",
            name = "OpenAI first",
            type = ProviderType.OPENAI,
            apiKey = "",
            defaultModel = model,
            selectedModel = model,
            baseUrl = "https://first.example.invalid",
            models = listOf(model),
        )
        val second = first.copy(
            id = "fixture-second",
            name = "OpenAI second",
            baseUrl = "https://second.example.invalid",
        )
        val firstKey = first.id to model
        val secondKey = second.id to model
        var testing by mutableStateOf(emptySet<Pair<String, String>>())
        var testResults by mutableStateOf(emptyMap<Pair<String, String>, ModelTestResult>())
        compose.setContent { AIEditorTheme {
            ProvidersSection(
                providers = listOf(first, second),
                onEdit = {},
                onDelete = {},
                onReorder = { _, _ -> },
                currentProviderId = first.id,
                testing = testing,
                testResults = testResults,
                onEnabledChange = { _, _ -> },
                onTest = { provider, testedModel -> testing = testing + (provider.id to testedModel) },
            )
        } }

        compose.onNodeWithTag("providers_library_search").performTextInput(model)
        val list = compose.onNodeWithTag("providers_library_list")
        val loading = compose.activity.getString(R.string.provider_library_testing)
        fun status(provider: AIProviderConfig, text: String) =
            compose.onNode(hasAnyAncestor(hasTestTag("provider_test_row_${provider.id}")) and hasText(text))

        list.performScrollToKey(first.id)
        compose.onNodeWithTag("provider_test_${first.id}").performClick()
        status(first, loading).assertExists()
        list.performScrollToKey(second.id)
        status(second, loading).assertDoesNotExist()
        compose.onNodeWithTag("provider_test_${second.id}").performClick()
        status(second, loading).assertExists()
        list.performScrollToKey(first.id)
        status(first, loading).assertExists()

        compose.runOnIdle {
            testResults = mapOf(firstKey to ModelTestResult(true, 10, "First provider accepted"))
            testing = testing - firstKey
        }
        status(first, "First provider accepted").assertExists()
        list.performScrollToKey(second.id)
        status(second, loading).assertExists()
        status(second, "First provider accepted").assertDoesNotExist()

        compose.runOnIdle {
            testResults = testResults + (secondKey to ModelTestResult(false, 20, "HTTP 503 Second provider failed"))
            testing = testing - secondKey
        }
        status(second, "HTTP 503").assertExists()
        list.performScrollToKey(first.id)
        status(first, "First provider accepted").assertExists()
        status(first, "HTTP 503").assertDoesNotExist()
    }
}
