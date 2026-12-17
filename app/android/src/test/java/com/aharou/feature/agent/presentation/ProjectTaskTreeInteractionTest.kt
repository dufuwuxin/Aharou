package com.aharou.feature.agent.presentation

import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.aharou.feature.agent.domain.model.ChatSession
import com.aharou.feature.agent.domain.task.ProjectPlan
import com.aharou.feature.agent.domain.task.ProjectTask
import com.aharou.feature.agent.domain.task.ProjectTaskMemberRun
import com.aharou.feature.agent.presentation.component.ProjectTaskWorkbench
import com.aharou.feature.agent.presentation.component.ProjectTaskProcess
import com.aharou.feature.agent.presentation.component.rememberProjectChatBinding
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.aharou.feature.agent.presentation.ProjectTaskConversationTestApplication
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

@RunWith(RobolectricTestRunner::class)
@Config(application = ProjectTaskConversationTestApplication::class, sdk = [35], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ProjectTaskTreeInteractionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Test fun initialMapSwitchesToTreeWithExpandableRecordsAndChildren() {
        val task = ProjectTask(id = "parent", workspace = "w", projectId = "p", title = "Parent", requirement = "Build")
        val child = task.copy(id = "child", parentId = "parent", title = "Child")
        val vm = mockk<ProjectTaskViewModel>(relaxed = true)
        every { vm.state } returns MutableStateFlow(ProjectTaskUiState(workspace = "w", loading = false,
            tasks = listOf(task, child)))
        compose.setContent { MaterialTheme { ProjectTaskWorkbench("p", vm, { _, _ -> }) } }
        compose.onNodeWithTag("project_map_body").assertIsDisplayed()
        compose.onNodeWithTag("project_tree_body").assertDoesNotExist()
        compose.onNodeWithContentDescription("项目视图与操作").performClick()
        compose.onNodeWithTag("project_mode_toggle").performClick()
        compose.onNodeWithTag("project_tree_body").assertExists()
        compose.onNodeWithTag("project_map_body").assertDoesNotExist()
        compose.onNodeWithTag("task_node_parent").performClick()
        compose.onNodeWithTag("task_process_parent").assertExists()
        compose.onNodeWithTag("project_tree_body").performScrollToNode(hasTestTag("task_node_parent"))
        compose.onNodeWithTag("task_node_parent").performClick()
        compose.onNodeWithTag("task_node_child").assertDoesNotExist()
        compose.onNodeWithTag("task_node_parent").performClick()
        compose.onNodeWithTag("project_tree_body").performScrollToNode(hasTestTag("task_node_child"))
        compose.onNodeWithTag("task_node_child").assertExists()
    }
    @Test fun treeChoiceSurvivesDelayedProjectRestoreAndDoesNotLeakToSameIdInAnotherWorkspace() {
        val project = ProjectPlan(id = "p", workspace = "w", title = "Project", requirements = "", purpose = "Build")
        val task = ProjectTask(id = "task", workspace = "w", projectId = "p", title = "Task", requirement = "Build")
        val loaded = ProjectTaskUiState(workspace = "w", projects = listOf(project), tasks = listOf(task),
            loading = false, indexedSessionWorkspaces = setOf("w"))
        val state = MutableStateFlow(loaded)
        val routeWorkspace = mutableStateOf("w")
        val projects = mockk<ProjectTaskViewModel>(relaxed = true)
        every { projects.state } returns state
        every { projects.projectReceipts(any(), any(), any()) } returns MutableStateFlow(emptyList())
        every { projects.projectCallUsage(any(), any()) } returns
            MutableStateFlow(com.aharou.feature.agent.data.local.dao.ProjectCallUsage())
        coEvery { projects.ensureProjectSession(any(), any()) } returns "main"
        val agent = mockk<AIAgentViewModel>(relaxed = true)
        every { agent.currentSessionId } returns MutableStateFlow<String?>(null)
        every { agent.currentSessionState } returns MutableStateFlow<ChatSession?>(null)
        every { agent.currentSessionWorkspace } returns MutableStateFlow("w")
        every { agent.messagesState } returns MutableStateFlow(ChatMessagesState(null, emptyList(), false))
        every { agent.sessions } returns MutableStateFlow(emptyList())
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            DisposableEffect(Unit) {
                onDispose { state.value = ProjectTaskUiState() }
            }
            MaterialTheme {
                rememberProjectChatBinding(agent, projects, {}, project.id, routeWorkspace.value)?.body?.invoke {}
            }
        }
        compose.onNodeWithTag("project_map_body").assertIsDisplayed()
        compose.onNodeWithContentDescription("项目视图与操作").performClick()
        compose.onNodeWithTag("project_mode_toggle").performClick()
        compose.onNodeWithTag("project_tree_body").assertExists()
        compose.onNodeWithTag("project_map_body").assertDoesNotExist()

        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertTrue(state.value.projects.isEmpty())
            assertTrue(state.value.loading)
            assertEquals("", state.value.workspace)
        }
        compose.onNodeWithTag("project_workbench_header").assertDoesNotExist()
        compose.runOnIdle { state.value = loaded.copy(busy = true) }
        compose.onNodeWithTag("project_workbench_header").assertDoesNotExist()
        compose.runOnIdle { state.value = loaded }
        compose.onNodeWithTag("project_tree_body").assertExists()
        compose.onNodeWithTag("project_map_body").assertDoesNotExist()

        compose.onNodeWithTag("project_tree_body").assertIsDisplayed()
        compose.runOnIdle { state.value = loaded.copy(busy = true) }
        compose.onNodeWithTag("project_workbench_header").assertDoesNotExist()
        compose.onNodeWithTag("project_tree_body").assertDoesNotExist()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertTrue(state.value.projects.isEmpty())
            assertTrue(state.value.loading)
            assertEquals("", state.value.workspace)
        }
        compose.onNodeWithTag("project_workbench_header").assertDoesNotExist()
        compose.runOnIdle { state.value = loaded }
        compose.onNodeWithTag("project_tree_body").assertExists()
        compose.onNodeWithTag("project_map_body").assertDoesNotExist()

        compose.runOnIdle {
            routeWorkspace.value = "other"
            state.value = loaded.copy(workspace = "other", projects = listOf(project, project.copy(workspace = "other")),
                tasks = listOf(task.copy(workspace = "other")), indexedSessionWorkspaces = setOf("w", "other"))
        }
        compose.onNodeWithTag("project_map_body").assertIsDisplayed()
        compose.onNodeWithTag("project_tree_body").assertDoesNotExist()
    }

    @Test fun selectingRecordedParticipantShowsItsOwnConversationAndKeepsTrackingReachable() {
        val task = ProjectTask(id = "t", workspace = "w", title = "Task", requirement = "Build",
            processSessionIds = listOf("one", "two"), processMembers = mapOf(
                "one" to ProjectTaskMemberRun("writer", 1, 1), "two" to ProjectTaskMemberRun("reviewer", 2, 1)))
        compose.setContent { MaterialTheme {
            ProjectTaskProcess(task, listOf(task), {}, {}, { _, session -> Text(session, Modifier.testTag("record")) },
                modifier = Modifier.fillMaxSize())
        } }
        compose.onNodeWithTag("record").assertTextEquals("one")
        compose.onNode(hasText("reviewer", substring = true) and isSelectable()).performClick()
        compose.onNodeWithTag("record").assertTextEquals("two")
        compose.onNodeWithTag("task_member_tracking_t").assertIsDisplayed()
    }
}
