package com.aharou.feature.agent.domain.schedule

import android.app.Application
import android.content.Intent
import com.aharou.feature.agent.data.local.dao.ScheduledTaskDao
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.data.local.entity.ScheduledTaskEntity
import com.aharou.feature.agent.domain.runner.AgentTurnRequest
import com.aharou.feature.agent.domain.runner.AgentTurnRunner
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.workflow.AgentEvent
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

private const val EXTRA_EXPECTED_RUN_COUNT = "expected_run_count"

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class ScheduledTaskExecutionServiceTest {
    @Test fun targetedSessionWorkspaceOverridesIntentWorkspace() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val service = Robolectric.buildService(ScheduledTaskExecutionService::class.java).get()
        val runner = mockk<AgentTurnRunner>()
        val sessions = mockk<SessionUseCase>()
        val dao = mockk<ScheduledTaskDao>()
        val request = slot<AgentTurnRequest>()
        coEvery { dao.getById("task") } returns scheduledTask(
            "task", "latest task prompt", "/workspace-b", "session-a",
            enabled = false, scheduleType = ScheduledTaskEntity.TYPE_ONCE,
        )
        coEvery { sessions.getSessionById("session-a") } returns ChatSessionEntity(
            "session-a", "session A", 1, 2, workspacePath = "/workspace-a",
            providerId = "provider", model = "model",
        )
        every { runner.run(capture(request)) } returns flowOf(AgentEvent.Completed)
        coEvery { dao.recordOutcome(any(), any(), any()) } returns Unit
        service.agentTurnRunner = runner
        service.sessionUseCase = sessions
        service.scheduledTaskDao = dao
        try {
            service.onStartCommand(Intent().apply {
                putExtra(ScheduledTaskExecutionService.EXTRA_TASK_ID, "task")
                putExtra(EXTRA_EXPECTED_RUN_COUNT, 1)
            }, 0, 1)

            coVerify(exactly = 1) { sessions.getSessionById("session-a") }
            verify(exactly = 1) { runner.run(any()) }
            assertEquals("/workspace-a", request.captured.projectRoot)
            assertEquals("latest task prompt", request.captured.text)
        } finally {
            service.onDestroy()
            Dispatchers.resetMain()
        }
    }

    @Test fun frozenRequestRouteDoesNotFollowEditedTask() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val service = Robolectric.buildService(ScheduledTaskExecutionService::class.java).get()
        val runner = mockk<AgentTurnRunner>()
        val sessions = mockk<SessionUseCase>()
        val dao = mockk<ScheduledTaskDao>()
        val request = slot<AgentTurnRequest>()
        coEvery { dao.getById("task") } returns scheduledTask(
            "task", "edited prompt", "/workspace-b", "session-b",
        )
        coEvery { sessions.getSessionById("session-a") } returns ChatSessionEntity(
            "session-a", "session A", 1, 2, workspacePath = "/workspace-a",
            providerId = "provider", model = "model",
        )
        every { runner.run(capture(request)) } returns flowOf(AgentEvent.Completed)
        coEvery { dao.recordOutcome(any(), any(), any()) } returns Unit
        service.agentTurnRunner = runner
        service.sessionUseCase = sessions
        service.scheduledTaskDao = dao
        try {
            service.onStartCommand(Intent().apply {
                putExtra(ScheduledTaskExecutionService.EXTRA_TASK_ID, "task")
                putExtra(ScheduledTaskExecutionService.EXTRA_TASK_NAME, "old task")
                putExtra(ScheduledTaskExecutionService.EXTRA_RENDERED_PROMPT, "old rendered prompt")
                putExtra(EXTRA_EXPECTED_RUN_COUNT, 1)
                putExtra(ScheduledTaskExecutionService.EXTRA_REQUEST_SNAPSHOT, true)
                putExtra(ScheduledTaskExecutionService.EXTRA_TARGET_SESSION_ID, "session-a")
                putExtra(ScheduledTaskExecutionService.EXTRA_WORKSPACE_PATH, "/workspace-a")
            }, 0, 1)

            coVerify(exactly = 1) { sessions.getSessionById("session-a") }
            coVerify(exactly = 0) { sessions.getSessionById("session-b") }
            verify(exactly = 1) { runner.run(any()) }
            assertEquals("/workspace-a", request.captured.projectRoot)
            assertEquals("old rendered prompt", request.captured.text)
        } finally {
            service.onDestroy()
            Dispatchers.resetMain()
        }
    }

    @Test fun deletedTargetSessionNeverInvokesAgentTurnRunner() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val service = Robolectric.buildService(ScheduledTaskExecutionService::class.java).get()
        val runner = mockk<AgentTurnRunner>()
        val sessions = mockk<SessionUseCase>()
        val dao = mockk<ScheduledTaskDao>()
        val outcomes = mutableMapOf<String, String>()
        coEvery { dao.getById("deleted-task") } returns scheduledTask(
            "deleted-task", "must not run", "/workspace-a", targetSessionId = "deleted-session"
        )
        coEvery { sessions.getSessionById("deleted-session") } returns null
        coEvery { dao.recordOutcome(any(), any(), any()) } answers {
            outcomes[firstArg()] = secondArg()
        }
        service.agentTurnRunner = runner
        service.sessionUseCase = sessions
        service.scheduledTaskDao = dao
        try {
            service.onStartCommand(Intent().apply {
                putExtra(ScheduledTaskExecutionService.EXTRA_TASK_ID, "deleted-task")
                putExtra(EXTRA_EXPECTED_RUN_COUNT, 1)
                putExtra(ScheduledTaskExecutionService.EXTRA_REQUEST_SNAPSHOT, true)
                putExtra(ScheduledTaskExecutionService.EXTRA_TARGET_SESSION_ID, "deleted-session")
                putExtra(ScheduledTaskExecutionService.EXTRA_WORKSPACE_PATH, "/workspace-a")
            }, 0, 1)

            coVerify(exactly = 1) { sessions.getSessionById("deleted-session") }
            coVerify(exactly = 0) { runner.ensureSession(any()) }
            verify(exactly = 0) { runner.run(any()) }
            assertEquals(ScheduledTaskOutcome.FAILED, outcomes["deleted-task"])
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            service.onDestroy()
            Dispatchers.resetMain()
        }
    }

    @Test fun queuedIntentForDeletedTaskIsIgnored() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val service = Robolectric.buildService(ScheduledTaskExecutionService::class.java).get()
        val runner = mockk<AgentTurnRunner>()
        val sessions = mockk<SessionUseCase>()
        val dao = mockk<ScheduledTaskDao>()
        coEvery { dao.getById("deleted-task") } returns null
        coEvery { sessions.getSessionById("session-a") } returns ChatSessionEntity(
            "session-a", "session A", 1, 2, workspacePath = "/workspace-a",
            providerId = "provider", model = "model",
        )
        every { runner.run(any()) } returns flowOf(AgentEvent.Completed)
        coEvery { dao.recordOutcome(any(), any(), any()) } returns Unit
        service.agentTurnRunner = runner
        service.sessionUseCase = sessions
        service.scheduledTaskDao = dao
        try {
            service.onStartCommand(Intent().apply {
                putExtra(ScheduledTaskExecutionService.EXTRA_TASK_ID, "deleted-task")
                putExtra(EXTRA_EXPECTED_RUN_COUNT, 1)
            }, 0, 1)

            coVerify(exactly = 1) { dao.getById("deleted-task") }
            verify(exactly = 0) { runner.run(any()) }
            coVerify(exactly = 0) { sessions.getSessionById(any()) }
            coVerify(exactly = 0) { dao.recordOutcome(any(), any(), any()) }
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            service.onDestroy()
            Dispatchers.resetMain()
        }
    }

    @Test fun queuedIntentForDisabledTaskIsIgnored() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val service = Robolectric.buildService(ScheduledTaskExecutionService::class.java).get()
        val runner = mockk<AgentTurnRunner>()
        val sessions = mockk<SessionUseCase>()
        val dao = mockk<ScheduledTaskDao>()
        coEvery { dao.getById("disabled-task") } returns scheduledTask(
            "disabled-task", "stale queued prompt", targetSessionId = "session-a",
            enabled = false,
        )
        coEvery { sessions.getSessionById("session-a") } returns ChatSessionEntity(
            "session-a", "session A", 1, 2, workspacePath = "/workspace-a",
            providerId = "provider", model = "model",
        )
        every { runner.run(any()) } returns flowOf(AgentEvent.Completed)
        coEvery { dao.recordOutcome(any(), any(), any()) } returns Unit
        service.agentTurnRunner = runner
        service.sessionUseCase = sessions
        service.scheduledTaskDao = dao
        try {
            service.onStartCommand(Intent().apply {
                putExtra(ScheduledTaskExecutionService.EXTRA_TASK_ID, "disabled-task")
                putExtra(EXTRA_EXPECTED_RUN_COUNT, 1)
            }, 0, 1)

            coVerify(exactly = 1) { dao.getById("disabled-task") }
            verify(exactly = 0) { runner.run(any()) }
            coVerify(exactly = 0) { sessions.getSessionById(any()) }
            coVerify(exactly = 0) { dao.recordOutcome(any(), any(), any()) }
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            service.onDestroy()
            Dispatchers.resetMain()
        }
    }

    @Test fun queuedIntentForStaleRunCountIsIgnored() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val service = Robolectric.buildService(ScheduledTaskExecutionService::class.java).get()
        val runner = mockk<AgentTurnRunner>()
        val sessions = mockk<SessionUseCase>()
        val dao = mockk<ScheduledTaskDao>()
        coEvery { dao.getById("task") } returns scheduledTask(
            "task", "current prompt", targetSessionId = "session-a", runCount = 2, lastRunAt = 2L
        )
        coEvery { sessions.getSessionById("session-a") } returns ChatSessionEntity(
            "session-a", "session A", 1, 2, workspacePath = "/workspace-a",
            providerId = "provider", model = "model",
        )
        every { runner.run(any()) } returns flowOf(AgentEvent.Completed)
        coEvery { dao.recordOutcome(any(), any(), any()) } returns Unit
        service.agentTurnRunner = runner
        service.sessionUseCase = sessions
        service.scheduledTaskDao = dao
        try {
            service.onStartCommand(Intent().apply {
                putExtra(ScheduledTaskExecutionService.EXTRA_TASK_ID, "task")
                putExtra(EXTRA_EXPECTED_RUN_COUNT, 1)
            }, 0, 1)

            coVerify(exactly = 1) { dao.getById("task") }
            verify(exactly = 0) { runner.run(any()) }
            coVerify(exactly = 0) { sessions.getSessionById(any()) }
            coVerify(exactly = 0) { dao.recordOutcome(any(), any(), any()) }
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            service.onDestroy()
            Dispatchers.resetMain()
        }
    }

    @Test fun realServiceKeepsSecondRunAliveAndRecordsFailedEventAsFailure() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val service = Robolectric.buildService(ScheduledTaskExecutionService::class.java).get()
        val runner = mockk<AgentTurnRunner>()
        val sessions = mockk<SessionUseCase>()
        val dao = mockk<ScheduledTaskDao>()
        val outcomes = mutableMapOf<String, String>()
        coEvery { dao.getById("first") } returns scheduledTask(
            "first", "first", targetSessionId = "session-first"
        )
        coEvery { dao.getById("second") } returns scheduledTask(
            "second", "second", targetSessionId = "session-second"
        )
        coEvery { sessions.getSessionById(any()) } returns ChatSessionEntity(
            "session", "session", 1, 2, workspacePath = "/workspace",
            providerId = "provider", model = "model",
        )
        coEvery { dao.recordOutcome(any(), any(), any()) } answers {
            outcomes[firstArg()] = secondArg()
        }
        val finishFirst = CompletableDeferred<Unit>()
        val finishSecond = CompletableDeferred<Unit>()
        every { runner.run(match { it.text == "first" }) } returns flow {
            finishFirst.await()
            emit(AgentEvent.Completed)
        }
        every { runner.run(match { it.text == "second" }) } returns flow {
            finishSecond.await()
            emit(AgentEvent.Failed("expected failure"))
        }
        service.agentTurnRunner = runner
        service.sessionUseCase = sessions
        service.scheduledTaskDao = dao
        fun start(id: String, startId: Int) = service.onStartCommand(Intent().apply {
            putExtra(ScheduledTaskExecutionService.EXTRA_TASK_ID, id)
            putExtra(EXTRA_EXPECTED_RUN_COUNT, 1)
        }, 0, startId)
        try {
            start("first", 1)
            start("second", 2)
            finishFirst.complete(Unit)
            assertEquals(ScheduledTaskOutcome.COMPLETED, outcomes["first"])
            assertNull(outcomes["second"])
            assertFalse(shadowOf(service).isStoppedBySelf)
            finishSecond.complete(Unit)
            assertEquals(ScheduledTaskOutcome.FAILED, outcomes["second"])
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            service.onDestroy()
            Dispatchers.resetMain()
        }
    }

    @Test fun pendingRunnerRecoversOnceAndEnabledSnapshots() = runBlocking {
        val request = ScheduledRunRequest("once", "once", "frozen prompt", "session-a", "/workspace-a")
        val enabledRequest = request.copy(taskId = "enabled")
        val pending = listOf(
            scheduledTask("once", "edited prompt", "/workspace-b", "session-b", enabled = false,
                scheduleType = ScheduledTaskEntity.TYPE_ONCE)
                .copy(pendingRunPrompt = ScheduledRunSnapshot.encode(request)),
            scheduledTask("enabled", "edited prompt")
                .copy(pendingRunPrompt = ScheduledRunSnapshot.encode(enabledRequest)),
        )
        val dao = mockk<ScheduledTaskDao>(relaxed = true)
        coEvery { dao.pendingRuns() } returns pending
        coEvery { dao.clearPendingRun(any(), any(), any()) } returns 1
        val recovered = mutableListOf<ScheduledRunRequest>()

        ScheduledPendingRunner(dao) { recovered += it }.drain()

        assertEquals(setOf(request, enabledRequest), recovered.toSet())
        assertEquals(2, recovered.size)
        coVerify(exactly = 1) {
            dao.clearPendingRun("once", ScheduledRunSnapshot.encode(request), any())
        }
        coVerify(exactly = 1) {
            dao.clearPendingRun("enabled", ScheduledRunSnapshot.encode(enabledRequest), any())
        }
    }

    @Test fun pendingDrainSkipsRowsRejectedByAtomicClaim() = runBlocking {
        val requests = listOf("enabled", "disabled-interval", "disabled-daily", "once")
            .associateWith { id -> ScheduledRunRequest(id, id, "frozen prompt", "session-a", "/workspace-a") }
        val pending = requests.map { (id, request) ->
            scheduledTask(id, "edited prompt", scheduleType = if (id == "once") {
                ScheduledTaskEntity.TYPE_ONCE
            } else {
                ScheduledTaskEntity.TYPE_INTERVAL
            }, enabled = id == "enabled" || id == "once")
                .copy(pendingRunPrompt = ScheduledRunSnapshot.encode(request))
        }
        val dao = mockk<ScheduledTaskDao>(relaxed = true)
        coEvery { dao.pendingRuns() } returns pending
        coEvery { dao.clearPendingRun(any(), any(), any()) } answers {
            if (firstArg<String>() in setOf("enabled", "once")) 1 else 0
        }
        val recovered = mutableListOf<ScheduledRunRequest>()

        ScheduledPendingRunner(dao) { recovered += it }.drain()

        assertEquals(setOf(requests.getValue("enabled"), requests.getValue("once")), recovered.toSet())
        assertEquals(2, recovered.size)
        coVerify(exactly = 1) {
            dao.clearPendingRun("disabled-interval", any(), any())
        }
        coVerify(exactly = 1) {
            dao.clearPendingRun("disabled-daily", any(), any())
        }
    }

    @Test fun pendingDrainPreservesSnapshotWrittenAfterQuery() = runBlocking {
        val oldRequest = ScheduledRunRequest("task", "task", "old prompt", "session-a", "/workspace-a")
        val newRequest = oldRequest.copy(
            prompt = "new prompt", targetSessionId = "session-b", workspacePath = "/workspace-b",
        )
        val oldSnapshot = ScheduledRunSnapshot.encode(oldRequest)
        val newSnapshot = ScheduledRunSnapshot.encode(newRequest)
        val dao = mockk<ScheduledTaskDao>(relaxed = true)
        var currentSnapshot = oldSnapshot
        var firstQuery = true
        coEvery { dao.pendingRuns() } answers {
            if (firstQuery) {
                firstQuery = false
                currentSnapshot = newSnapshot
                listOf(scheduledTask("task", "edited prompt").copy(pendingRunPrompt = oldSnapshot))
            } else {
                listOf(scheduledTask("task", "edited prompt").copy(pendingRunPrompt = currentSnapshot))
            }
        }
        coEvery { dao.clearPendingRun("task", any(), any()) } answers {
            if (secondArg<String>() == currentSnapshot) {
                currentSnapshot = ""
                1
            } else {
                0
            }
        }
        val recovered = mutableListOf<ScheduledRunRequest>()
        val runner = ScheduledPendingRunner(dao) { recovered += it }

        runner.drain()
        assertTrue(recovered.isEmpty())
        coVerify(exactly = 1) { dao.clearPendingRun("task", oldSnapshot, any()) }

        runner.drain()
        assertEquals(listOf(newRequest), recovered)
        coVerify(exactly = 1) { dao.clearPendingRun("task", newSnapshot, any()) }
    }

    @Test fun cancelledTargetLookupNeverStartsExecutionService() = runBlocking {
        val dao = mockk<ScheduledTaskDao>(relaxed = true)
        val sessions = mockk<SessionUseCase>()
        val context = mockk<android.content.Context>(relaxed = true)
        val cancelled = CancellationException("target lookup cancelled")
        val task = scheduledTask(
            "task", "prompt", "/workspace-a", "session-a", runCount = 0, lastRunAt = null,
        )
        coEvery { dao.due(1L) } returns listOf(task)
        coEvery { dao.claim(any(), any(), any(), any()) } returns 1
        coEvery { sessions.getSessionById("session-a") } throws cancelled
        val dispatcher = ScheduledTaskDispatcher(
            dao = dao, eventBus = mockk(relaxed = true), deviceStateMonitor = mockk(relaxed = true),
            scheduler = mockk(relaxed = true), sessionUseCase = sessions, context = context,
        )

        try {
            dispatcher.dispatchDue(1L)
            fail("Cancellation must propagate from the target lookup")
        } catch (actual: CancellationException) {
            assertSame(cancelled, actual)
        }
        verify(exactly = 0) { context.startForegroundService(any()) }
        coVerify(exactly = 0) { dao.recordOutcome(any(), any(), any()) }
        coVerify(exactly = 0) { dao.markPendingRun(any(), any(), any()) }
    }

    private fun scheduledTask(
        id: String,
        prompt: String,
        workspacePath: String? = null,
        targetSessionId: String? = null,
        enabled: Boolean = true,
        scheduleType: String = ScheduledTaskEntity.TYPE_INTERVAL,
        runCount: Int = 1,
        lastRunAt: Long? = 1L,
    ) = ScheduledTaskEntity(
        id = id,
        name = id,
        prompt = prompt,
        targetSessionId = targetSessionId,
        workspacePath = workspacePath,
        intervalMinutes = 1,
        scheduleType = scheduleType,
        enabled = enabled,
        nextRunAt = 1L,
        lastRunAt = lastRunAt,
        runCount = runCount,
        createdAt = 1L,
        updatedAt = 1L,
    )
}
