package com.aharou.feature.settings.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.aharou.R
import com.aharou.core.translation.OfflineTranslation
import com.aharou.core.translation.TranslationEntryPoint
import com.aharou.core.translation.TranslationModelState
import com.aharou.feature.agent.domain.skill.SkillForm
import com.aharou.feature.agent.domain.skill.SkillSaveError
import com.aharou.feature.agent.domain.skill.SkillScope
import com.aharou.feature.settings.presentation.component.SkillAddSheet
import com.aharou.feature.settings.presentation.component.SkillEditorScreen
import com.aharou.feature.settings.presentation.component.SkillTypeEditorEntryPoint
import dagger.hilt.internal.GeneratedComponent
import dagger.hilt.internal.GeneratedComponentManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

class SkillAddTestApplication : Application(), GeneratedComponentManager<Any> {
    private val translation = mockk<OfflineTranslation> {
        every { enabled } returns MutableStateFlow(false)
        every { modelState } returns MutableStateFlow(TranslationModelState.MISSING)
    }
    private val controller = mockk<SkillSettingsController> {
        every { skillTypeWorkspaceChanges } returns null
        every { skillTypeWorkspaceKey() } returns null
        coEvery { loadSkillTypes(any()) } returns emptyList()
    }
    private val component = object : GeneratedComponent, TranslationEntryPoint, SkillTypeEditorEntryPoint {
        override fun translation(): OfflineTranslation = translation
        override fun skillSettingsController(): SkillSettingsController = controller
    }
    override fun generatedComponent(): Any = component
}

