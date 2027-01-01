package com.aharou.feature.agent.domain.model

import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class AgentModeTest {
    @Test
    fun onlyCurrentModesAreSelectable() {
        assertEquals(listOf("BUILD", "PLAN", "AUTO", "ALL"), AgentMode.entries.map { it.name })
        AgentMode.entries.forEach { assertSame(it, AgentMode.fromNameOrNull(it.name)) }
        assertNull(AgentMode.fromNameOrNull("ALLOW"))
    }

    @Test
    fun storedLegacyAllowMapsToAutoButUnknownValuesDoNot() {
        assertSame(AgentMode.AUTO, AgentMode.fromStored("ALLOW"))
        AgentMode.entries.forEach { assertSame(it, AgentMode.fromStored(it.name)) }
        for (invalid in listOf(null, "", "unknown", "allow", " AUTO ")) {
            assertNull(AgentMode.fromStored(invalid))
        }
    }

    @Test
    fun childModeIsLimitedByTheParentModeCeiling() {
        val children = listOf(AgentMode.ALL, AgentMode.AUTO, AgentMode.BUILD, AgentMode.PLAN)
        val expectedByParent = mapOf(
            AgentMode.ALL to listOf(AgentMode.ALL, AgentMode.AUTO, AgentMode.BUILD, AgentMode.PLAN),
            AgentMode.AUTO to listOf(AgentMode.AUTO, AgentMode.AUTO, AgentMode.BUILD, AgentMode.PLAN),
            AgentMode.BUILD to listOf(AgentMode.BUILD, AgentMode.BUILD, AgentMode.BUILD, AgentMode.PLAN),
            AgentMode.PLAN to listOf(AgentMode.PLAN, AgentMode.PLAN, AgentMode.PLAN, AgentMode.PLAN),
        )
        expectedByParent.forEach { (parent, expectedModes) ->
            children.forEachIndexed { index, child ->
                assertSame("child=$child, parent=$parent", expectedModes[index], child.limitedBy(parent))
            }
        }
    }

    @Test
    fun persistedLegacyModeAndPriorBecomeAutoAndWriteBackCanonically() {
        val session = ChatSessionEntity("s", "session", 0, 0, mode = "ALLOW", modeBeforePlan = "ALLOW").toDomain()
        assertSame(AgentMode.AUTO, session.mode)
        assertSame(AgentMode.AUTO, session.modeBeforePlan)
        val stored = ChatSessionEntity.fromDomain(session)
        assertEquals("AUTO", stored.mode)
        assertEquals("AUTO", stored.modeBeforePlan)
    }

    @Test
    fun persistedAllModeAndPriorRoundTrip() {
        val entity = ChatSessionEntity("s", "session", 0, 0, mode = "ALL")
        val session = entity.toDomain()
        assertSame(AgentMode.ALL, session.mode)
        assertEquals("ALL", ChatSessionEntity.fromDomain(session).mode)

        val plan = entity.copy(mode = "PLAN", modeBeforePlan = "ALL").toDomain()
        assertSame(AgentMode.PLAN, plan.mode)
        assertSame(AgentMode.ALL, plan.modeBeforePlan)
        val storedPlan = ChatSessionEntity.fromDomain(plan)
        assertEquals("PLAN", storedPlan.mode)
        assertEquals("ALL", storedPlan.modeBeforePlan)
    }

    @Test
    fun persistedUnknownModeStillFallsBackAndNullPriorStaysNull() {
        val entity = ChatSessionEntity("s", "session", 0, 0, mode = "unknown", modeBeforePlan = "unknown")
        assertSame(AgentMode.BUILD, entity.toDomain().mode)
        assertNull(entity.toDomain().modeBeforePlan)
        val session = entity.copy(mode = "PLAN", modeBeforePlan = null).toDomain()
        assertSame(AgentMode.PLAN, session.mode)
        assertNull(ChatSessionEntity.fromDomain(session).modeBeforePlan)
    }
}
