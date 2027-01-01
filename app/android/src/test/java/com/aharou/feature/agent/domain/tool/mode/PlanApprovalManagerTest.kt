package com.aharou.feature.agent.domain.tool.mode

import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlanApprovalManagerTest {
    private val dao = mockk<ChatSessionDao>()
    private val manager = PlanApprovalManager()
    private val session = ChatSessionEntity("s", "session", 0, 0, mode = "AUTO")

    @Test fun planExitPreservesDatabaseModeAndPriorWithoutUpsert() = runTest {
        val tool = PlanModeTool(dao)
        val context = com.aharou.feature.agent.domain.model.AgentContext(
            currentFile = null, selectedCode = null, projectRoot = "", language = null,
            sessionId = "s", mode = com.aharou.feature.agent.domain.model.AgentMode.PLAN
        )
        val args = mapOf("action" to kotlinx.serialization.json.JsonPrimitive("exit"),
            "reason" to kotlinx.serialization.json.JsonPrimitive("test"))
        for (prior in listOf<String?>("ALLOW", null, "invalid", "ALL")) {
            var stored = session.copy(mode = "PLAN", modeBeforePlan = prior)
            coEvery { dao.getById("s") } answers { stored }
            coEvery { dao.upsert(any()) } coAnswers { stored = firstArg() }
            assertTrue(
                tool.executeWithContext(
                    args,
                    context
                ) is com.aharou.feature.agent.domain.tool.ToolResult.Success
            )
            assertEquals("PLAN", stored.mode)
            assertEquals(prior, stored.modeBeforePlan)
        }
        coVerify(exactly = 0) { dao.upsert(any()) }
    }

    @Test fun enterPlanStoresThePersistedModeInsteadOfStaleContext() = runTest {
        val tool = PlanModeTool(dao)
        val context = com.aharou.feature.agent.domain.model.AgentContext(
            currentFile = null, selectedCode = null, projectRoot = "", language = null,
            sessionId = "s", mode = com.aharou.feature.agent.domain.model.AgentMode.BUILD
        )
        val args = mapOf("action" to kotlinx.serialization.json.JsonPrimitive("enter"),
            "reason" to kotlinx.serialization.json.JsonPrimitive("test"))
        var stored = session.copy(mode = "ALL", modeBeforePlan = null)
        coEvery { dao.getById("s") } answers { stored }
        coEvery { dao.updateMode("s", "PLAN") } coAnswers {
            stored = stored.copy(mode = "PLAN", modeBeforePlan = stored.mode)
            1
        }

        assertTrue(tool.executeWithContext(args, context) is com.aharou.feature.agent.domain.tool.ToolResult.Success)
        assertEquals("PLAN", stored.mode)
        assertEquals("ALL", stored.modeBeforePlan)
        coVerify(exactly = 1) { dao.updateMode("s", "PLAN") }
        coVerify(exactly = 0) { dao.upsert(any()) }
    }

    @Test fun refineDoesNotPersistAPlanRollback() = runTest {
        val decision = async { manager.awaitApproval("plan", "s") }
        runCurrent()

        manager.resolve(manager.pendingApproval.value!!.id, PlanApprovalChoice.REFINE)
        assertEquals(PlanApprovalChoice.REFINE, decision.await())
        assertNull(manager.pendingApproval.value)
        coVerify(exactly = 0) { dao.upsert(any()) }
    }

    @Test fun resolvedApprovalCannotOverwriteManualPlanAba() = runTest {
        var storedMode = "PLAN"
        var storedPrior: String? = "ALL"
        val generation = manager.generation("s")
        val decision = async { manager.awaitApproval("plan", "s") }
        runCurrent()

        manager.resolve(manager.pendingApproval.value!!.id, PlanApprovalChoice.APPROVE)
        assertEquals(PlanApprovalChoice.APPROVE, decision.await())
        assertNull(manager.pendingApproval.value)
        manager.withManualModeWrite("s") {
            storedMode = "BUILD"
            storedPrior = null
        }
        manager.withManualModeWrite("s") {
            storedMode = "PLAN"
            storedPrior = "ALL"
        }

        val saved = manager.commitIfCurrent("s", generation) {
            storedMode = storedPrior ?: "BUILD"
            storedPrior = null
            true
        }

        assertFalse(saved)
        assertEquals("PLAN", storedMode)
        assertEquals("ALL", storedPrior)
    }

    @Test fun manualModeWriteSerializesAfterApprovalCommit() = runTest {
        var storedMode = "PLAN"
        val generation = manager.generation("s")
        val commitEntered = CompletableDeferred<Unit>()
        val releaseCommit = CompletableDeferred<Unit>()
        val approvalCommit = async {
            manager.commitIfCurrent("s", generation) {
                commitEntered.complete(Unit)
                releaseCommit.await()
                storedMode = "ALL"
                true
            }
        }
        commitEntered.await()

        val manualWriteEntered = CompletableDeferred<Unit>()
        val manualWrite = async {
            manager.withManualModeWrite("s") {
                manualWriteEntered.complete(Unit)
                storedMode = "AUTO"
            }
        }
        runCurrent()
        assertFalse(manualWriteEntered.isCompleted)

        releaseCommit.complete(Unit)
        assertTrue(approvalCommit.await())
        manualWrite.await()
        assertTrue(manualWriteEntered.isCompleted)
        assertEquals("AUTO", storedMode)
        assertFalse(manager.commitIfCurrent("s", generation) {
            storedMode = "ALL"
            true
        })
    }

    @Test fun userModeChangeInvalidatesOnlyThatSessionsPendingApprovals() = runTest {
        val first = async { manager.awaitApproval("first", "s") }
        val second = async { manager.awaitApproval("second", "s") }
        val other = async { manager.awaitApproval("other", "other") }
        runCurrent()

        manager.invalidateSession("s")

        assertEquals(PlanApprovalChoice.REFINE, first.await())
        assertEquals(PlanApprovalChoice.REFINE, second.await())
        assertEquals("other", manager.pendingApproval.value?.sessionId)
        manager.resolve(manager.pendingApproval.value!!.id, PlanApprovalChoice.APPROVE)
        assertEquals(PlanApprovalChoice.APPROVE, other.await())
        assertNull(manager.pendingApproval.value)
    }

    @Test fun cancellationDoesNotPersistAPlanRollback() = runTest {
        val decision = async { manager.awaitApproval("plan", "s") }
        runCurrent()
        decision.cancel(CancellationException("cancel fixture"))
        decision.join()

        assertTrue(decision.isCancelled)
        assertNull(manager.pendingApproval.value)
        coVerify(exactly = 0) { dao.upsert(any()) }
    }

}
