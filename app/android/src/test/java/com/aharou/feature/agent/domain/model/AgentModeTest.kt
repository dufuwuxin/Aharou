package com.aharou.feature.agent.domain.model

import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class AgentModeTest {
    @Test
    fun onlyCurrentModesAreSelectable() {
        assertEquals(listOf("BUILD", "PLAN", "AUTO"), AgentMode.entries.map { it.name })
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
    fun childModeIsLimitedByTheStricterMode() {
        val modesInIncreasingStrictness = listOf(AgentMode.AUTO, AgentMode.BUILD, AgentMode.PLAN)
        for ((i, child) in modesInIncreasingStrictness.withIndex()) {
            for ((j, parent) in modesInIncreasingStrictness.withIndex()) {
                assertSame(
                    "child=$child, parent=$parent",
                    modesInIncreasingStrictness[maxOf(i, j)],
                    child.limitedBy(parent)
                )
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
    fun persistedUnknownModeStillFallsBackAndNullPriorStaysNull() {
        val entity = ChatSessionEntity("s", "session", 0, 0, mode = "unknown", modeBeforePlan = "unknown")
        assertSame(AgentMode.BUILD, entity.toDomain().mode)
        assertNull(entity.toDomain().modeBeforePlan)
        val session = entity.copy(mode = "PLAN", modeBeforePlan = null).toDomain()
        assertSame(AgentMode.PLAN, session.mode)
        assertNull(ChatSessionEntity.fromDomain(session).modeBeforePlan)
    }
}
