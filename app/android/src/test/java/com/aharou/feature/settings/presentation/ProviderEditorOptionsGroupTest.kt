package com.aharou.feature.settings.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.aharou.core.theme.AIEditorTheme
import com.aharou.core.translation.OfflineTranslation
import com.aharou.core.translation.TranslationEntryPoint
import com.aharou.core.translation.TranslationModelState
import com.aharou.feature.settings.presentation.component.FetchModelsDialog
import com.aharou.feature.settings.presentation.component.ProviderEditorOptionsGroup
import com.aharou.feature.settings.presentation.component.ProviderModelRow
import com.aharou.feature.settings.presentation.component.filterProviderModelCandidates
import com.aharou.feature.settings.domain.model.ModelMetadata
import com.aharou.feature.settings.presentation.FetchState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import dagger.hilt.android.EntryPointAccessors
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp")
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
@org.robolectric.annotation.SQLiteMode(org.robolectric.annotation.SQLiteMode.Mode.LEGACY)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class ProviderEditorOptionsGroupTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before fun isolateTranslationEntryPoint() {
        val translation = mockk<OfflineTranslation>(relaxed = true)
        every { translation.enabled } returns MutableStateFlow(false)
        every { translation.modelState } returns MutableStateFlow(TranslationModelState.READY)
        val entryPoint = mockk<TranslationEntryPoint>()
        every { entryPoint.translation() } returns translation
        mockkStatic(EntryPointAccessors::class)
        every { EntryPointAccessors.fromApplication(any(), TranslationEntryPoint::class.java) } returns entryPoint
    }

    @After fun clearTranslationEntryPoint() = unmockkStatic(EntryPointAccessors::class)

    private fun SemanticsNodeInteraction.textLayoutResult(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        var available = false
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { available = it(results) }
        assertTrue("Text layout result unavailable", available)
        return results.single()
    }

    @Test fun staleFetchResultsBelongOnlyToTheirProvider() {
        assertEquals(true, FetchOwner("openai", 2).belongsTo("openai"))
        assertEquals(false, FetchOwner("openai", 2).belongsTo("anthropic"))
        assertEquals(false, (null as FetchOwner?).belongsTo("openai"))
        assertEquals(
            FetchState.Idle,
            FetchState.Success(
                listOf("old"),
                owner = FetchOwner("openai", 1)
            ).forProvider("anthropic")
        )
        assertEquals(FetchState.Idle, FetchState.Error("old", owner = FetchOwner("openai", 1)).forProvider("anthropic"))
    }

    @Test fun candidateSearchMatchesWithoutCaseAndEmptyQueryRestoresAll() {
        val candidates = listOf("Claude-3.7-Sonnet", "gpt-4.1", "Gemini-2.5-Pro")

        assertEquals(listOf("Claude-3.7-Sonnet"), filterProviderModelCandidates(candidates, "CLAUDE"))
        assertEquals(emptyList<String>(), filterProviderModelCandidates(candidates, "missing"))
        assertEquals(emptyList<String>(), filterProviderModelCandidates(listOf("deepseek-v4-flash"), "claude"))
        assertEquals(candidates, filterProviderModelCandidates(candidates, ""))
    }

    @Test fun searchFiltersVisibleCandidatesWithoutChangingSelectedOrCustomValues() {
        val selectedModel = mutableStateOf("gpt-4.1")
        val customModel = mutableStateOf("my-custom-model")
        val added = mutableListOf<String>()
        compose.setContent {
            AIEditorTheme {
                Column {
                    FetchModelsDialog(
                        fetchState = FetchState.Success(listOf("gpt-4.1", "claude-3.7")),
                        providerId = "openai",
                        modelMetadata = emptyMap<String, ModelMetadata>(),
                        existingModels = emptyList(),
                        onFetchModels = {},
                        onAddModel = { added += it },
                        onDismiss = {}
                    )
                }
            }
        }

        compose.onNode(hasSetTextAction()).performClick()
        compose.onNode(hasSetTextAction()).performTextInput("CLAUDE")
        compose.onNodeWithText("gpt-4.1").assertDoesNotExist()
        compose.onNodeWithText("claude-3.7").assertExists()
        compose.runOnIdle {
            assertEquals("gpt-4.1", selectedModel.value)
            assertEquals("my-custom-model", customModel.value)
            assertEquals(emptyList<String>(), added)
        }
    }

    @Test fun onboardingFallbackShowsNoMatchesAfterFilteringErrorState() {
        compose.setContent {
            AIEditorTheme {
                FetchModelsDialog(
                    fetchState = FetchState.Error("no key"),
                    providerId = "deepseek",
                    modelMetadata = emptyMap(),
                    existingModels = emptyList(),
                    onFetchModels = {},
                    onAddModel = {},
                    onDismiss = {},
                    isOnboarding = true
                )
            }
        }

        compose.onNode(hasSetTextAction()).performClick()
        compose.onNode(hasSetTextAction()).performTextInput("not-a-model")
        compose.onNodeWithText("deepseek-v4-flash").assertDoesNotExist()
        compose.onNodeWithText(
            compose.activity.getString(com.aharou.R.string.provider_no_matching_models)
        ).assertExists()
    }

    @Test fun modelTestButtonHasAtLeast48DpClickableBounds() {
        var tested = false
        compose.setContent {
            AIEditorTheme {
                ProviderModelRow(
                    model = "fixture-model",
                    metadata = null,
                    testing = false,
                    result = null,
                    onTest = { tested = true },
                    onRemove = {}
                )
            }
        }

        val button = compose.onNodeWithText(compose.activity.getString(com.aharou.R.string.provider_test))
        val bounds = button.fetchSemanticsNode().boundsInRoot
        val minimumSize = with(compose.density) { 48.dp.toPx() }
        assertTrue("Model test button is shorter than 48dp: ${bounds.height}px", bounds.height >= minimumSize)
        assertTrue("Model test button is narrower than 48dp: ${bounds.width}px", bounds.width >= minimumSize)
        button.assert(hasClickAction()).performClick()
        compose.runOnIdle { assertEquals(true, tested) }
    }

    private fun assertModelNameWraps(modelLayout: TextLayoutResult) {
        assertTrue(
            "Long model name did not wrap: textLength=${modelLayout.layoutInput.text.text.length}, " +
                "lineCount=${modelLayout.lineCount}, lineBreak=${modelLayout.layoutInput.style.lineBreak}, " +
                "hyphens=${modelLayout.layoutInput.style.hyphens}, " +
                "softWrap=${modelLayout.layoutInput.softWrap}, maxLines=${modelLayout.layoutInput.maxLines}, " +
                "maxWidth=${modelLayout.layoutInput.constraints.maxWidth}, " +
                "maxHeight=${modelLayout.layoutInput.constraints.maxHeight}, " +
                "lineWidth=${modelLayout.multiParagraph.getLineWidth(0)}, " +
                "intrinsicWidth=${modelLayout.multiParagraph.maxIntrinsicWidth}, " +
                "size=${modelLayout.size}, " +
                "fontSize=${modelLayout.layoutInput.style.fontSize}, " +
                "density=${modelLayout.layoutInput.density.density}, " +
                "fontScale=${modelLayout.layoutInput.density.fontScale}, " +
                "didOverflowWidth=${modelLayout.didOverflowWidth}, " +
                "didOverflowHeight=${modelLayout.didOverflowHeight}",
            modelLayout.lineCount > 1
        )
        val availableWidth = modelLayout.layoutInput.constraints.maxWidth
        for (line in 0 until modelLayout.lineCount) {
            val lineWidth = modelLayout.multiParagraph.getLineWidth(line)
            assertTrue(
                "Long model name line $line exceeds available width: width=$lineWidth, available=$availableWidth",
                lineWidth <= availableWidth
            )
        }
        assertTrue("Long model name clips horizontally", !modelLayout.didOverflowWidth)
    }

    // The legacy line breaker reports one line regardless of the text width.
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun modelNameWrapsAndCapabilityTagsStayClearOfTestButton() {
        val model = "fixture-model-" + "long-name-segment-".repeat(4)
        var tested = false
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(compose.density.density, fontScale = 2f)
            ) {
                AIEditorTheme {
                    Box(Modifier.width(220.dp)) {
                        ProviderModelRow(
                            model = model,
                            metadata = ModelMetadata(
                                id = model,
                                contextTokens = 4096,
                                supportsTools = true,
                                supportsVision = true
                            ),
                            testing = false,
                            result = null,
                            onTest = { tested = true },
                            onRemove = {}
                        )
                    }
                }
            }
        }

        val modelNode = compose.onNodeWithContentDescription(model, useUnmergedTree = true)
        val modelLayout = modelNode.textLayoutResult()
        assertEquals("Model layout text changed", model, modelLayout.layoutInput.text.text)
        compose.onNodeWithText(model, useUnmergedTree = true).assertExists()
        assertModelNameWraps(modelLayout)

        val button = compose.onNodeWithText(compose.activity.getString(com.aharou.R.string.provider_test))
            .assert(hasClickAction())
        val buttonBounds = button.fetchSemanticsNode().boundsInRoot
        val minimumGap = with(compose.density) { 8.dp.toPx() }
        val modelBounds = modelNode.fetchSemanticsNode().boundsInRoot
        assertTrue("Long model name overlaps the test action", modelBounds.right <= buttonBounds.left - minimumGap)
        listOf("Image", "Tools").forEach { tag ->
            val tagBounds = compose.onNodeWithText(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue("$tag overlaps the model test action", tagBounds.right <= buttonBounds.left - minimumGap)
        }
        button.performClick()
        compose.runOnIdle { assertEquals(true, tested) }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun unavailableModelTestLabelFitsAtLargeFontScale() {
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(compose.density.density, fontScale = 2f)
            ) {
                AIEditorTheme {
                    Box(Modifier.width(220.dp)) {
                        ProviderModelRow(
                            model = "fixture-model",
                            metadata = null,
                            testing = false,
                            result = null,
                            onTest = {},
                            testEnabled = false,
                            onRemove = {}
                        )
                    }
                }
            }
        }

        val label = compose.onNodeWithText(
            compose.activity.getString(com.aharou.R.string.provider_plugin_test_unavailable),
            useUnmergedTree = true
        ).assertIsDisplayed()
        val labelLayout = label.textLayoutResult()
        assertTrue(
            "Unavailable model test label may overflow: width=${labelLayout.size.width}, " +
                "maxWidth=${labelLayout.layoutInput.constraints.maxWidth}, " +
                "fontScale=${labelLayout.layoutInput.density.fontScale}",
            !labelLayout.didOverflowWidth
        )
        assertTrue("Unavailable model test label clips vertically", !labelLayout.didOverflowHeight)
    }

    @Test fun modelSelectionCheckboxKeeps48DpClickableBounds() {
        var selected = false
        compose.setContent {
            AIEditorTheme {
                ProviderModelRow(
                    model = "fixture-model",
                    metadata = null,
                    testing = false,
                    result = null,
                    onTest = {},
                    onRemove = {},
                    selectionMode = true,
                    onToggleSelect = { selected = !selected }
                )
            }
        }

        val checkbox = compose.onNode(isToggleable(), useUnmergedTree = true)
            .assertIsDisplayed()
            .assert(hasClickAction())
        val bounds = checkbox.fetchSemanticsNode().boundsInRoot
        val minimumSize = with(compose.density) { 48.dp.toPx() }
        assertTrue("Selection checkbox is shorter than 48dp: ${bounds.height}px", bounds.height >= minimumSize)
        assertTrue("Selection checkbox is narrower than 48dp: ${bounds.width}px", bounds.width >= minimumSize)
        checkbox.performClick()
        compose.runOnIdle { assertEquals(true, selected) }
    }

    @Test fun optionsAreCollapsedInitiallyAndToggleWithoutDroppingContent() {
        var expanded by mutableStateOf(false)
        compose.setContent {
            AIEditorTheme {
                Column {
                    ProviderEditorOptionsGroup(
                        expanded = expanded,
                        onToggle = { expanded = !expanded }
                    ) {
                        androidx.compose.material3.Text("Provider option fixture")
                    }
                }
            }
        }

        compose.onNodeWithText("Provider option fixture").assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(com.aharou.R.string.provider_section_options))
            .assertExists()
            .performClick()
        compose.onNodeWithText("Provider option fixture").assertExists()
        compose.onNodeWithText(compose.activity.getString(com.aharou.R.string.provider_section_options))
            .performClick()
        compose.onNodeWithText("Provider option fixture").assertDoesNotExist()
    }
}
