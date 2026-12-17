package com.aharou.feature.agent.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.aharou.R
import com.aharou.feature.agent.domain.task.ProjectPlan
import com.aharou.feature.agent.presentation.component.ProjectListScreen
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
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
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ProjectHomePagerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun projectTag(project: ProjectPlan) = "project_${project.workspace.length}:${project.workspace}${project.id}"

    @Test fun browsingProjectsKeepsTheVisibleSessionSectionState() {
        val vm = mockk<ProjectTaskViewModel>()
        val projects = List(8) { index ->
            ProjectPlan(
                id = "p$index",
                workspace = "/projects/p$index",
                title = "Project $index",
                workspaceOwnership = "owned"
            )
        }
        every {
            vm.state
        } returns MutableStateFlow(ProjectTaskUiState(workspace = "/A", loading = false, projects = projects))
        compose.setContent { MaterialTheme {
            ProjectListScreen(vm, false, {}, { _, _ -> }, {}, {}, {
                var count by rememberSaveable { mutableIntStateOf(0) }
                Text("count=$count", Modifier.testTag("session_counter").clickable { count++ })
            })
        } }
        val sessions = compose.onNodeWithTag("session_counter")
        sessions.assertIsDisplayed().performClick().assertTextEquals("count=1")
        val projectList = compose.onNodeWithTag("project_home_list")
        projectList.performScrollToNode(hasTestTag(projectTag(projects.last())))
        compose.onNodeWithTag(projectTag(projects.last())).assertIsDisplayed()
        sessions.assertIsDisplayed().assertTextEquals("count=1")
        projectList.performScrollToNode(hasTestTag(projectTag(projects.first())))
        compose.onNodeWithTag(projectTag(projects.first())).assertIsDisplayed()
        sessions.performClick().assertTextEquals("count=2")
    }

    @Test fun searchFiltersProjectsAndSurvivesSessionInteractionWithoutOpeningAProject() {
        val vm = mockk<ProjectTaskViewModel>()
        val first = ProjectPlan(id = "alpha", workspace = "/projects/alpha", title = "Alpha",
            purpose = "API migration", workspaceOwnership = "owned")
        val second = first.copy(id = "beta", title = "Beta", workspace = "/projects/beta", purpose = "UI cleanup")
        val state =
            MutableStateFlow(
                ProjectTaskUiState(
                    workspace = "/A",
                    loading = false,
                    projects = listOf(first, second)
                )
            )
        every { vm.state } returns state
        var opened = 0
        var sessionActions = 0
        compose.setContent { MaterialTheme {
            ProjectListScreen(vm, false, {}, { _, _ -> opened++ }, {}, {}, {
                Text("Existing session action", Modifier.clickable { sessionActions++ })
            })
        } }
        compose.onNodeWithTag("project_search").assertDoesNotExist()
        compose.onNodeWithTag("project_search_open").performClick()
        compose.onNodeWithTag("project_search").performTextInput("migration")
        compose.onNodeWithTag(projectTag(first)).assertExists()
        compose.onNodeWithTag(projectTag(second)).assertDoesNotExist()
        compose.onNodeWithText("Existing session action").assertIsDisplayed().performClick()
        compose.onNodeWithTag("project_search").assertTextContains("migration")
        compose.onNodeWithTag("project_search").performTextReplacement("absent")
        compose.onNodeWithTag("project_search_empty").assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.common_clear)).performClick()
        compose.onNodeWithTag("project_search").assertDoesNotExist()
        compose.onNodeWithTag(projectTag(first)).assertExists()
        compose.onNodeWithTag("project_home_list").performScrollToNode(hasTestTag(projectTag(second)))
        compose.onNodeWithTag(projectTag(second)).assertIsDisplayed()
        compose.runOnIdle {
            org.junit.Assert.assertEquals(0, opened)
            org.junit.Assert.assertEquals(1, sessionActions)
        }
    }

    @Test fun projectHeaderShowsProgressAndRetainsInjectedActions() {
        val vm = mockk<ProjectTaskViewModel>(relaxed = true)
        val projectTitle = "Workbench project"
        every { vm.state } returns MutableStateFlow(ProjectTaskUiState(workspace = "/p", loading = false,
            projects = listOf(com.aharou.feature.agent.domain.task.ProjectPlan(
                id = "p", workspace = "/p", title = projectTitle))))
        val menu: @Composable (() -> Unit) -> Unit = { dismiss ->
            androidx.compose.material3.DropdownMenuItem(text = { Text("Diagnostics action") }, onClick = dismiss)
        }
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(
                com.aharou.feature.agent.presentation.component.LocalProjectChatMenu provides menu,
                com.aharou.feature.agent.presentation.component.LocalProjectDiagnostics provides {}
            ) {
                com.aharou.feature.agent.presentation.component.ProjectTaskWorkbench("p", vm, { _, _ -> })
            }
        } }
        compose.onAllNodesWithTag("project_workbench_header").assertCountEquals(1)
        compose.onNodeWithTag("project_workbench_header").assertIsDisplayed()
        compose.onNodeWithText(projectTitle).assertIsDisplayed()
        compose.onNodeWithText(
            compose.activity.getString(R.string.project_workbench_progress, 0, 0)
        ).assertIsDisplayed()
        compose.onNodeWithTag("project_compact_header").assertDoesNotExist()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.project_back)).assertDoesNotExist()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.project_view_actions)).performClick()
        compose.onNodeWithText("Diagnostics action").assertIsDisplayed().performClick()
    }

}