@RunWith(RobolectricTestRunner::class)
@Config(application = SkillAddTestApplication::class, sdk = [35], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class SkillAddSheetTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val saves = mutableListOf<Pair<SkillForm, SkillScope>>()
    private val sources = mutableListOf<Pair<String, SkillScope>>()
    private val state = mutableStateOf(SkillSaveRequest(0, SkillSaveState.Idle))

    @Test fun manualSourceCarriesChangedScopeThroughEditorAndSave() {
        var scope by mutableStateOf(SkillScope.GLOBAL)
        var editing by mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                if (editing) {
                    SkillEditorScreen(null, state.value, { form, target -> saves += form to target }, {}, {}, scope)
                } else {
                    SkillAddSheet(scope, { scope = it }, { editing = true }, {}, {}, {}, {})
                }
            }
        }
        text(R.string.skills_scope_project).performClick().assertIsSelected()
        text(R.string.skill_add_scope_project_hint).assertIsDisplayed()
        compose.onNodeWithTag("skill_add_source_manual").performScrollTo().performClick()
        fillRequired()
        save().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(SkillScope.PROJECT, saves.single().second) }
    }

    @Test fun marketSourceUsesCurrentScopeAndCannotBeSubmittedTwice() {
        openSheet()
        text(R.string.skills_scope_project).performClick()
        val market = compose.onNodeWithTag("skill_add_source_market")
        market.performScrollTo().performClick()
        market.assertHasNoClickAction()
        text(R.string.skills_scope_global).assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf("market" to SkillScope.PROJECT), sources) }
    }

    @Test fun markdownSourceKeepsGlobalScope() {
        openSheet()
        compose.onNodeWithTag("skill_add_source_file").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("file" to SkillScope.GLOBAL), sources) }
    }

    @Test fun zipSourceUsesChangedProjectScope() {
        openSheet()
        text(R.string.skills_scope_project).performClick()
        compose.onNodeWithTag("skill_add_source_zip").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("zip" to SkillScope.PROJECT), sources) }
    }

    @Test fun emptyFieldsExplainRequirementsAndNeverSubmit() {
        openEditor()
        save().assertIsNotEnabled()
        text(R.string.skill_add_name_required).assertExists()
        text(R.string.skill_add_instructions_required).assertExists()
        compose.onNodeWithTag("skill_add_name").performTextInput(" ")
        compose.onNodeWithTag("skill_add_instructions").performScrollTo().performTextInput(" ")
        save().assertIsNotEnabled()
        compose.runOnIdle { assertTrue(saves.isEmpty()) }
    }

    @Test fun invalidNameIsShownAtFieldBeforeAnySaveCallback() {
        openEditor()
        fillRequired("bad/name")
        compose.onNodeWithTag("skill_add_name").performScrollTo()
        text(R.string.skills_editor_error_invalid_name).assertIsDisplayed()
        save().assertIsNotEnabled()
        compose.runOnIdle { assertTrue(saves.isEmpty()) }
    }

    @Test fun validSaveLocksFieldsAndPreventsSecondCallbackBeforeParentUpdates() {
        openEditor()
        fillRequired()
        save().performClick().assertIsNotEnabled()
        compose.onNodeWithTag("skill_add_name").assertIsNotEnabled()
        compose.onNodeWithTag("skill_add_instructions").assertIsNotEnabled()
        text(R.string.skill_add_saving).assertExists()
        compose.runOnIdle {
            assertEquals(1, saves.size)
            assertEquals("report", saves.single().first.name)
            assertEquals("Instructions", saves.single().first.instructions)
            assertEquals(SkillScope.GLOBAL, saves.single().second)
        }
    }

    @Test fun projectScopeCanBeChangedBackToGlobalBeforeSaving() {
        openEditor(defaultScope = SkillScope.PROJECT)
        compose.onNodeWithTag("skill_add_scope_project").assertIsSelected()
        compose.onNodeWithTag("skill_add_scope_global").performClick().assertIsSelected()
        fillRequired()
        save().performClick()
        compose.runOnIdle { assertEquals(SkillScope.GLOBAL, saves.single().second) }
    }

    @Test fun nameConflictAppearsInlineAndAllowsCorrectedRetry() {
        openEditor(onSave = { form, scope ->
            saves += form to scope
            state.value = SkillSaveRequest(state.value.id + 1,
                if (saves.size == 1) SkillSaveState.Failed(SkillSaveError.NAME_CONFLICT) else SkillSaveState.Saving)
        })
        fillRequired()
        save().performClick()
        compose.onNodeWithTag("skill_add_name").performScrollTo()
        text(R.string.skills_editor_error_name_conflict).assertIsDisplayed()
        compose.onNodeWithTag("skill_add_name").performTextReplacement("report-new")
        save().assertIsEnabled().performClick().assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf("report", "report-new"), saves.map { it.first.name }) }
    }


    @Test fun repeatedSameFailureStillUnlocksSecondSubmit() {
        val failureRequests = mutableListOf<SkillSaveRequest>()
        openEditor { form, scope ->
            saves += form to scope
            val requestId = state.value.id + 1
            state.value = SkillSaveRequest(requestId, SkillSaveState.Saving)
            state.value = SkillSaveRequest(requestId, SkillSaveState.Failed(SkillSaveError.NAME_CONFLICT))
            failureRequests += state.value
        }
        fillRequired()
        save().performClick()
        text(R.string.skills_editor_error_name_conflict).assertIsDisplayed()
        save().assertIsEnabled().performClick()
        save().assertIsEnabled()
        compose.runOnIdle {
            assertEquals(2, saves.size)
            assertEquals(
                listOf(
                    SkillSaveRequest(1, SkillSaveState.Failed(SkillSaveError.NAME_CONFLICT)),
                    SkillSaveRequest(2, SkillSaveState.Failed(SkillSaveError.NAME_CONFLICT))
                ),
                failureRequests
            )
            assertEquals(SkillSaveRequest(2, SkillSaveState.Failed(SkillSaveError.NAME_CONFLICT)), state.value)
        }
    }

    @Test fun editingPreservesOptionalMetadataAndOriginalScope() {
        val initial = SkillUiEntry(
            name = "existing", description = "When needed", scope = SkillScope.PROJECT,
            disabled = false, instructions = "Body", requiredTools = listOf("Bash", "readFile"),
            keywordEnabled = true, keywords = listOf("report"), tags = listOf("daily", "finance"),
            typeIds = listOf("first", "second"), resourcePaths = listOf("scripts/run.py"),
            resourceTexts = mapOf("scripts/run.py" to "print('ok')")
        )
        openEditor(initial)
        compose.onNodeWithTag("skill_add_scope_project").assertIsNotEnabled().assertIsSelected()
        save().performClick()
        compose.runOnIdle {
            val (form, scope) = saves.single()
            assertEquals(SkillScope.PROJECT, scope)
            assertEquals(initial.requiredTools, form.requiredTools)
            assertEquals(initial.tags, form.tags)
            assertEquals(initial.keywords, form.keywords)
            assertTrue(form.keywordEnabled)
            assertEquals(initial.typeIds, form.typeIds)
            assertEquals("first", form.typeId)
            assertTrue(form.resourceEdits.isEmpty())
        }
    }

    @Test fun skillToolsAreSelectedFromTheCatalog() {
        openEditor()
        fillRequired()
        compose.onNodeWithTag("skill_add_resources_toggle").performScrollTo().performClick()
        compose.onNodeWithTag("skill_pick_tools").performScrollTo().performClick()
        compose.onNodeWithText("readFile").performClick()
        compose.onNodeWithText("search").performClick()
        compose.onNodeWithTag("tool_picker_confirm").performClick()
        save().performClick()
        compose.runOnIdle { assertEquals(listOf("readFile", "search"), saves.single().first.requiredTools) }
    }

    @Test fun pendingResourceMustBeStagedBeforeSaveAndIsPassedUnchanged() {
        openEditor()
        fillRequired()
        compose.onNodeWithTag("skill_add_resources_toggle").performScrollTo().performClick()
        compose.onNodeWithTag("skill_add_resource_path").performScrollTo().performTextInput("scripts/run.py")
        compose.onNodeWithTag("skill_add_resource_text").performScrollTo().performTextInput("print('ok')")
        save().assertIsNotEnabled()
        text(R.string.skill_add_resource_pending).assertExists()
        compose.onNodeWithTag("skill_add_resource_stage").performScrollTo().performClick()
        save().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(mapOf("scripts/run.py" to "print('ok')"), saves.single().first.resourceEdits) }
    }

    @Test fun failedInstructionsAreReportedBesideBodyAndDoNotEraseDraft() {
        openEditor(onSave = { form, scope ->
            saves += form to scope
            state.value = SkillSaveRequest(state.value.id + 1, SkillSaveState.Failed(SkillSaveError.EMPTY_INSTRUCTIONS))
        })
        fillRequired()
        save().performClick()
        compose.onNodeWithTag("skill_add_instructions").performScrollTo().assertTextContains("Instructions")
        text(R.string.skills_editor_error_empty_instructions).assertIsDisplayed()
        compose.onNodeWithTag("skill_add_name").assertTextContains("report")
    }

    private fun openSheet() {
        var scope by mutableStateOf(SkillScope.GLOBAL)
        compose.setContent {
            MaterialTheme {
                SkillAddSheet(scope, { scope = it },
                    { sources += "manual" to scope }, { sources += "file" to scope },
                    { sources += "zip" to scope }, { sources += "market" to scope }, {})
            }
        }
    }

    private fun openEditor(
        initial: SkillUiEntry? = null,
        defaultScope: SkillScope = SkillScope.GLOBAL,
        saveState: SkillSaveRequest = SkillSaveRequest(0, SkillSaveState.Idle),
        onSave: (SkillForm, SkillScope) -> Unit = { form, scope -> saves += form to scope }
    ) {
        state.value = saveState
        compose.setContent {
            MaterialTheme {
                SkillEditorScreen(initial, state.value, onSave, {}, {}, defaultScope, listOf("readFile", "search"))
            }
        }
    }

    private fun fillRequired(name: String = "report") {
        compose.onNodeWithTag("skill_add_name").performScrollTo().performTextInput(name)
        compose.onNodeWithTag("skill_add_instructions").performScrollTo().performTextInput("Instructions")
    }

    private fun text(id: Int) = compose.onNodeWithText(compose.activity.getString(id))
    private fun save() = compose.onNodeWithTag("skill_add_save")
}
