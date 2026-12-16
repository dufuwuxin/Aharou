package com.aharou.feature.agent.presentation

import com.aharou.feature.agent.data.task.ProjectPlanOutcome
import com.aharou.feature.agent.data.task.ProjectTaskRepository
import com.aharou.feature.agent.data.task.ProjectTaskSnapshot
import com.aharou.feature.agent.domain.runner.AgentTurnRunner
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.task.ProjectPlan
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectTaskViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val repository = mockk<ProjectTaskRepository>()
    private val workflow = mockk<com.aharou.feature.agent.domain.task.ProjectWorkflowRunner>()
    private val sessions = mockk<SessionUseCase>()
    private val workspaces = mockk<com.aharou.feature.workspace.data.repository.WorkspaceRepository>()
    private val runner = mockk<AgentTurnRunner>()
    private lateinit var flows: com.aharou.feature.agent.domain.task.ProjectFlowController
    private lateinit var viewModel: ProjectTaskViewModel

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { workspaces.workspaces } returns MutableStateFlow(emptyList())
        coEvery { workspaces.activateProjectWorkspace(any(), any(), any()) } returns true
        every { repository.snapshots } returns MutableStateFlow(emptyMap())
        coEvery { repository.load(any()) } returns ProjectTaskSnapshot()
        coEvery { repository.createOwnedProject(any(), any(), any(), any()) } answers {
            ProjectPlanOutcome(ProjectPlan(id = arg(3), workspace = "/owned/${arg<String>(3)}", title = firstArg(),
                purpose = secondArg(), workspaceOwnership = "owned"), ruleFallback = false)
        }
        coEvery { repository.appendRequirements(any(), any(), any()) } answers {
            ProjectPlanOutcome(ProjectPlan(id = firstArg(), workspace = thirdArg(), title = "p",
                requirements = secondArg()), ruleFallback = false)
        }
        coEvery { repository.supplement(any(), any(), any()) } returns false
        coEvery { workflow.members() } returns listOf("member")
        flows = com.aharou.feature.agent.domain.task.ProjectFlowController(
            repository,
            javax.inject.Provider {
                workflow
            }
        )
        viewModel = ProjectTaskViewModel(repository, sessions, runner, workflow, flows,
            javax.inject.Provider { workspaces })
    }

    @After fun tearDown() {
        flows.state.value.projects.forEach { flows.stopProject(it.projectId, it.workspace) }
        flows.state.value.tasks.forEach { flows.cancelExecution(it.taskId, it.workspace) }
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    @Test fun projectSessionIndexIncludesOnlyExplicitProjectLinks() = runTest(dispatcher) {
        val project = ProjectPlan(id = "p", workspace = "/first", title = "p", flowSessionIds = listOf("flow-session"))
        val secondProject = ProjectPlan(id = "q", workspace = "/first", title = "q")
        val duplicateIdProject = ProjectPlan(id = "p", workspace = "/other", title = "duplicate")
        val tasks = listOf(
            projectTask.copy(sessionIds = listOf("task-session"), processSessionIds = listOf("process-session")),
            projectTask.copy(id = "other", projectId = "other-project", sessionIds = listOf("other-session")),
            projectTask.copy(id = "branch", projectId = "p", isRequirementBranch = true,
                sessionIds = listOf("draft-session")),
        )
        (repository.snapshots as MutableStateFlow<Map<String, ProjectTaskSnapshot>>).value = mapOf(
            "/first" to ProjectTaskSnapshot(projects = listOf(project, secondProject), tasks = tasks),
            "/other" to ProjectTaskSnapshot(
                projects = listOf(ProjectPlan(id = "other-project", workspace = "/other", title = "other"),
                    duplicateIdProject),
                tasks = listOf(projectTask.copy(id = "other-project-task", projectId = "other-project",
                    sessionIds = listOf("foreign-linked")),
                    projectTask.copy(id = "duplicate-project-task", projectId = "p",
                        sessionIds = listOf("other-flow"))))
        )

        assertEquals(
            mapOf(
                ("/first" to "p") to setOf("flow-session", "task-session", "process-session", "draft-session"),
                ("/other" to "p") to setOf("other-flow"),
                ("/other" to "other-project") to setOf("foreign-linked"),
            ),
            viewModel.projectSessionIdsByProject(),
        )
    }

    @Test fun previewAndRuleFallbackNeverAutomaticallyStartExecution() = runTest(dispatcher) {
        val project = ProjectPlan(id = "p", workspace = "/first", title = "p", requirements = "old")
        val snapshot = ProjectTaskSnapshot(projects = listOf(project), tasks = listOf(projectTask))
        (repository.snapshots as MutableStateFlow<Map<String, ProjectTaskSnapshot>>).value = mapOf("/first" to snapshot)
        coEvery { repository.load("/first") } returns snapshot
        val preview = com.aharou.feature.agent.data.task.ProjectRequirementPreview(project, snapshot.tasks,
            "new", listOf(projectTask.copy(id = "new")), true)
        coEvery { repository.previewRequirements("p", "new", "/first") } returns preview
        coEvery { repository.applyRequirementsPreview(preview) } returns ProjectPlanOutcome(project, true)
        viewModel.workspace("/first"); runCurrent()
        viewModel.previewRequirements("p", "new"); runCurrent()
        org.junit.Assert.assertEquals(preview, viewModel.state.value.requirementPreview)
        coVerify(exactly = 0) { repository.applyRequirementsPreview(any()) }
        coVerify(exactly = 0) { workflow.run(any(), any(), any()) }
        viewModel.confirmRequirementPreview("request", startExecution = true); runCurrent()
        coVerify(exactly = 1) { repository.applyRequirementsPreview(preview) }
        coVerify(exactly = 0) { workflow.run(any(), any(), any()) }
        org.junit.Assert.assertEquals("request", viewModel.state.value.appendSucceededRequest)
        coEvery { repository.appendRequirements("p", "more", "/first") } returns ProjectPlanOutcome(project, true)
        viewModel.appendRequirements("p", "more", "fallback"); runCurrent()
        coVerify(exactly = 0) { workflow.run(any(), any(), any()) }
    }

    @Test fun deletionUsesProjectWorkspaceAndKeepsConversations() = runTest(dispatcher) {
        val project = ProjectPlan(id = "owned", workspace = "/owned", title = "p", requirements = "r",
            workspaceOwnership = "owned")
        (repository.snapshots as MutableStateFlow<Map<String,
            ProjectTaskSnapshot>>).value = mapOf("/owned" to ProjectTaskSnapshot(projects = listOf(project)))
        coEvery { repository.deleteProject("owned", "/owned") } returns true
        viewModel.workspace("/other"); runCurrent()
        viewModel.deleteProject(project); runCurrent()
        coVerify(exactly = 1) { repository.deleteProject("owned", "/owned") }
        coVerify(exactly = 0) { repository.deleteProject("owned", "/other") }
    }

    @Test fun deletionWaitsForRunningProjectCleanupBeforeRemovingIt() = runTest(dispatcher) {
        val project = ProjectPlan(id = "p", workspace = "/first", title = "p", requirements = "r")
        val task = projectTask
        val snapshot = ProjectTaskSnapshot(projects = listOf(project), tasks = listOf(task))
        (repository.snapshots as MutableStateFlow<Map<String, ProjectTaskSnapshot>>).value = mapOf("/first" to snapshot)
        coEvery { repository.load("/first") } returns snapshot
        coEvery { repository.deleteProject("p", "/first") } returns true
        val finish = kotlinx.coroutines.CompletableDeferred<Unit>()
        var cancelled = false
        coEvery { workflow.run("p", "/first") } coAnswers {
            try { kotlinx.coroutines.awaitCancellation() } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { cancelled = true; finish.await() }
            }
        }
        viewModel.workspace("/first"); runCurrent(); viewModel.selectProject("p"); viewModel.select("t")
        viewModel.startProject("p"); runCurrent()
        org.junit.Assert.assertTrue(viewModel.canDeleteProject(project))
        viewModel.deleteProject("p"); runCurrent()
        org.junit.Assert.assertTrue(cancelled)
        coVerify(exactly = 0) { repository.deleteProject(any(), any()) }
        finish.complete(Unit); runCurrent()
        coVerify(exactly = 1) { repository.deleteProject("p", "/first") }
        org.junit.Assert.assertNull(viewModel.state.value.selectedProjectId)
        org.junit.Assert.assertNull(viewModel.state.value.selectedId)
        org.junit.Assert.assertTrue(flows.state.value.projects.isEmpty())
        org.junit.Assert.assertFalse(viewModel.state.value.busy)
    }

    @Test fun deletionWaitsForLocalExecutionAndKeepsSameTaskIdInOtherWorkspace() = runTest(dispatcher) {
        val firstTask = projectTask.copy(status = com.aharou.feature.agent.domain.task.ProjectTaskStatus.RUNNING)
        val otherTask = firstTask.copy(workspace = "/other", projectId = "other")
        val firstProject = ProjectPlan(id = "p", workspace = "/first", title = "p", requirements = "r",
            workspaceOwnership = "owned")
        val stores = mapOf(
            "/first" to ProjectTaskSnapshot(tasks = listOf(firstTask), projects = listOf(firstProject)),
            "/other" to ProjectTaskSnapshot(tasks = listOf(otherTask), projects = listOf(ProjectPlan(id = "other",
                workspace = "/other", title = "q", requirements = "r")))
        )
        (repository.snapshots as MutableStateFlow<Map<String, ProjectTaskSnapshot>>).value = stores
        coEvery { repository.load(any()) } answers { stores.getValue(firstArg()) }
        coEvery { repository.save(any()) } answers { firstArg() }
        coEvery {
            runner.createSessionEntity(any())
        } answers { rootSession("session-" + firstArg<String>(), firstArg()) }
        coEvery { sessions.upsertSession(any()) } returns Unit
        val firstStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val otherStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val cleanup = kotlinx.coroutines.CompletableDeferred<Unit>()
        val deleted = kotlinx.coroutines.CompletableDeferred<Unit>()
        var firstCancelled = false
        var otherCancelled = false
        coEvery { repository.deleteProject("p", "/first") } answers { deleted.complete(Unit); true }
        viewModel.workspace("/first"); runCurrent()
        viewModel.execute(firstTask, true) { _, _, _ ->
            firstStarted.complete(Unit)
            try { kotlinx.coroutines.awaitCancellation() } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { firstCancelled =
                    true; cleanup.await() }
            }
        }
        firstStarted.await()
        viewModel.workspace("/other"); runCurrent()
        viewModel.execute(otherTask, true) { _, _, _ ->
            otherStarted.complete(Unit)
            try { kotlinx.coroutines.awaitCancellation() } finally { otherCancelled = true }
        }
        otherStarted.await()
        viewModel.selectProject("other"); viewModel.select("t")
        viewModel.deleteProject(firstProject); runCurrent()
        org.junit.Assert.assertTrue(firstCancelled)
        org.junit.Assert.assertFalse(otherCancelled)
        org.junit.Assert.assertFalse(deleted.isCompleted)
        coVerify(exactly = 0) { repository.deleteProject(any(), any()) }
        cleanup.complete(Unit)
        deleted.await(); runCurrent()
        org.junit.Assert.assertFalse(otherCancelled)
        org.junit.Assert.assertEquals("other", viewModel.state.value.selectedProjectId)
        org.junit.Assert.assertEquals("t", viewModel.state.value.selectedId)
        viewModel.cancelExecution("t")
        viewModel.state.first { it.activeTaskIds.isEmpty() }
    }

    @Test fun failedDeletionKeepsTheProjectAndSelection() = runTest(dispatcher) {
        val project = ProjectPlan(id = "p", workspace = "/first", title = "p", requirements = "r")
        (repository.snapshots as MutableStateFlow<Map<String,
            ProjectTaskSnapshot>>).value = mapOf("/first" to ProjectTaskSnapshot(projects = listOf(project)))
        coEvery { repository.deleteProject("p", "/first") } throws IllegalStateException("WRITE_FAILED")
        viewModel.workspace("/first"); runCurrent(); viewModel.selectProject("p")
        viewModel.deleteProject("p"); runCurrent()
        org.junit.Assert.assertEquals(listOf(project), viewModel.state.value.projects)
        org.junit.Assert.assertEquals("p", viewModel.state.value.selectedProjectId)
        org.junit.Assert.assertEquals("WRITE_FAILED", viewModel.state.value.error)
        org.junit.Assert.assertTrue(viewModel.canDeleteProject(project))
    }

    @Test fun explicitStartPlansSavedPurposeAndRunsWithoutSendingAnotherMessage() = runTest(dispatcher) {
        val project = ProjectPlan("p", "/first", "p", "", purpose = "Build the requested feature")
        val stores = repository.snapshots as MutableStateFlow<Map<String, ProjectTaskSnapshot>>
        stores.value = mapOf("/first" to ProjectTaskSnapshot(projects = listOf(project)))
        coEvery { repository.addTaskByDescription("p", project.purpose, "/first", null) } coAnswers {
            stores.value = mapOf("/first" to ProjectTaskSnapshot(projects = listOf(project),
                tasks = listOf(projectTask.copy(projectId = "p"))))
            ProjectPlanOutcome(project, false)
        }
        coEvery { workflow.run("p", "/first") } returns Unit
        viewModel.workspace("/first"); runCurrent()
        viewModel.startProject("p"); viewModel.startProject("p"); runCurrent()
        coVerify(exactly = 1) { repository.addTaskByDescription("p", project.purpose, "/first", null) }
        coVerify(exactly = 1) { workflow.run("p", "/first") }
        coVerify(exactly = 0) { repository.appendRequirements(any(), any(), any()) }
    }

    @Test fun oneProjectStartIsIdempotentAndDoesNotFollowWorkspaceSwitch() = runTest(dispatcher) {
        val finish = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { workflow.run("p", "/first") } coAnswers { finish.await() }
        viewModel.workspace("/first"); runCurrent()
        viewModel.startProject("p"); viewModel.startProject("p")
        viewModel.workspace("/second"); runCurrent()
        org.junit.Assert.assertTrue(viewModel.state.value.activeProjectIds.isEmpty())
        coVerify(exactly = 1) { workflow.run("p", "/first") }
        coVerify(exactly = 0) { workflow.run("p", "/second") }
        viewModel.workspace("/first"); runCurrent()
        viewModel.stopProject("p"); runCurrent()
        org.junit.Assert.assertTrue(viewModel.state.value.activeProjectIds.isEmpty())
    }

    @Test fun queuedProjectCreationKeepsTheSubmittingWorkspace() = runTest(dispatcher) {
        viewModel.workspace("/first")
        runCurrent()
        viewModel.createProject("project", "requirement")
        viewModel.workspace("/second")
        runCurrent()
        coVerify(exactly = 1) { repository.createOwnedProject("project", "requirement", "/first", any()) }
        coVerify(exactly = 0) { repository.createOwnedProject(any(), any(), "/second", any()) }
    }

    @Test fun localCreationPublishesCompletionWithoutChangingSelectionOrStartingAFlow() = runTest(dispatcher) {
        viewModel.workspace("/first"); runCurrent()
        viewModel.createProject("project", "purpose")
        org.junit.Assert.assertTrue(viewModel.state.value.creating)
        org.junit.Assert.assertTrue(viewModel.state.value.busy)
        runCurrent()
        val state = viewModel.state.value
        val id = requireNotNull(state.createdProjectId)
        org.junit.Assert.assertFalse(state.busy)
        org.junit.Assert.assertFalse(state.creating)
        org.junit.Assert.assertFalse(state.loading)
        org.junit.Assert.assertNull(state.selectedProjectId)
        org.junit.Assert.assertEquals("/first", state.workspace)
        coVerify(exactly = 0) { workspaces.activateProjectWorkspace(any(), any(), any()) }
        org.junit.Assert.assertEquals(id, state.projects.single().id)
        org.junit.Assert.assertEquals("purpose", state.projects.single().purpose)
        org.junit.Assert.assertTrue(state.tasks.isEmpty())
        org.junit.Assert.assertTrue(state.planningProjectIds.isEmpty())
        org.junit.Assert.assertTrue(state.ruleFallbackProjectIds.isEmpty())
        org.junit.Assert.assertTrue(state.activeProjectIds.isEmpty())
        coVerify(exactly = 0) { workflow.run(any(), any()) }
    }

    @Test fun sameFrameAndCrossWorkspaceClicksCannotAllocateTwiceWhileSaving() = runTest(dispatcher) {
        val creation = kotlinx.coroutines.CompletableDeferred<ProjectPlanOutcome>()
        coEvery { repository.createOwnedProject(any(), any(), any(), any()) } coAnswers { creation.await() }
        viewModel.workspace("/first"); runCurrent()
        viewModel.createProject("project", "purpose")
        viewModel.createProject("duplicate", "purpose"); runCurrent()
        org.junit.Assert.assertTrue(viewModel.state.value.creating)
        org.junit.Assert.assertTrue(viewModel.state.value.busy)
        viewModel.workspace("/second"); runCurrent()
        viewModel.createProject("duplicate after switch", "purpose"); runCurrent()
        creation.complete(ProjectPlanOutcome(ProjectPlan("new", "/owned", "project", purpose = "purpose",
            workspaceOwnership = "owned"), false)); runCurrent()
        coVerify(exactly = 1) { repository.createOwnedProject(any(), any(), any(), any()) }
        coVerify(exactly = 0) { workspaces.activateProjectWorkspace(any(), any(), any()) }
        org.junit.Assert.assertEquals("/second", viewModel.state.value.workspace)
        org.junit.Assert.assertNull(viewModel.state.value.selectedProjectId)
        org.junit.Assert.assertNotNull(viewModel.state.value.createdProjectId)
        org.junit.Assert.assertFalse(viewModel.state.value.creating)
        org.junit.Assert.assertFalse(viewModel.state.value.busy)
    }

    @Test fun savedProjectIsVisibleBeforeWorkspaceDiscoveryAndHiddenWhenLaterUnavailable() = runTest(dispatcher) {
        val source = com.aharou.feature.workspace.domain.model.Workspace("source", "/first")
        val target = com.aharou.feature.workspace.domain.model.Workspace("owned", "/owned/new")
        val known = MutableStateFlow(listOf(source))
        val stores = MutableStateFlow(mapOf("/first" to ProjectTaskSnapshot()))
        every { workspaces.workspaces } returns known
        every { repository.snapshots } returns stores
        coEvery { repository.createOwnedProject(any(), any(), any(), any()) } coAnswers {
            val project = ProjectPlan(id = arg(3), workspace = target.path, title = firstArg(), purpose = secondArg(),
                workspaceOwnership = "owned")
            stores.value = stores.value + (target.path to ProjectTaskSnapshot(projects = listOf(project)))
            ProjectPlanOutcome(project, false)
        }
        viewModel = ProjectTaskViewModel(repository, sessions, runner, workflow, flows,
            javax.inject.Provider { workspaces })
        viewModel.workspace(source.path); runCurrent()
        viewModel.createProject("project", "purpose"); runCurrent()
        val id = requireNotNull(viewModel.state.value.createdProjectId)
        org.junit.Assert.assertFalse(viewModel.state.value.creating)
        org.junit.Assert.assertFalse(viewModel.state.value.busy)
        org.junit.Assert.assertEquals(id, viewModel.state.value.projects.single().id)
        stores.value = stores.value + ("/unrelated" to ProjectTaskSnapshot())
        runCurrent()
        org.junit.Assert.assertEquals(id, viewModel.state.value.projects.single().id)
        known.value = listOf(source, target); runCurrent()
        org.junit.Assert.assertEquals(id, viewModel.state.value.projects.single().id)
        org.junit.Assert.assertNull(viewModel.state.value.selectedProjectId)
        org.junit.Assert.assertFalse(viewModel.state.value.busy)
        known.value = listOf(source, target.copy(available = false)); runCurrent()
        org.junit.Assert.assertTrue(viewModel.state.value.projects.isEmpty())
        coVerify(exactly = 1) { repository.createOwnedProject(any(), any(), source.path, any()) }
        coVerify(exactly = 0) { workflow.run(any(), any()) }
    }

    @Test fun creationNeverAttemptsActivationEvenWhenActivationWouldFail() = runTest(dispatcher) {
        viewModel.workspace("/first"); runCurrent()
        coEvery {
            workspaces.activateProjectWorkspace(any(), any(), any())
        } throws IllegalStateException("activation failed")
        viewModel.createProject("project", "purpose"); runCurrent()
        val state = viewModel.state.value
        org.junit.Assert.assertNotNull(state.createdProjectId)
        org.junit.Assert.assertEquals(state.createdProjectId, state.projects.single().id)
        org.junit.Assert.assertNull(state.selectedProjectId)
        org.junit.Assert.assertNull(state.error)
        org.junit.Assert.assertFalse(state.creating)
        org.junit.Assert.assertFalse(state.busy)
        coVerify(exactly = 1) { repository.createOwnedProject(any(), any(), any(), any()) }
        coVerify(exactly = 0) { workflow.run(any(), any()) }
    }

    @Test fun creationFailureAndCancellationBothReleaseTheOwnerForRetry() = runTest(dispatcher) {
        viewModel.workspace("/first"); runCurrent()
        coEvery {
            repository.createOwnedProject(any(), any(), any(), any())
        } throws IllegalStateException("allocation failed")
        viewModel.createProject("project", "purpose"); runCurrent()
        org.junit.Assert.assertFalse(viewModel.state.value.creating)
        org.junit.Assert.assertFalse(viewModel.state.value.busy)
        org.junit.Assert.assertEquals("allocation failed", viewModel.state.value.error)
        coEvery {
            repository.createOwnedProject(any(), any(), any(), any())
        } throws kotlinx.coroutines.CancellationException("cancelled")
        viewModel.createProject("project", "purpose")
        org.junit.Assert.assertTrue(viewModel.state.value.creating)
        org.junit.Assert.assertNull(viewModel.state.value.error)
        runCurrent()
        org.junit.Assert.assertFalse(viewModel.state.value.creating)
        org.junit.Assert.assertFalse(viewModel.state.value.busy)
        coEvery { repository.createOwnedProject(any(), any(), any(), any()) } answers {
            ProjectPlanOutcome(ProjectPlan(id = arg(3), workspace = "/retry", title = firstArg(),
                purpose = secondArg()), false)
        }
        viewModel.createProject("project", "purpose"); runCurrent()
        org.junit.Assert.assertEquals("/first", viewModel.state.value.workspace)
        org.junit.Assert.assertNull(viewModel.state.value.selectedProjectId)
        org.junit.Assert.assertNotNull(viewModel.state.value.createdProjectId)
        coVerify(exactly = 3) { repository.createOwnedProject(any(), any(), any(), any()) }
    }

    @Test fun lateCreationRemainsDiscoverableWithoutTakingNewSelectionOrStartingAFlow() = runTest(dispatcher) {
        val result = kotlinx.coroutines.CompletableDeferred<ProjectPlanOutcome>()
        coEvery { repository.createOwnedProject(any(), any(), any(), any()) } coAnswers { result.await() }
        coEvery { workflow.run(any(), "/owned/new") } coAnswers { kotlinx.coroutines.awaitCancellation() }
        viewModel.workspace("/first"); runCurrent()
        viewModel.createProject("same", "requirements"); runCurrent()
        viewModel.workspace("/second"); viewModel.selectProject("other"); runCurrent()
        result.complete(ProjectPlanOutcome(ProjectPlan("new", "/owned/new", "same", purpose = "purpose",
            workspaceOwnership = "owned"), false)); runCurrent()
        org.junit.Assert.assertEquals("/second", viewModel.state.value.workspace)
        org.junit.Assert.assertEquals("other", viewModel.state.value.selectedProjectId)
        coVerify(exactly = 0) { workspaces.activateProjectWorkspace(any(), any(), any()) }
        org.junit.Assert.assertEquals("new", viewModel.state.value.createdProjectId)
        org.junit.Assert.assertTrue(viewModel.state.value.projects.any { it.id == "new" })
        coVerify(exactly = 0) { workflow.run(any(), "/owned/new") }
    }

    @Test fun aggregatedProjectOpenResolvesDuplicateIdsWithinTheActiveWorkspace() = runTest(dispatcher) {
        val actual = ProjectPlan("p", "/actual", "project", "requirements")
        val active = ProjectPlan("p", "/other", "duplicate", "requirements")
        val snapshots = MutableStateFlow(mapOf(
            "/actual" to ProjectTaskSnapshot(projects = listOf(actual)),
            "/other" to ProjectTaskSnapshot(projects = listOf(active)),
        ))
        every { repository.snapshots } returns snapshots
        coEvery { repository.load("/other") } returns snapshots.value.getValue("/other")
        viewModel = ProjectTaskViewModel(repository, sessions, runner, workflow, flows,
            javax.inject.Provider { workspaces })
        viewModel.workspace("/other"); runCurrent()
        var opened = false
        viewModel.openProject("p") { opened = true }; runCurrent()
        org.junit.Assert.assertTrue(opened)
        org.junit.Assert.assertEquals("/other", viewModel.state.value.workspace)
        org.junit.Assert.assertEquals("p", viewModel.state.value.selectedProjectId)
        coVerify(exactly = 1) { workspaces.activateProjectWorkspace("/other", "/other", any()) }
    }

    @Test fun explicitContinuationUsesTheLegacySourceAndSelectsOnlyTheNewOwnedProject() = runTest(dispatcher) {
        val original = ProjectPlan("legacy", "/legacy", "same title", "requirements")
        val snapshots = MutableStateFlow(mapOf("/legacy" to ProjectTaskSnapshot(projects = listOf(original))))
        every { repository.snapshots } returns snapshots
        coEvery { repository.continueInOwnedWorkspace("legacy", "/legacy", any()) } answers {
            ProjectPlanOutcome(ProjectPlan(thirdArg(), "/continued", "same title", "requirements",
                workspaceOwnership = "owned", continuationSourceProjectId = "legacy"), false)
        }
        coEvery { workflow.run(any(), "/continued") } coAnswers { kotlinx.coroutines.awaitCancellation() }
        viewModel = ProjectTaskViewModel(repository, sessions, runner, workflow, flows,
            javax.inject.Provider { workspaces })
        viewModel.workspace("/other"); runCurrent()
        var opened: String? = null
        viewModel.continueInOwnedWorkspace(original) { workspace, projectId ->
            org.junit.Assert.assertEquals("/continued", workspace)
            org.junit.Assert.assertTrue(viewModel.state.value.creating)
            org.junit.Assert.assertTrue(viewModel.state.value.busy)
            org.junit.Assert.assertEquals(projectId, viewModel.state.value.createdProjectId)
            org.junit.Assert.assertEquals(projectId, viewModel.state.value.selectedProjectId)
            opened = projectId
        }; runCurrent()
        org.junit.Assert.assertNotNull(opened)
        coVerify(exactly = 1) { workflow.run(any(), "/continued") }
        org.junit.Assert.assertTrue(opened != original.id)
        org.junit.Assert.assertEquals(opened, viewModel.state.value.selectedProjectId)
        org.junit.Assert.assertEquals("/continued", viewModel.state.value.workspace)
        org.junit.Assert.assertEquals(original, snapshots.value.getValue("/legacy").projects.single())
        coVerify(exactly = 1) { repository.continueInOwnedWorkspace("legacy", "/legacy", any()) }
        coVerify(exactly = 0) { repository.createOwnedProject(any(), any(), any(), any()) }
    }

    @Test fun runningOrPlanningLegacyProjectRejectsExplicitContinuation() = runTest(dispatcher) {
        val original = ProjectPlan("legacy", "/legacy", "legacy", "requirements")
        val runningSnapshot = ProjectTaskSnapshot(projects = listOf(original),
            tasks = listOf(projectTask.copy(projectId = "legacy", workspace = "/legacy")))
        every { repository.snapshots } returns MutableStateFlow(mapOf("/legacy" to runningSnapshot))
        coEvery { repository.load("/legacy") } returns runningSnapshot
        coEvery { workflow.run("legacy", "/legacy") } coAnswers { kotlinx.coroutines.awaitCancellation() }
        coEvery {
            repository.appendRequirements("legacy", any(), "/legacy")
        } coAnswers { kotlinx.coroutines.awaitCancellation() }
        viewModel = ProjectTaskViewModel(repository, sessions, runner, workflow, flows,
            javax.inject.Provider { workspaces })
        viewModel.workspace("/legacy"); runCurrent()
        viewModel.startProject("legacy"); runCurrent()
        org.junit.Assert.assertTrue("legacy" in viewModel.state.value.activeProjectIds)
        viewModel.continueInOwnedWorkspace("legacy") { _, _ -> error("must not navigate") }; runCurrent()
        coVerify(exactly = 0) { repository.continueInOwnedWorkspace(any(), any(), any()) }
        viewModel.stopProject("legacy"); runCurrent()
        viewModel.appendRequirements("legacy", "more", "request"); runCurrent()
        viewModel.continueInOwnedWorkspace("legacy") { _, _ -> error("must not navigate") }; runCurrent()
        org.junit.Assert.assertFalse(viewModel.canContinueInOwnedWorkspace(original))
        coVerify(exactly = 0) { repository.continueInOwnedWorkspace(any(), any(), any()) }
        androidx.lifecycle.ViewModelStore().also { it.put("planning", viewModel) }.clear(); runCurrent()
    }

    @Test fun addingASubtaskPassesTheChosenParentToThePlanner() = runTest(dispatcher) {
        coEvery { repository.addTaskByDescription("p", "subtask", "/first", "parent") } answers {
            ProjectPlanOutcome(ProjectPlan(id = "p", workspace = "/first", title = "p", requirements = "r"),
                ruleFallback = false)
        }
        coEvery { workflow.run("p", "/first") } coAnswers { kotlinx.coroutines.awaitCancellation() }
        viewModel.workspace("/first"); runCurrent()
        viewModel.addTaskByDescription("p", "subtask", parentId = "parent"); runCurrent()
        coVerify(exactly = 1) { repository.addTaskByDescription("p", "subtask", "/first", "parent") }
        org.junit.Assert.assertTrue("p" in viewModel.state.value.activeProjectIds)
        org.junit.Assert.assertTrue(viewModel.state.value.ruleFallbackProjectIds.isEmpty())
        viewModel.stopProject("p"); runCurrent()
    }

    @Test fun continuingDeeperParentsKeepsTheirIdsAndSubmittingWorkspace() = runTest(dispatcher) {
        coEvery { repository.addTaskByDescription("p", any(), "/first", any()) } answers {
            ProjectPlanOutcome(ProjectPlan(id = "p", workspace = "/first", title = "p", requirements = "r"),
                ruleFallback = false)
        }
        coEvery { workflow.run("p", "/first") } coAnswers { kotlinx.coroutines.awaitCancellation() }
        viewModel.workspace("/first"); runCurrent()
        for (parent in listOf("level-3", "level-4", "level-8")) {
            viewModel.addTaskByDescription("p", "continue-$parent", parentId = parent)
            runCurrent()
            coVerify(exactly = 1) { repository.addTaskByDescription("p", "continue-$parent", "/first", parent) }
        }
        viewModel.stopProject("p"); runCurrent()
    }

    private val projectTask = com.aharou.feature.agent.domain.task.ProjectTask(
        id = "t",
        workspace = "/first",
        title = "t",
        requirement = "t",
        projectId = "p"
    )

    @Test fun workArrivingWhileTheFlowRunsGetsOneMorePassWhenItEnds() = runTest(dispatcher) {
        var finish = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { workflow.run("p", "/first") } coAnswers { finish.await() }
        coEvery { repository.load("/first") } returns ProjectTaskSnapshot(tasks = listOf(projectTask.copy(version = 1)),
            projects = listOf(ProjectPlan(id = "p", workspace = "/first", title = "p", requirements = "r")))
        viewModel.workspace("/first"); runCurrent()
        viewModel.startProject("p"); runCurrent()
        viewModel.supplement(projectTask, "late"); runCurrent()
        coVerify(exactly = 1) { workflow.run("p", "/first") }
        val first = finish
        finish = kotlinx.coroutines.CompletableDeferred()
        first.complete(Unit); runCurrent()
        coVerify(exactly = 2) { workflow.run("p", "/first") }
        org.junit.Assert.assertTrue("p" in viewModel.state.value.activeProjectIds)
        viewModel.stopProject("p"); runCurrent()
    }

    @Test fun aSingleTaskRunDoesNotQueueTheWholeProjectFlow() = runTest(dispatcher) {
        coEvery { workflow.run("p", "/first", "t") } coAnswers { kotlinx.coroutines.awaitCancellation() }
        viewModel.workspace("/first"); runCurrent()
        viewModel.runProjectTask(projectTask); runCurrent()
        viewModel.supplement(projectTask, "note"); runCurrent()
        coVerify(exactly = 1) { repository.supplement("t", "note", "/first") }
        coVerify(exactly = 0) { workflow.run("p", "/first", null) }
        org.junit.Assert.assertTrue(viewModel.state.value.activeProjectIds.isEmpty())
        viewModel.cancelExecution("t"); runCurrent()
    }

    @Test fun aManualStartDuringASingleTaskRunStillQueuesTheProjectFlow() = runTest(dispatcher) {
        coEvery { workflow.run("p", "/first", "t") } coAnswers { kotlinx.coroutines.awaitCancellation() }
        coEvery { workflow.run("p", "/first") } coAnswers { kotlinx.coroutines.awaitCancellation() }
        viewModel.workspace("/first"); runCurrent()
        viewModel.runProjectTask(projectTask); runCurrent()
        viewModel.startProject("p"); runCurrent()
        coVerify(exactly = 1) { workflow.run("p", "/first", null) }
        org.junit.Assert.assertTrue("p" in viewModel.state.value.activeProjectIds)
        viewModel.stopProject("p"); viewModel.cancelExecution("t"); runCurrent()
    }

    @Test fun theExtraPassAfterAFlowIsSkippedWhileASingleTaskRuns() = runTest(dispatcher) {
        val finish = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { workflow.run("p", "/first") } coAnswers { finish.await() }
        coEvery { workflow.run("p", "/first", "t") } coAnswers { kotlinx.coroutines.awaitCancellation() }
        viewModel.workspace("/first"); runCurrent()
        viewModel.startProject("p"); runCurrent()
        viewModel.supplement(projectTask, "late"); runCurrent()
        // The pending check after the flow is held open so a single-task run can start inside that window.
        val pending = kotlinx.coroutines.CompletableDeferred<ProjectTaskSnapshot>()
        coEvery { repository.load("/first") } coAnswers { pending.await() }
        finish.complete(Unit); runCurrent()
        viewModel.runProjectTask(projectTask); runCurrent()
        org.junit.Assert.assertTrue("t" in viewModel.state.value.activeTaskIds)
        pending.complete(ProjectTaskSnapshot(tasks = listOf(projectTask.copy(version = 1)),
            projects = listOf(ProjectPlan(id = "p", workspace = "/first", title = "p",
                requirements = "r")))); runCurrent()
        coVerify(exactly = 1) { workflow.run("p", "/first", null) }
        org.junit.Assert.assertTrue(viewModel.state.value.activeProjectIds.isEmpty())
        viewModel.cancelExecution("t"); runCurrent()
    }

    @Test fun aSupplementIsSavedThenContinuesAnIdleProjectButNotARunningOne() = runTest(dispatcher) {
        val finish = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { workflow.run("p", "/first") } coAnswers { finish.await() }
        val task = com.aharou.feature.agent.domain.task.ProjectTask(id = "t", workspace = "/first", title = "t",
            requirement = "t", projectId = "p")
        viewModel.workspace("/first"); runCurrent()
        viewModel.supplement(task, "also offline"); runCurrent()
        coVerify(exactly = 1) { repository.supplement("t", "also offline", "/first") }
        org.junit.Assert.assertTrue("p" in viewModel.state.value.activeProjectIds)
        viewModel.supplement(task, "and dark mode"); runCurrent()
        coVerify(exactly = 1) { repository.supplement("t", "and dark mode", "/first") }
        coVerify(exactly = 1) { workflow.run("p", "/first") }
        viewModel.stopProject("p"); runCurrent()
    }

    @Test fun runningOneProjectTaskUsesTheProjectFlowForThatTaskOnly() = runTest(dispatcher) {
        val finish = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { workflow.run("p", "/first", "t") } coAnswers { finish.await() }
        val task = com.aharou.feature.agent.domain.task.ProjectTask(id = "t", workspace = "/first", title = "t",
            requirement = "t", projectId = "p")
        viewModel.workspace("/first"); runCurrent()
        viewModel.runProjectTask(task); viewModel.runProjectTask(task); runCurrent()
        org.junit.Assert.assertTrue("t" in viewModel.state.value.activeTaskIds)
        coVerify(exactly = 1) { workflow.run("p", "/first", "t") }
        viewModel.cancelExecution("t"); runCurrent()
        org.junit.Assert.assertTrue(viewModel.state.value.activeTaskIds.isEmpty())
    }

    @Test fun queuedRequirementsKeepTheSubmittingWorkspace() = runTest(dispatcher) {
        viewModel.workspace("/first")
        runCurrent()
        viewModel.appendRequirements("project", "next", "request")
        viewModel.workspace("/second")
        runCurrent()
        coVerify(exactly = 1) { repository.appendRequirements("project", "next", "/first") }
        coVerify(exactly = 0) { repository.appendRequirements(any(), any(), "/second") }
    }
    @Test fun stoppingWhileSupplementIsPlanningRejectsItsLateContinuation() = runTest(dispatcher) {
        val saved = kotlinx.coroutines.CompletableDeferred<Boolean>()
        coEvery { workflow.run("p", "/first") } coAnswers { kotlinx.coroutines.awaitCancellation() }
        coEvery { repository.supplement("t", "late", "/first") } coAnswers { saved.await() }
        viewModel.workspace("/first"); runCurrent()
        viewModel.startProject("p"); runCurrent()
        viewModel.supplement(projectTask, "late"); runCurrent()
        viewModel.stopProject("p"); runCurrent()
        saved.complete(false); runCurrent()
        org.junit.Assert.assertTrue(flows.state.value.projects.isEmpty())
        coVerify(exactly = 1) { workflow.run("p", "/first") }
    }

    @Test fun clearingAndRecreatingTheViewModelKeepsSharedExecution() = runTest(dispatcher) {
        coEvery { workflow.run("p", "/first") } coAnswers { kotlinx.coroutines.awaitCancellation() }
        val store = androidx.lifecycle.ViewModelStore()
        store.put("project", viewModel)
        viewModel.workspace("/first"); runCurrent()
        viewModel.startProject("p"); runCurrent()
        store.clear(); runCurrent()
        org.junit.Assert.assertEquals(1, flows.state.value.projects.size)
        viewModel = ProjectTaskViewModel(repository, sessions, runner, workflow, flows,
            javax.inject.Provider { workspaces })
        viewModel.workspace("/first"); runCurrent()
        org.junit.Assert.assertEquals(setOf("p"), viewModel.state.value.activeProjectIds)
        coVerify(exactly = 1) { workflow.run("p", "/first") }
        viewModel.stopProject("p"); runCurrent()
        org.junit.Assert.assertTrue(flows.state.value.projects.isEmpty())
    }

    private fun rootSession(id: String, workspace: String = "/first", updated: Long = 1) =
        com.aharou.feature.agent.data.local.entity.ChatSessionEntity(id, id, 1, updated, workspacePath = workspace)

    @Test fun concurrentProjectBindingsCreateAndLinkExactlyOneRoot() = runTest(dispatcher) {
        var snapshot = ProjectTaskSnapshot(projects = listOf(ProjectPlan("p", "/first", "p", "requirements")))
        coEvery { repository.load("/first") } coAnswers { snapshot }
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val root = rootSession("root")
        coEvery { runner.createSessionEntity("/first") } coAnswers { gate.await(); root }
        coEvery { sessions.upsertSession(root) } returns Unit
        coEvery { sessions.getSessionById("root") } returns root
        coEvery { repository.linkProjectExecution("p", "/first", "root") } coAnswers {
            snapshot = snapshot.copy(projects = snapshot.projects.map { it.copy(flowSessionIds = listOf("root")) })
        }
        val first = async { viewModel.ensureProjectSession("p", "/first") }
        val second = async { viewModel.ensureProjectSession("p", "/first") }
        runCurrent(); gate.complete(Unit)
        org.junit.Assert.assertEquals("root", first.await())
        org.junit.Assert.assertEquals("root", second.await())
        coVerify(exactly = 1) { runner.createSessionEntity("/first"); sessions.upsertSession(root); repository
            .linkProjectExecution("p", "/first", "root") }
    }

    @Test fun projectBindingReusesNewestExistingRootAndRejectsChildOrOtherWorkspace() = runTest(dispatcher) {
        val ids = listOf("old", "latest", "child", "foreign", "deleted")
        coEvery {
            repository.load("/first")
        } returns ProjectTaskSnapshot(projects = listOf(ProjectPlan("p", "/first", "p", "r", flowSessionIds = ids)))
        coEvery { sessions.getSessionById("old") } returns rootSession("old")
        coEvery { sessions.getSessionById("latest") } returns rootSession("latest", updated = 2)
        coEvery {
            sessions.getSessionById("child")
        } returns rootSession("child", updated = 99).copy(parentId = "latest")
        coEvery { sessions.getSessionById("foreign") } returns rootSession("foreign", "/second", 100)
        coEvery { sessions.getSessionById("deleted") } returns null
        org.junit.Assert.assertEquals("latest", viewModel.ensureProjectSession("p", "/first"))
        coVerify(exactly = 0) { runner.createSessionEntity(any()); repository.linkProjectExecution(any(), any(),
            any()) }
    }

    @Test fun bindingKeepsItsWorkspaceWhileTheUiSwitches() = runTest(dispatcher) {
        coEvery { repository.load("/first") } returns ProjectTaskSnapshot(projects = listOf(ProjectPlan("p", "/first",
            "p", "r")))
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val root = rootSession("root")
        coEvery { runner.createSessionEntity("/first") } coAnswers { gate.await(); root }
        coEvery { sessions.upsertSession(root) } returns Unit
        coEvery { repository.linkProjectExecution("p", "/first", "root") } returns Unit
        viewModel.workspace("/first"); runCurrent()
        val binding = async { viewModel.ensureProjectSession("p", "/first") }; runCurrent()
        viewModel.workspace("/second"); runCurrent(); gate.complete(Unit)
        org.junit.Assert.assertEquals("root", binding.await())
        org.junit.Assert.assertEquals("/second", viewModel.state.value.workspace)
        coVerify(exactly = 0) { repository.linkProjectExecution(any(), "/second", any()) }
    }

    @Test fun failedProjectLinkDoesNotExposeOrRecreateTheUnboundSession() = runTest(dispatcher) {
        coEvery { repository.load("/first") } returns ProjectTaskSnapshot(projects = listOf(ProjectPlan("p", "/first",
            "p", "r")))
        val root = rootSession("root")
        coEvery { runner.createSessionEntity("/first") } returns root
        coEvery { sessions.upsertSession(root) } returns Unit
        coEvery { sessions.getSessionById("root") } returns root
        coEvery { repository.linkProjectExecution("p", "/first", "root") } throws IllegalStateException("WRITE_FAILED")
        val failure = try { viewModel.ensureProjectSession("p",
            "/first"); null } catch (error: IllegalStateException) { error }
        org.junit.Assert.assertEquals("WRITE_FAILED", failure?.message)
        coEvery { repository.linkProjectExecution("p", "/first", "root") } returns Unit
        org.junit.Assert.assertEquals("root", viewModel.ensureProjectSession("p", "/first"))
        coVerify(exactly = 1) { runner.createSessionEntity("/first"); sessions.upsertSession(root) }
    }


    @Test fun concurrentBranchSessionsAreIdempotentAndNeverLinkTheProjectRoot() = runTest(dispatcher) {
        val branch = com.aharou.feature.agent.domain.task.ProjectTask(id = "b", workspace = "/first", projectId = "p",
            title = "branch", requirement = "", isRequirementBranch = true)
        var snapshot =
            ProjectTaskSnapshot(
                tasks = listOf(branch),
                projects = listOf(ProjectPlan("p", "/first", "p", "r"))
            )
        coEvery { repository.load("/first") } coAnswers { snapshot }
        val root = rootSession("discussion")
        coEvery { runner.createSessionEntity("/first") } returns root
        coEvery { sessions.upsertSession(root) } returns Unit
        coEvery { sessions.getSessionById(root.id) } returns root
        coEvery { repository.transact("/first", any()) } coAnswers {
            val changes = secondArg<(ProjectTaskSnapshot) -> List<com.aharou.feature.agent.domain.task
                .ProjectTaskChange>>()(snapshot)
            changes.forEach { c ->
                snapshot = snapshot.copy(
                    tasks = snapshot.tasks.map {
                        if (it.id == c.task.id) c.task else it
                    }
                )
            }
            changes.map { it.task }
        }
        val first = async { viewModel.ensureBranchSession("b", "/first") }
        val second = async { viewModel.ensureBranchSession("b", "/first") }
        org.junit.Assert.assertEquals("discussion", first.await())
        org.junit.Assert.assertEquals("discussion", second.await())
        org.junit.Assert.assertEquals(listOf("discussion"), snapshot.tasks.single().sessionIds)
        org.junit.Assert.assertTrue(snapshot.projects.single().flowSessionIds.isEmpty())
        coVerify(exactly = 1) { runner.createSessionEntity("/first"); sessions.upsertSession(root) }
        coVerify(exactly = 0) { repository.linkProjectExecution(any(), any(), any()) }
    }

    @Test fun duplicateBranchCreationAndLateWorkspaceCompletionCannotStealSelection() = runTest(dispatcher) {
        viewModel.workspace("/first"); runCurrent()
        viewModel.selectProject("p")
        val gate = kotlinx.coroutines.CompletableDeferred<com.aharou.feature.agent.domain.task.ProjectTask>()
        coEvery { repository.createRequirementBranch("p", "Branch", "/first", null) } coAnswers { gate.await() }
        var callbacks = 0
        viewModel.createRequirementBranch("p", "Branch") { callbacks++ }
        viewModel.createRequirementBranch("p", "Branch") { callbacks++ }
        runCurrent()
        viewModel.workspace("/other"); runCurrent()
        gate.complete(com.aharou.feature.agent.domain.task.ProjectTask(id = "b", workspace = "/first", projectId = "p",
            title = "Branch", requirement = "", isRequirementBranch = true))
        runCurrent()
        org.junit.Assert.assertEquals(0, callbacks)
        org.junit.Assert.assertNull(viewModel.state.value.selectedId)
        coVerify(exactly = 1) { repository.createRequirementBranch("p", "Branch", "/first", null) }
    }


    @Test fun explicitEmptyBranchStartPlansItsTitleOnceThenUsesTheExistingFlow() = runTest(dispatcher) {
        val project = ProjectPlan("p", "/first", "p", "r")
        val branch = projectTask.copy(
            id = "b",
            projectId = "p",
            title = "Build feature",
            requirement = "",
            isRequirementBranch = true
        )
        var snapshot = ProjectTaskSnapshot(projects = listOf(project), tasks = listOf(branch))
        val stores = repository.snapshots as MutableStateFlow<Map<String, ProjectTaskSnapshot>>
        stores.value = mapOf("/first" to snapshot)
        coEvery { repository.load("/first") } coAnswers { snapshot }
        coEvery { repository.appendBranchRequirements("b", "Build feature", "/first") } coAnswers {
            snapshot = snapshot.copy(tasks = listOf(branch, projectTask.copy(projectId = "p", parentId = "b")))
            stores.value = mapOf("/first" to snapshot)
            ProjectPlanOutcome(project, false)
        }
        coEvery { workflow.run("p", "/first") } returns Unit
        viewModel.workspace("/first"); runCurrent(); viewModel.select("b")
        viewModel.startRequirementBranch("p", "b"); viewModel.startRequirementBranch("p", "b"); runCurrent()
        coVerify(exactly = 1) { repository.appendBranchRequirements("b", "Build feature", "/first") }
        coVerify(exactly = 1) { workflow.run("p", "/first") }
        viewModel.startRequirementBranch("p", "b"); runCurrent()
        coVerify(exactly = 1) { repository.appendBranchRequirements(any(), any(), any()) }
        coVerify(exactly = 2) { workflow.run("p", "/first") }
    }

    @Test fun dependencyRejectedDeletionLeavesRunningFlowAndSelectionUntouched() = runTest(dispatcher) {
        val project = ProjectPlan("p", "/first", "p", "r")
        val branch = projectTask.copy(id = "b", requirement = "", isRequirementBranch = true)
        val child = projectTask.copy(parentId = "b")
        val snapshot = ProjectTaskSnapshot(projects = listOf(project), tasks = listOf(branch, child))
        (repository.snapshots as MutableStateFlow<Map<String, ProjectTaskSnapshot>>).value = mapOf("/first" to snapshot)
        coEvery { repository.load("/first") } returns snapshot
        coEvery {
            repository.deleteRequirementBranch("p", "b", "/first")
        } throws IllegalStateException("BRANCH_EXTERNAL_DEPENDENCY")
        var stopped = false
        coEvery { workflow.run("p", "/first") } coAnswers {
            try { kotlinx.coroutines.awaitCancellation() } finally { stopped = true }
        }
        viewModel.workspace("/first"); runCurrent(); viewModel.select("b")
        viewModel.startProject("p"); runCurrent()
        viewModel.deleteRequirementBranch("p", "b"); runCurrent()
        org.junit.Assert.assertFalse(stopped)
        org.junit.Assert.assertEquals("b", viewModel.state.value.selectedId)
        org.junit.Assert.assertEquals("BRANCH_EXTERNAL_DEPENDENCY", viewModel.state.value.error)
        org.junit.Assert.assertTrue(flows.state.value.projects.any { it.projectId == "p" })
    }

    @Test fun branchDeletionWaitsForFlowAndRetainsConversationHistory() = runTest(dispatcher) {
        val project = ProjectPlan("p", "/first", "p", "r")
        val branch = projectTask.copy(id = "b", projectId = "p", requirement = "text", isRequirementBranch = true)
        val child = projectTask.copy(projectId = "p", parentId = "b")
        val snapshot = ProjectTaskSnapshot(projects = listOf(project), tasks = listOf(branch, child))
        (repository.snapshots as MutableStateFlow<Map<String, ProjectTaskSnapshot>>).value = mapOf("/first" to snapshot)
        coEvery { repository.load("/first") } returns snapshot
        coEvery { repository.deleteRequirementBranch("p", "b", "/first") } returns true
        val finish = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { workflow.run("p", "/first") } coAnswers {
            try { kotlinx.coroutines.awaitCancellation() } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { finish.await() }
            }
        }
        viewModel.workspace("/first"); runCurrent(); viewModel.selectProject("p"); viewModel.select("b")
        viewModel.startProject("p"); runCurrent()
        viewModel.deleteRequirementBranch("p", "b"); runCurrent()
        coVerify(exactly = 1) { repository.deleteRequirementBranch("p", "b", "/first") }
        finish.complete(Unit); runCurrent()
        coVerify(exactly = 1) { repository.deleteRequirementBranch("p", "b", "/first") }
        org.junit.Assert.assertNull(viewModel.state.value.selectedId)
        coVerify(exactly = 0) { sessions.deleteSession(any()) }
    }

    @Test fun requirementBranchCountsExcludeOnlyContainersAndSessionsStaySeparateAcrossWorkspaces() = runTest(
        dispatcher
    ) {
        fun branch(id: String, workspace: String, project: String) =
            com.aharou.feature.agent.domain.task.ProjectTask(id = id, workspace = workspace, projectId = project,
                title = id, requirement = "", isRequirementBranch = true)
        val first = branch("b1", "/first", "p1")
        val second = branch("b2", "/first", "p1")
        val foreign = branch("b1", "/second", "p1")
        val children = (1..5).map { com.aharou.feature.agent.domain.task.ProjectTask(id = "c$it", workspace = "/first",
            projectId = "p1", title = "c$it", requirement = "work", parentId = first.id) }
        val stores = repository.snapshots as MutableStateFlow<Map<String, ProjectTaskSnapshot>>
        stores.value = mapOf(
            "/first" to ProjectTaskSnapshot(tasks = listOf(first, second) + children,
                projects = listOf(ProjectPlan("p1", "/first", "p", "r"))),
            "/second" to ProjectTaskSnapshot(tasks = listOf(foreign) + children.take(2).map {
                it.copy(workspace = "/second", parentId = foreign.id)
            }, projects = listOf(ProjectPlan("p1", "/second", "p", "r"))))
        coEvery { repository.load(any()) } coAnswers { stores.value.getValue(firstArg()) }
        var count = 0
        val entities = mutableMapOf<String, com.aharou.feature.agent.data.local.entity.ChatSessionEntity>()
        coEvery { runner.createSessionEntity(any()) } coAnswers {
            rootSession("discussion-${++count}", firstArg()).also { entities[it.id] = it }
        }
        coEvery { sessions.upsertSession(any()) } returns Unit
        coEvery { sessions.getSessionById(any()) } coAnswers { entities[firstArg<String>()] }
        coEvery { repository.transact(any(), any()) } coAnswers {
            val workspace = firstArg<String>()
            val snapshot = stores.value.getValue(workspace)
            val changes = secondArg<(ProjectTaskSnapshot) -> List<com.aharou.feature.agent.domain.task
                .ProjectTaskChange>>()(snapshot)
            stores.value = stores.value + (workspace to snapshot.copy(tasks = snapshot.tasks.map { task ->
                changes.firstOrNull { it.task.id == task.id }?.task ?: task
            }))
            changes.map { it.task }
        }
        viewModel.workspace("/first"); runCurrent()
        org.junit.Assert.assertEquals(5, viewModel.state.value.projectTaskCounts[("/first" to "p1")])
        org.junit.Assert.assertEquals(2, viewModel.state.value.projectTaskCounts[("/second" to "p1")])
        org.junit.Assert.assertEquals(2, viewModel.state.value.projectTaskCounts.size)
        val one = viewModel.ensureBranchSession("b1", "/first")
        val two = viewModel.ensureBranchSession("b2", "/first")
        val otherWorkspace = viewModel.ensureBranchSession("b1", "/second")
        org.junit.Assert.assertEquals(3, setOf(one, two, otherWorkspace).size)
        org.junit.Assert.assertEquals(one, viewModel.ensureBranchSession("b1", "/first"))
        org.junit.Assert.assertEquals("/second", entities.getValue(otherWorkspace).workspacePath)
        org.junit.Assert.assertTrue(stores.value.values.flatMap { it.projects }.all { it.flowSessionIds.isEmpty() })
    }
}
