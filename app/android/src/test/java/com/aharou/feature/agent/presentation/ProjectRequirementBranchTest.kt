package com.aharou.feature.agent.presentation

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.aharou.feature.agent.domain.prompt.InjectedContextStore
import com.aharou.feature.agent.domain.steward.StewardController
import com.aharou.feature.agent.domain.steward.StewardSettingsStore
import com.aharou.feature.settings.presentation.ModelRouteGroupViewModel
import com.aharou.feature.settings.presentation.ScheduledTasksViewModel
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.aharou.R
import com.aharou.feature.agent.domain.model.ChatSession
import com.aharou.feature.agent.domain.task.ProjectPlan
import com.aharou.feature.agent.domain.task.ProjectTask
import com.aharou.feature.agent.presentation.component.ProjectChatBinding
import com.aharou.feature.agent.presentation.component.rememberProjectChatBinding
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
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

@RunWith(RobolectricTestRunner::class)
@Config(application = ProjectTaskConversationTestApplication::class, sdk = [35], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ProjectRequirementBranchTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun normalChatHidesPriorWorkspaceWorkbenchUntilProjectStateLoads() {
        val project = ProjectPlan(id = "p", workspace = "w", title = "Project", requirements = "",
            purpose = "purpose", workspaceOwnership = "owned", flowSessionIds = listOf("main"))
        val staleTask = ProjectTask(id = "old-task", workspace = "old", projectId = "p", title = "Old task",
            requirement = "")
        val state = MutableStateFlow(ProjectTaskUiState(workspace = "w", tasks = listOf(staleTask), loading = true,
            projects = listOf(project), indexedSessionWorkspaces = setOf("w")))
        val projects = mockk<ProjectTaskViewModel>(relaxed = true)
        every { projects.state } returns state
        every { projects.projectSessionIdsByProject() } returns mapOf(("w" to "p") to setOf("main"))
        val session = ChatSession("main", "Main", 1, 1, workspacePath = "w")
        val agent = mockk<AIAgentViewModel>(relaxed = true)
        every { agent.currentSessionId } returns MutableStateFlow("main")
        every { agent.currentSessionState } returns MutableStateFlow(session)
        every { agent.currentSessionWorkspace } returns MutableStateFlow("w")
        every { agent.messagesState } returns MutableStateFlow(ChatMessagesState("main", emptyList(), true))
        every { agent.sessions } returns MutableStateFlow(listOf(session))

        compose.setContent {
            MaterialTheme {
                rememberProjectChatBinding(agent, projects, {})?.body?.invoke {}
            }
        }

        compose.onNodeWithTag("project_workbench_header").assertDoesNotExist()
        coVerify(exactly = 0) { projects.ensureProjectSession(any(), any()) }
    }

    @Test fun explicitProjectBindingKeepsAnotherWorkspaceSessionHiddenWhenProjectIsMissing() {
        val state = MutableStateFlow(ProjectTaskUiState(workspace = "w", loading = false,
            projects = emptyList(), indexedSessionWorkspaces = setOf("w", "other")))
        val projects = mockk<ProjectTaskViewModel>(relaxed = true)
        every { projects.state } returns state
        val session = ChatSession("other-main", "Other main", 1, 1, workspacePath = "other")
        val agent = mockk<AIAgentViewModel>(relaxed = true)
        every { agent.currentSessionId } returns MutableStateFlow("other-main")
        every { agent.currentSessionState } returns MutableStateFlow(session)
        every { agent.currentSessionWorkspace } returns MutableStateFlow("other")
        every { agent.messagesState } returns MutableStateFlow(ChatMessagesState("other-main", emptyList(), true))
        every { agent.sessions } returns MutableStateFlow(listOf(session))

        compose.setContent {
            MaterialTheme {
                Column {
                    val binding = rememberProjectChatBinding(agent, projects, {}, "p", "w")
                    Text(if (binding == null) "ordinary" else binding.sessionId.orEmpty(),
                        Modifier.testTag("actual_binding_session"))
                    binding?.rootConversation?.invoke()
                    binding?.body?.invoke {}
                }
            }
        }

        compose.onNodeWithTag("actual_binding_session").assertTextEquals("")
        compose.onNodeWithTag("project_workbench_header").assertDoesNotExist()
        compose.onNodeWithTag("project_root_record_other-main").assertDoesNotExist()
        coVerify(exactly = 0) { projects.ensureProjectSession(any(), any()) }
        coVerify(exactly = 0) { projects.ensureBranchSession(any(), any()) }
        verify(exactly = 0) { agent.selectSession(any()) }
    }

    @Test fun sidebarDiscussionWaitsForItsWorkspaceAndIgnoresALateSiblingLookup() {
        val project = ProjectPlan(id = "p", workspace = "w", title = "Project", requirements = "", purpose = "purpose",
            workspaceOwnership = "owned", flowSessionIds = listOf("main"))
        val discussion = ChatSession("discussion", "Branch", 1, 1, workspacePath = "w")
        val sibling = ChatSession("sibling-session", "Sibling", 1, 1, workspacePath = "w")
        val sessions = listOf(ChatSession("main", "Main", 1, 1, workspacePath = "w"), discussion, sibling)
        val branch = ProjectTask(id = "branch", workspace = "w", projectId = "p", title = "Branch",
            requirement = "", sessionIds = listOf(discussion.id), isRequirementBranch = true)
        val siblingBranch = branch.copy(id = "sibling", title = "Sibling", sessionIds = listOf(sibling.id))
        val state = MutableStateFlow(ProjectTaskUiState(workspace = "other", loading = false,
            projects = listOf(project), indexedSessionWorkspaces = setOf("other", "w")))
        val projects = mockk<ProjectTaskViewModel>(relaxed = true)
        every { projects.state } returns state
        every { projects.projectSessionIdsByProject() } returns mapOf(("w" to "p") to setOf(discussion.id, sibling.id))
        coEvery { projects.ensureProjectSession("p", "w") } returns "main"
        coEvery { projects.ensureBranchSession(branch.id, "w") } returns discussion.id
        val lateSession = kotlinx.coroutines.CompletableDeferred<String>()
        var lookupReturned = false
        coEvery { projects.ensureBranchSession(siblingBranch.id, "w") } coAnswers {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { lateSession.await() }
                .also { lookupReturned = true }
        }
        val agent = mockk<AIAgentViewModel>(relaxed = true)
        val current = MutableStateFlow<String?>(discussion.id)
        val selected = MutableStateFlow<ChatSession?>(discussion)
        val messages = MutableStateFlow(ChatMessagesState(discussion.id, emptyList(), true))
        every { agent.currentSessionId } returns current
        every { agent.currentSessionState } returns selected
        every { agent.currentSessionWorkspace } returns MutableStateFlow("w")
        every { agent.messagesState } returns messages
        val indexedSessions = MutableStateFlow(sessions)
        every { agent.sessions } returns indexedSessions
        every { agent.activeAgentSessions } returns MutableStateFlow(emptySet())
        every { agent.processMessages(any(), any()) } returns MutableStateFlow(emptyList())
        every { agent.processText(any()) } returns MutableStateFlow(null)
        every { agent.processTools(any()) } returns MutableStateFlow(emptyList())
        fun select(session: ChatSession) {
            current.value = session.id
            selected.value = session
            messages.value = ChatMessagesState(session.id, emptyList(), true)
        }
        every { agent.selectSession(any()) } answers {
            val id = firstArg<String>()
            select(sessions.single { it.id == id })
        }
        compose.setContent {
            val binding = rememberProjectChatBinding(agent, projects, {})
            Column {
                Text(if (binding == null) "ordinary" else binding.sessionId.orEmpty(),
                    Modifier.testTag("actual_binding_session"))
                if ("w" in state.value.indexedSessionWorkspaces) binding?.body {}
            }
        }
        val binding = compose.onNodeWithTag("actual_binding_session")
        binding.assertTextEquals("ordinary")
        compose.runOnIdle { indexedSessions.value = emptyList() }
        binding.assertTextEquals("ordinary")
        coVerify(exactly = 0) { projects.ensureProjectSession(any(), any()) }
        compose.runOnIdle { indexedSessions.value = sessions }
        binding.assertTextEquals("ordinary")
        verify(atLeast = 1) { projects.projectSessionIdsByProject() }
        compose.runOnIdle {
            state.value = state.value.copy(workspace = "w", loading = true, indexedSessionWorkspaces = emptySet())
        }
        binding.assertTextEquals("ordinary")
        compose.runOnIdle { state.value = state.value.copy(loading = false) }
        binding.assertTextEquals("ordinary")
        compose.runOnIdle {
            state.value = state.value.copy(indexedSessionWorkspaces = setOf("w"),
                failedSessionWorkspaces = setOf("w"), error = "load failed")
        }
        binding.assertTextEquals("")
        compose.onNodeWithText(compose.activity.getString(R.string.project_chat_binding_failed)).assertIsDisplayed()
        coVerify(exactly = 0) { projects.ensureBranchSession(any(), any()) }
        compose.runOnIdle {
            state.value = state.value.copy(tasks = listOf(branch, siblingBranch),
                failedSessionWorkspaces = emptySet(), error = null)
        }
        binding.assertTextEquals(discussion.id)
        verify(atLeast = 1) { agent.processMessages(discussion.id, any()) }
        compose.onNodeWithText(compose.activity.getString(R.string.project_chat_binding_failed)).assertDoesNotExist()
        coVerify(atLeast = 1) { projects.ensureBranchSession(branch.id, "w") }
        try {
            compose.runOnIdle { select(sibling) }
            binding.assertTextEquals("")
            coVerify(atLeast = 1) { projects.ensureBranchSession(siblingBranch.id, "w") }
            compose.runOnIdle { select(discussion) }
            binding.assertTextEquals(discussion.id)
        } finally {
            lateSession.complete(sibling.id)
        }
        compose.runOnIdle {
            assertTrue(lookupReturned)
            assertEquals(discussion, selected.value)
        }
        binding.assertTextEquals(discussion.id)
        coVerify(exactly = 0) { projects.ensureProjectSession(any(), any()) }
        verify(exactly = 0) { agent.selectSession("main") }
        verify(exactly = 0) { agent.selectSession(sibling.id) }

        compose.runOnIdle {
            every { projects.projectSessionIdsByProject() } returns mapOf(("w" to "p") to setOf(sibling.id))
            state.value = state.value.copy(busy = true, tasks = listOf(siblingBranch))
        }
        binding.assertTextEquals("")
        coVerify(exactly = 0) { projects.ensureProjectSession(any(), any()) }
        compose.runOnIdle { state.value = state.value.copy(busy = false, tasks = listOf(branch, siblingBranch)) }
        binding.assertTextEquals(discussion.id)
        compose.runOnIdle { select(discussion) }
        binding.assertTextEquals(discussion.id)
    }

    @Test fun realWorkbenchClickCreatesOnlyAnEmptyBranchAndChangesTheExistingBindingThenReturnsToMain() {
        val project = ProjectPlan(id = "p", workspace = "w", title = "Project", requirements = "", purpose = "purpose",
            workspaceOwnership = "owned", flowSessionIds = listOf("main"))
        val state = MutableStateFlow(ProjectTaskUiState(workspace = "w", loading = false,
            projects = listOf(project), indexedSessionWorkspaces = setOf("w")))
        val projects = mockk<ProjectTaskViewModel>(relaxed = true)
        val linkedSessions = MutableStateFlow(setOf("main"))
        every { projects.state } returns state
        every { projects.projectSessionIdsByProject() } answers { mapOf(("w" to "p") to linkedSessions.value) }
        coEvery { projects.ensureProjectSession("p", "w") } returns "main"
        coEvery { projects.ensureBranchSession("branch", "w") } coAnswers {
            linkedSessions.value = linkedSessions.value + "discussion"
            state.value = state.value.copy(tasks = state.value.tasks.map { task ->
                if (task.id == "branch") task.copy(sessionIds = listOf("discussion")) else task
            })
            "discussion"
        }
        val agent = mockk<AIAgentViewModel>(relaxed = true)
        val main = ChatSession("main", "Main", 1, 1, workspacePath = "w")
        val discussion = ChatSession("discussion", "Branch", 1, 1, workspacePath = "w")
        val sibling = ChatSession("sibling-session", "Sibling", 1, 1, workspacePath = "w")
        val current = MutableStateFlow<String?>("main")
        val selected = MutableStateFlow<ChatSession?>(main)
        val messages = MutableStateFlow(ChatMessagesState("main", emptyList(), true))
        val sessions = MutableStateFlow(listOf(main, discussion))
        every { agent.currentSessionId } returns current
        every { agent.skillEvolutionDraft } returns MutableStateFlow(null)
        every { agent.currentSessionState } returns selected
        every { agent.currentSessionWorkspace } returns MutableStateFlow("w")
        every { agent.messagesState } returns messages
        every { agent.sessions } returns sessions
        every { agent.activeAgentSessions } returns MutableStateFlow(emptySet())
        every { agent.processMessages(any(), any()) } returns MutableStateFlow(emptyList())
        every { agent.processText(any()) } returns MutableStateFlow(null)
        every { agent.processReasoning(any()) } returns MutableStateFlow(null)
        every { agent.processTools(any()) } returns MutableStateFlow(emptyList())
        every { agent.selectSession(any()) } answers {
            val id = firstArg<String>()
            current.value = id
            selected.value = sessions.value.single { it.id == id }
            messages.value = ChatMessagesState(id, emptyList(), true)
        }
        every { projects.createRequirementBranch("p", "Named branch", null, any()) } answers {
            val branch = ProjectTask(id = "branch", workspace = "w", projectId = "p", title = "Named branch",
                requirement = "", sessionIds = emptyList(), isRequirementBranch = true)
            state.value = state.value.copy(tasks = listOf(branch), selectedId = branch.id)
            arg<(String) -> Unit>(3)(branch.id)
        }
        val panelOwner = object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore().apply {
                put(
                    "androidx.lifecycle.ViewModelProvider.DefaultKey:" +
                        ScheduledTasksViewModel::class.java.canonicalName,
                    mockk<ScheduledTasksViewModel>(relaxed = true).also { scheduled ->
                        every { scheduled.tasks } returns MutableStateFlow(emptyList())
                        every { scheduled.sessions } returns MutableStateFlow(emptyList())
                    })
                put(
                    "androidx.lifecycle.ViewModelProvider.DefaultKey:" +
                        StewardPanelViewModel::class.java.canonicalName,
                    StewardPanelViewModel(StewardController(StewardSettingsStore.Noop, mockk()),
                        StewardSettingsStore.Noop, mockk()))
            }
        }
        var binding: ProjectChatBinding? = null
        var diagnosticsOpened = false
        compose.setContent {
            MaterialTheme {
                binding = rememberProjectChatBinding(agent, projects, {}, "p")
                Column {
                    Text(binding?.sessionId.orEmpty(), Modifier.testTag("actual_binding_session"))
                    CompositionLocalProvider(LocalViewModelStoreOwner provides panelOwner) {
                        com.aharou.feature.agent.presentation.component.ProjectChatMenuHost(
                            sessionId = binding?.sessionId,
                            onTerminal = {}, onGit = {}, onBrowser = {}, onSandbox = {}, onShared = {},
                            onDiagnostics = { diagnosticsOpened = true }, inputTokens = 0, outputTokens = 0,
                            unifiedDiagnostics = true) { binding?.body?.invoke({}) }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("actual_binding_session").assertTextEquals("main")
        clearMocks(projects, answers = false)
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.project_view_actions)).performClick()
        compose.onNodeWithTag("project_add_task").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.project_add_task_submit)).assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("Named branch")
        compose.onNodeWithText(compose.activity.getString(R.string.project_add_task_submit)).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("actual_binding_session").assertTextEquals("discussion")
        verify(atLeast = 1) { agent.selectSession("discussion") }
        val selectedBranch = state.value.tasks.single()
        compose.runOnIdle {
            state.value = state.value.copy(tasks = emptyList(), loading = true, indexedSessionWorkspaces = emptySet())
        }
        compose.waitForIdle()
        coVerify(exactly = 0) { projects.ensureProjectSession(any(), any()) }
        compose.runOnIdle {
            state.value = state.value.copy(tasks = listOf(selectedBranch), loading = false,
                indexedSessionWorkspaces = setOf("w"))
        }
        compose.waitForIdle()
        compose.onNodeWithTag("actual_binding_session").assertTextEquals("discussion")
        coVerify(atLeast = 1) { projects.ensureBranchSession("branch", "w") }
        coVerify(exactly = 0) { projects.ensureProjectSession(any(), any()) }
        compose.onNodeWithTag("project_branch_composer").assertExists()
        compose.onNodeWithTag("map_process_sheet").assertDoesNotExist()
        compose.onNodeWithTag("project_branch_inline").assertExists()
        compose.runOnIdle {
            assertEquals(1, state.value.tasks.size)
            assertTrue(state.value.tasks.single().isRequirementBranch)
            assertEquals("", state.value.tasks.single().requirement)
            assertEquals("discussion", binding!!.sessionId)
        }
        verify(exactly = 1) { projects.createRequirementBranch("p", "Named branch", null, any()) }
        verify(exactly = 0) { projects.addTaskByDescription(any(), any(), any()) }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.project_view_actions)).performClick()
        compose.onNodeWithTag("project_flow_start").assertIsEnabled().performClick()
        verify(exactly = 1) { projects.startRequirementBranch("p", "branch") }
        compose.onNodeWithTag("project_branch_delete").performClick()
        compose.onNodeWithTag("project_branch_delete_confirm").assertExists()
        compose.onNodeWithText(compose.activity.getString(android.R.string.cancel)).performClick()
        compose.onNodeWithTag("project_branch_delete_confirm").assertDoesNotExist()
        verify(exactly = 0) { projects.deleteRequirementBranch(any(), any(), any()) }
        compose.runOnIdle { assertEquals(1, state.value.tasks.size) }
        // Unrelated root activity must not steal the explicitly selected branch/composer.
        compose.runOnIdle { sessions.value = listOf(main.copy(updatedAt = 999), discussion) }
        compose.waitForIdle()
        compose.onNodeWithTag("actual_binding_session").assertTextEquals("discussion")
        compose.runOnIdle {
            state.value = state.value.copy(
                tasks = state.value.tasks + ProjectTask(
                    id = "child", workspace = "w", projectId = "p",
                title = "Planned child", requirement = "Build child", parentId = "branch"))
        }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.project_view_actions)).performClick()
        compose.onNodeWithTag("project_mode_toggle").performClick()
        compose.onNodeWithTag("project_tree_body").performScrollToNode(hasTestTag("task_node_child"))
        compose.onNodeWithTag("task_node_child").assertExists()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.project_view_actions)).performClick()
        compose.onNodeWithTag("project_session_diagnostics").assertExists().performClick()
        compose.runOnIdle { assertTrue(diagnosticsOpened) }
        compose.onNodeWithTag("project_tree_body").performScrollToNode(hasTestTag("task_node_root"))
        compose.onNodeWithTag("task_node_root").performClick()
        compose.waitForIdle()
        compose.runOnIdle { assertEquals("main", binding?.sessionId) }
        compose.onNodeWithTag("project_root_conversation").assertExists()
        verify(atLeast = 1) { agent.processMessages("main", any()) }
        // A sidebar session jump must restore its branch from the selected session itself.
        compose.runOnIdle { agent.selectSession("discussion") }
        compose.waitForIdle()
        compose.onNodeWithTag("actual_binding_session").assertTextEquals("discussion")
        // Re-enter a branch, then open the root through the real tree callback.
        compose.runOnIdle { agent.selectSession("main") }
        compose.onNodeWithTag("actual_binding_session").assertTextEquals("main")
        compose.runOnIdle {
            val child = state.value.tasks.single { it.id == "child" }
            state.value = state.value.copy(tasks = state.value.tasks + child.copy(id = "another"))
        }
        compose.onNodeWithTag("actual_binding_session").assertTextEquals("main")
        compose.runOnIdle { state.value = state.value.copy(tasks = state.value.tasks.filterNot { it.id == "another" }) }
        compose.onNodeWithTag("actual_binding_session").assertTextEquals("main")
        compose.onNodeWithTag("project_tree_body").performScrollToNode(hasTestTag("task_node_branch"))
        compose.onNodeWithTag("task_node_branch").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("actual_binding_session").assertTextEquals("discussion")
        compose.onNodeWithTag("project_tree_body").performScrollToNode(hasTestTag("task_node_root"))
        compose.onNodeWithTag("task_node_root").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("project_root_record_main").assertExists()
        compose.onNodeWithTag("actual_binding_session").assertTextEquals("main")
        compose.onNodeWithTag("project_tree_body").performScrollToNode(hasTestTag("task_node_branch"))
        compose.onNodeWithTag("task_node_branch").performClick()
        compose.waitForIdle()
        clearMocks(projects, agent, answers = false)
        var deletionFinished: (() -> Unit)? = null
        every { projects.deleteRequirementBranch("p", "branch", any()) } answers {
            deletionFinished = arg<() -> Unit>(2)
            state.value = state.value.copy(busy = true)
        }
        compose.onNodeWithTag("project_branch_delete").performClick()
        compose.onNodeWithTag("project_branch_delete_confirm").performClick()
        compose.runOnIdle {
            sessions.value = sessions.value + sibling
            state.value = state.value.copy(tasks = state.value.tasks + ProjectTask(id = "sibling", workspace = "w",
                projectId = "p", title = "Sibling", requirement = "", sessionIds = listOf("sibling-session"),
                    isRequirementBranch = true))
        }
        coEvery { projects.ensureBranchSession("sibling", "w") } returns "sibling-session"
        compose.onNodeWithTag("project_tree_body").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(state.value.busy)
            assertEquals(null, binding?.sessionId)
            assertEquals(discussion, selected.value)
        }
        coVerify(exactly = 0) { projects.ensureBranchSession("sibling", "w") }
        verify(exactly = 0) { agent.selectSession("sibling-session") }
        compose.runOnIdle {
            state.value = state.value.copy(
                busy = false,
                tasks = state.value.tasks.filterNot {
                    it.id == "branch" || it.id == "child"
                }
            )
            requireNotNull(deletionFinished).invoke()
        }
        compose.waitForIdle()
        compose.onNodeWithTag("actual_binding_session").assertTextEquals("main")
        compose.onNodeWithTag("project_root_record_main").assertExists()
        compose.runOnIdle { assertEquals("main", selected.value?.id) }
        coVerify(exactly = 1) { projects.ensureProjectSession("p", "w") }
        verify(exactly = 1) { agent.selectSession("main") }
        verify(exactly = 1) { projects.deleteRequirementBranch("p", "branch", any()) }
        clearMocks(projects, agent, answers = false)
        compose.onNodeWithTag("project_tree_body").assertIsDisplayed()
            .performScrollToNode(hasTestTag("task_node_sibling"))
        compose.onNodeWithTag("task_node_sibling").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("project_branch_composer").assertTextEquals(compose.activity.getString(R.string
            .project_branch_composer, "Sibling"))
        compose.onNodeWithTag("actual_binding_session").assertTextEquals("sibling-session")
        compose.runOnIdle {
            assertEquals(false, state.value.busy)
            assertEquals(sibling, selected.value)
        }
        coVerify(atLeast = 1) { projects.ensureBranchSession("sibling", "w") }
        verify(atLeast = 1) { agent.selectSession("sibling-session") }
        coVerify(exactly = 0) { projects.ensureProjectSession(any(), any()) }
        verify(exactly = 0) { agent.selectSession("main") }
        compose.onNodeWithTag("project_tree_body").performScrollToNode(hasTestTag("task_node_root"))
        compose.onNodeWithTag("task_node_root").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("actual_binding_session").assertTextEquals("main")
        compose.runOnIdle { assertEquals(listOf("sibling"), state.value.tasks.map { it.id }) }
        // A refreshed snapshot can remove a branch while its session lookup is still in flight.
        clearMocks(agent, answers = false)
        val lateSession = kotlinx.coroutines.CompletableDeferred<String>()
        var lookupStarted = false
        var lookupReturned = false
        coEvery { projects.ensureBranchSession("sibling", "w") } coAnswers {
            lookupStarted = true
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { lateSession.await() }
                .also { lookupReturned = true }
        }
        try {
            compose.onNodeWithTag("project_tree_body").performScrollToNode(hasTestTag("task_node_sibling"))
            compose.onNodeWithTag("task_node_sibling").performClick()
            compose.runOnIdle {
                assertTrue(lookupStarted)
                state.value = state.value.copy(loading = true, tasks = emptyList())
            }
            compose.runOnIdle {
                assertEquals(null, binding?.sessionId)
                state.value = state.value.copy(loading = false)
            }
            compose.onNodeWithTag("actual_binding_session").assertTextEquals("main")
        } finally {
            lateSession.complete(sibling.id)
        }
        compose.runOnIdle {
            assertTrue(lookupReturned)
            assertEquals("main", selected.value?.id)
        }
        compose.onNodeWithTag("actual_binding_session").assertTextEquals("main")
        verify(exactly = 0) { agent.selectSession("sibling-session") }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.project_view_actions)).performClick()
        compose.onNodeWithTag("project_mode_toggle").performClick()
        compose.onNodeWithTag("map_node_project:p").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("map_root_conversation").assertExists()
        compose.onNodeWithTag("project_root_record_main").assertExists()
        compose.runOnIdle { panelOwner.viewModelStore.clear() }
    }

    @Test fun actualPanelInputAndSendKeepQuestionsReadOnlyAndPlanFiveChildrenInTheSelectedBranch() {
        val project = ProjectPlan(id = "p", workspace = "w", title = "Project", requirements = "", purpose = "purpose",
            workspaceOwnership = "owned", flowSessionIds = listOf("main"))
        val branch = ProjectTask(id = "branch", workspace = "w", projectId = "p", title = "Named branch",
            requirement = "",
            sessionIds = listOf("discussion"), isRequirementBranch = true)
        val ui =
            MutableStateFlow(
                ProjectTaskUiState(
                    workspace = "w",
                    loading = false,
                    projects = listOf(project),
                    tasks = listOf(branch),
                    indexedSessionWorkspaces = setOf("w")
                )
            )
        val projects = mockk<ProjectTaskViewModel>(relaxed = true)
        every { projects.state } returns ui
        coEvery { projects.ensureProjectSession("p", "w") } returns "main"
        coEvery { projects.ensureBranchSession("branch", "w") } returns "discussion"
        val agent = mockk<AIAgentViewModel>(relaxed = true)
        val main = ChatSession("main", "Main", 1, 1, workspacePath = "w")
        val discussion = ChatSession("discussion", "Branch", 1, 1, workspacePath = "w")
        val sibling = ChatSession("sibling-session", "Sibling", 1, 1, workspacePath = "w")
        val sessions = listOf(main, discussion, sibling)
        val current = MutableStateFlow<String?>("main")
        val selected = MutableStateFlow<ChatSession?>(main)
        val messages = MutableStateFlow(ChatMessagesState("main", emptyList(), true))
        val draft = MutableStateFlow("")
        every { agent.currentSessionId } returns current
        every { agent.skillEvolutionDraft } returns MutableStateFlow(null)
        every { agent.currentSessionState } returns selected
        every { agent.currentSessionWorkspace } returns MutableStateFlow("w")
        every { agent.messagesState } returns messages
        val indexedSessions = MutableStateFlow(sessions)
        every { agent.sessions } returns indexedSessions
        every { agent.activeAgentSessions } returns MutableStateFlow(emptySet())
        every { agent.agentState } returns MutableStateFlow(AgentUIState.Idle)
        every { agent.contextUsages } returns MutableStateFlow(emptyMap())
        every { agent.runningTool } returns MutableStateFlow(emptyList())
        every { agent.isCompacting } returns MutableStateFlow(false)
        every { agent.retryState } returns MutableStateFlow(null)
        every { agent.keySwitchState } returns MutableStateFlow(null)
        every { agent.streamingText } returns MutableStateFlow(null)
        every { agent.streamingReasoning } returns MutableStateFlow(null)
        every { agent.reasoningTiming } returns MutableStateFlow(null)
        every { agent.preparingTool } returns MutableStateFlow(null)
        every { agent.pendingToolPermission } returns MutableStateFlow(null)
        every { agent.pendingPermissionBatch } returns MutableStateFlow(null)
        every { agent.pendingToolPermissionSessionTitle } returns MutableStateFlow("")
        every { agent.pendingUserQuestion } returns MutableStateFlow(null)
        every { agent.currentSessionTodoItems } returns MutableStateFlow(emptyList())
        every { agent.queuedRequests } returns MutableStateFlow(emptyList())
        every { agent.targetRewindMessageId } returns MutableStateFlow(null)
        every { agent.currentSessionProviderModel } returns MutableStateFlow(null to null)
        every {
            agent.currentSessionMode
        } returns MutableStateFlow(com.aharou.feature.agent.domain.model.AgentMode.PLAN)
        every {
            agent.currentSessionReasoningEffort
        } returns MutableStateFlow(com.aharou.feature.agent.domain.model.ReasoningEffort.DEFAULT)
        every { agent.slashCommands } returns MutableStateFlow(emptyList())
        every { agent.inputDraft } returns draft
        every {
            agent.fileMentionState
        } returns MutableStateFlow(com.aharou.feature.agent.domain.mention.FileMentionState.Hidden)
        every { agent.pendingAttachments } returns MutableStateFlow(emptyList())
        every { agent.pastedTexts } returns MutableStateFlow(emptyList())
        every { agent.toolExpansionOverrides } returns androidx.compose.runtime.mutableStateMapOf()
        every { agent.turnExpansionOverrides } returns androidx.compose.runtime.mutableStateMapOf()
        every { agent.reasoningExpansionOverrides } returns androidx.compose.runtime.mutableStateMapOf()
        every { agent.reasoningDurations } returns androidx.compose.runtime.mutableStateMapOf()
        every { agent.streamingReasoningKey(any()) } returns "reasoning"
        every { agent.turnKeysOf(any()) } returns emptyMap()
        every { agent.llmCallEvents } returns kotlinx.coroutines.flow.MutableSharedFlow()
        every { agent.pendingPlanApproval } returns MutableStateFlow(null)
        every { agent.pendingPlanApprovalSessionTitle } returns MutableStateFlow("")
        every { agent.rewindPreviewFiles } returns MutableStateFlow(0)
        every { agent.rewindUndoRecords } returns MutableStateFlow(emptyList())
        every { agent.rewindConflicts } returns MutableStateFlow(emptyList())
        every { agent.subAgentCardBridge } returns com.aharou.feature.agent.presentation.component.SubAgentCardBridge(
            MutableStateFlow(emptyMap()), {}, {})
        every { agent.processMessages(any(), any()) } returns MutableStateFlow(emptyList())
        every { agent.processText(any()) } returns MutableStateFlow(null)
        every { agent.processReasoning(any()) } returns MutableStateFlow(null)
        every { agent.processTools(any()) } returns MutableStateFlow(emptyList())
        every { agent.expandPastes(any()) } answers { firstArg<String>() }
        every { agent.updateInputDraft(any()) } answers { draft.value = firstArg() }
        every { agent.clearInputDraft() } answers { draft.value = "" }
        every { agent.selectSession(any()) } answers {
            val id = firstArg<String>()
            current.value = id
            selected.value = sessions.single { it.id == id }
            messages.value = ChatMessagesState(id, emptyList(), true)
            draft.value = ""
        }
        val repository = mockk<com.aharou.feature.agent.data.task.ProjectTaskRepository>()
        val stores = MutableStateFlow(mapOf("w" to com.aharou.feature.agent.data.task.ProjectTaskSnapshot(
            tasks = listOf(branch), projects = listOf(project))))
        every { repository.snapshots } returns stores
        coEvery { repository.load("w") } answers { stores.value.getValue("w") }
        coEvery { repository.appendBranchRequirements("branch", "Plan five tasks", "w") } answers {
            val children = (1..5).map { ProjectTask(id = "c$it", workspace = "w", projectId = "p", title = "Child $it",
                requirement = "Work $it", parentId = "branch", constraints = listOf("Keep original data")) }
            stores.value = mapOf("w" to stores.value.getValue("w").copy(tasks = listOf(branch) + children))
            ui.value = ui.value.copy(tasks = listOf(branch) + children)
            com.aharou.feature.agent.data.task.ProjectPlanOutcome(project, false)
        }
        val tool = com.aharou.feature.agent.domain.tool.session.ProjectTaskTool(repository, mockk(relaxed = true))
        every { agent.currentSessionReceipts } returns MutableStateFlow(emptyList())
        val sent = mutableListOf<Pair<String, String?>>()
        every {
            agent.enqueueAgentRequest(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            val request = arg<String>(0)
            val target = arg<String?>(8)
            sent += request to target
            // Deterministic model stand-in: only the explicit planning request calls the real scoped tool.
            if (request == "Plan five tasks") {
                assertEquals(request, arg<String>(1))
                assertEquals("discussion", target)
                assertEquals("w", arg<String>(4))
                val result = kotlinx.coroutines.runBlocking {
                    tool.executeWithContext(mapOf("action" to kotlinx.serialization.json.JsonPrimitive("plan"),
                        "requirement" to kotlinx.serialization.json.JsonPrimitive(request)),
                        com.aharou.feature.agent.domain.model.AgentContext(null, null, arg<String>(4), null,
                            sessionId = target, mode = com.aharou.feature.agent.domain.model.AgentMode.PLAN))
                }
                assertTrue(result is com.aharou.feature.agent.domain.tool.ToolResult.Success)
            }
        }
        val panelOwner = object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore().apply {
                put(
                    "androidx.lifecycle.ViewModelProvider.DefaultKey:" +
                        InjectedContextViewModel::class.java.canonicalName,
                    InjectedContextViewModel(InjectedContextStore()))
                put(
                    "androidx.lifecycle.ViewModelProvider.DefaultKey:" +
                        com.aharou.feature.plugin.presentation.PluginViewModel::class.java.canonicalName,
                    mockk<com.aharou.feature.plugin.presentation.PluginViewModel>(relaxed = true).also { plugins ->
                        every { plugins.generations } returns MutableStateFlow(emptyMap())
                        coEvery { plugins.sessionComponents(any()) } returns emptyList()
                    })
                put(
                    "androidx.lifecycle.ViewModelProvider.DefaultKey:" +
                        ScheduledTasksViewModel::class.java.canonicalName,
                    mockk<ScheduledTasksViewModel>(relaxed = true).also { scheduled ->
                        every { scheduled.tasks } returns MutableStateFlow(emptyList())
                        every { scheduled.sessions } returns MutableStateFlow(emptyList())
                    })
                put(
                    "androidx.lifecycle.ViewModelProvider.DefaultKey:" +
                        ModelRouteGroupViewModel::class.java.canonicalName,
                    mockk<ModelRouteGroupViewModel>(relaxed = true).also { routes ->
                        every { routes.groups } returns MutableStateFlow(emptyList())
                        every { routes.readError } returns MutableStateFlow(false)
                    })
                put(
                    "androidx.lifecycle.ViewModelProvider.DefaultKey:" +
                        StewardPanelViewModel::class.java.canonicalName,
                    StewardPanelViewModel(StewardController(StewardSettingsStore.Noop, mockk()),
                        StewardSettingsStore.Noop, mockk()))
            }
        }
        try {
        compose.setContent {
            MaterialTheme {
                val binding = rememberProjectChatBinding(agent, projects, {}, "p")!!
                CompositionLocalProvider(LocalViewModelStoreOwner provides panelOwner) {
                    com.aharou.feature.agent.presentation.component.AIChatPanel(
                        viewModel = agent,
                        bodyOverride = binding.body,
                        floatingComposer = true,
                        composerSessionId = binding.sessionId,
                        projectConversation = binding.rootConversation
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("project_main_conversation").assertDoesNotExist()
        compose.onNodeWithTag("project_context_status").assertDoesNotExist()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.project_view_actions)).performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.session_diagnostics_title)).performClick()
        compose.onNodeWithTag("session_diagnostics").assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.session_context_no_snapshot)).assertExists()
        compose.onNodeWithTag("diagnostics_section_PLANNING").performScrollTo().performClick()
        compose.onNodeWithTag("diagnostics_section_CONTEXT").performScrollTo().performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.session_context_no_snapshot)).assertDoesNotExist()
        compose.onNodeWithTag("diagnostics_section_CONTEXT").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.session_context_no_snapshot)).assertExists()
        compose.onNodeWithTag("diagnostics_section_ACTIVITY").performScrollTo().performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.activity_sheet_empty)).assertExists()
        compose.onNodeWithTag("diagnostics_close").performClick()
        compose.waitForIdle()
        fun send(text: String) {
            if (compose.onAllNodesWithTag("project_composer_capsule").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithContentDescription(
                    compose.activity.getString(R.string.project_expand_input)
                ).assertExists()
                compose.onNodeWithText(
                    compose.activity.getString(R.string.project_chat_input_hint)
                ).assertDoesNotExist()
            }
            if (compose.onAllNodesWithTag("project_composer_capsule").fetchSemanticsNodes().isNotEmpty())
                compose.onNodeWithTag("project_composer_capsule").performClick()
            compose.onNode(hasSetTextAction()).performTextInput(text)
            compose.onNodeWithContentDescription(compose.activity.getString(R.string.chat_send)).performClick()
            compose.waitForIdle()
        }
        send("What is this project?")
        compose.runOnIdle { assertEquals(listOf(branch), ui.value.tasks); assertEquals("main", sent.last().second) }
        compose.onNodeWithText("Named branch").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("map_process_sheet").assertDoesNotExist()
        compose.onNodeWithTag("project_branch_inline").assertExists()
        send("Explain this branch")
        compose.runOnIdle { assertEquals(listOf(branch), ui.value.tasks); assertEquals("discussion",
            sent.last().second) }
        io.mockk.coVerify(exactly = 0) { repository.appendBranchRequirements(any(), any(), any()) }
        send("Plan five tasks")
        compose.runOnIdle {
            assertEquals("discussion", sent.last().second)
            val children = ui.value.tasks.filterNot { it.isRequirementBranch }
            assertEquals(5, children.size)
            assertTrue(children.all { it.parentId == "branch" && it.constraints == listOf("Keep original data") })
        }
        io.mockk.coVerify(exactly = 1) { repository.appendBranchRequirements("branch", "Plan five tasks", "w") }
        io.mockk.coVerify(exactly = 0) { repository.appendRequirements(any(), any(), any()) }
        val siblingBranch = branch.copy(id = "sibling", title = "Sibling", sessionIds = listOf(sibling.id))
        coEvery { projects.ensureBranchSession("sibling", "w") } returns sibling.id
        compose.runOnIdle { ui.value = ui.value.copy(tasks = ui.value.tasks + siblingBranch) }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.project_view_actions)).performClick()
        compose.onNodeWithTag("project_mode_toggle").performClick()
        compose.onNodeWithTag("project_tree_body").performScrollToNode(hasTestTag("task_node_sibling"))
        compose.onNodeWithTag("task_node_sibling").performClick()
        compose.runOnIdle { assertEquals(sibling, selected.value) }
        verify(exactly = 1) { projects.select("sibling") }
        send("Explain the sibling")
        compose.runOnIdle { assertEquals("Explain the sibling" to "sibling-session", sent.last()) }

        var onDeleted: (() -> Unit)? = null
        every { projects.deleteRequirementBranch("p", "sibling", any()) } answers {
            onDeleted = arg<() -> Unit>(2)
        }
        compose.onNodeWithTag("project_branch_delete").performClick()
        compose.onNodeWithTag("project_branch_delete_confirm").performClick()
        compose.runOnIdle {
            assertEquals(sibling, selected.value)
            ui.value = ui.value.copy(tasks = ui.value.tasks.filterNot { it.id == "sibling" }, selectedId = null)
            requireNotNull(onDeleted).invoke()
        }
        compose.onNodeWithTag("project_branch_composer").assertDoesNotExist()
        compose.runOnIdle { assertEquals(main, selected.value) }
        send("Back to the project")
        compose.runOnIdle { assertEquals("Back to the project" to "main", sent.last()) }
        } finally {
            compose.runOnIdle { panelOwner.viewModelStore.clear() }
        }
    }

    @Test fun actualDetailChildActionCreatesAContainerAndContainerHasNoExecutionOrEditActions() {
        val parent =
            ProjectTask(
                id = "parent",
                workspace = "w",
                projectId = "p",
                title = "Parent",
                requirement = "Existing work"
            )
        val state = MutableStateFlow(ProjectTaskUiState(workspace = "w", loading = false, tasks = listOf(parent)))
        val projects = mockk<ProjectTaskViewModel>(relaxed = true)
        every { projects.state } returns state
        var backs = 0
        every { projects.createRequirementBranch("p", "Child branch", "parent", any()) } answers {
            arg<
                (
                    String
                ) -> Unit
                >(3)("b")
        }
        compose.setContent { MaterialTheme {
            com.aharou.feature.agent.presentation.component.ProjectTaskDetailScreen("parent", projects, { backs++ }, {},
                runExecution = { _, _, _ -> error("no execution expected") })
        } }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.project_more_options)).performClick()
        compose.onNodeWithTag("detail_add_child").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("Child branch")
        compose.onNodeWithText(compose.activity.getString(R.string.project_add_task_submit)).performClick()
        compose.runOnIdle { assertEquals(1, backs) }
        verify(exactly = 1) { projects.createRequirementBranch("p", "Child branch", "parent",
            any()); projects.select("b") }
        verify(exactly = 0) { projects.addTaskByDescription(any(), any(), any()) }
        compose.runOnIdle {
            state.value = state.value.copy(tasks = listOf(parent.copy(isRequirementBranch = true, requirement = "")))
        }
        compose.onNodeWithTag("task_start").assertDoesNotExist()
        compose.onNodeWithTag("task_accept").assertDoesNotExist()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.project_more_options)).performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.project_task_edit)).assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.project_task_new_execution)).assertDoesNotExist()
    }
}
