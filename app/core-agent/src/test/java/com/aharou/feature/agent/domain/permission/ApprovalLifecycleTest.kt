package com.aharou.feature.agent.domain.permission

import com.aharou.feature.agent.domain.tool.PendingPermissionBatch
import com.aharou.feature.agent.domain.tool.PendingToolPermission
import com.aharou.feature.agent.domain.tool.ToolPermissionManager
import com.aharou.feature.agent.domain.tool.mode.PlanApprovalChoice
import com.aharou.feature.agent.domain.tool.mode.PlanApprovalManager
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalLifecycleTest {
    @Test
    fun manualModeChangeInvalidatesOnlyThatSessionsPendingPlan() = runTest {
        val plans = PlanApprovalManager()
        val before = plans.generation("a")
        val first = async(start = CoroutineStart.UNDISPATCHED) { plans.awaitApproval("plan", "a") }
        val second = async(start = CoroutineStart.UNDISPATCHED) { plans.awaitApproval("plan", "b") }
        val staleId = requireNotNull(plans.pendingApproval.value).id
        plans.withManualModeWrite("a") { }
        assertEquals(PlanApprovalChoice.REFINE, first.await())
        plans.resolve(staleId, PlanApprovalChoice.REFINE)
        assertFalse(second.isCompleted)
        assertFalse(plans.commitIfCurrent("a", before) { error("stale plan committed") })
        assertTrue(plans.commitIfCurrent("b", before) { true })
        val remaining = requireNotNull(plans.pendingApproval.value)
        assertEquals("b", remaining.sessionId)
        plans.resolve(remaining.id, PlanApprovalChoice.REFINE)
        assertEquals(PlanApprovalChoice.REFINE, second.await())
        assertNull(plans.pendingApproval.value)
    }

    @Test
    fun aPartialBatchDoesNotGrantOmittedOrForeignToolCalls() = runTest {
        val permissions = ToolPermissionManager()
        val items = listOf("one", "two").map { id ->
            PendingToolPermission(id, "writeFile", "write", "", "", "", sessionId = "a")
        }
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            permissions.awaitBatchApproval(PendingPermissionBatch("batch", "a", items))
        }
        assertEquals(setOf("a"), permissions.awaitingSessionIds.value)
        permissions.resolveBatch("batch", mapOf("one" to PermissionChoice.ONCE, "other" to PermissionChoice.ALWAYS))
        assertEquals(mapOf("one" to PermissionChoice.ONCE, "two" to PermissionChoice.REJECT), pending.await())
        assertNull(permissions.pendingBatchForSession("a"))
        assertTrue(permissions.awaitingSessionIds.value.isEmpty())
    }
}
