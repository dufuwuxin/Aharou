package com.aharou.feature.agent.domain.session

import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.model.ChatSession
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.domain.tool.ToolCall
import android.content.Context
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MessageForkMetadataTest {
    @Test
    fun forkOriginSurvivesEntityDomainEntityRoundTripWithoutBecomingSubagentParent() {
        val original = ChatSessionEntity(
            id = "fork", title = "Fork", createdAt = 1, updatedAt = 2,
            workspacePath = "/workspace", mode = AgentMode.AUTO.name,
            forkParentSessionId = "source", forkAnchorMessageId = "anchor"
        )
        val restored = ChatSessionEntity.fromDomain(original.toDomain())
        assertEquals("source", restored.forkParentSessionId)
        assertEquals("anchor", restored.forkAnchorMessageId)
        assertEquals(null, restored.parentId)
        assertEquals(null, restored.subagentType)
    }

    @Test
    fun forkDoesNotPersistWhenSelectedAnchorIsTrimmedFromIncompleteToolTail() = runBlocking {
        val previous = AgentMessageEntity(
            id = "previous", sessionId = "source", role = "USER", content = "before", timestamp = 0
        )
        val anchor = AgentMessageEntity(
            id = "anchor", sessionId = "source", role = "ASSISTANT", content = "",
            timestamp = 1,
            toolCallsJson = Json.encodeToString(listOf(ToolCall("call-1", "tool", emptyMap())))
        )
        val (useCase, persistence) = forkFixture(listOf(previous, anchor))

        assertNull(useCase.forkFromMessage("source", "anchor", "/fallback"))
        coVerify(exactly = 0) { persistence.persistFork(any(), any()) }
    }

    @Test
    fun forkPersistsWhenSelectedAnchorRemainsInCompleteHead() = runBlocking {
        val anchor = AgentMessageEntity(
            id = "anchor", sessionId = "source", role = "USER", content = "hello", timestamp = 1
        )
        val (useCase, persistence) = forkFixture(listOf(anchor))

        val forkId = useCase.forkFromMessage("source", "anchor", "/fallback")

        assertEquals("fork", forkId)
        coVerify(exactly = 1) {
            persistence.persistFork(
                any(),
                match { entities ->
                    entities.any {
                        it.id != "anchor" && it.content == "hello"
                    }
                }
            )
        }
    }

    private fun forkFixture(head: List<AgentMessageEntity>): Pair<SessionForkUseCase, MessagePersistenceUseCase> {
        val source = ChatSessionEntity(
            id = "source", title = "Source", createdAt = 1, updatedAt = 2, workspacePath = "/workspace"
        )
        val sessions = mockk<SessionUseCase>()
        val persistence = mockk<MessagePersistenceUseCase>(relaxed = true)
        val dao = mockk<AgentMessageDao>()
        val context = mockk<Context>()
        coEvery { sessions.getSessionById("source") } returns source
        every { sessions.newSessionEntity(any(), any(), any(), any(), any()) } returns
            ChatSessionEntity(id = "fork", title = "Fork", createdAt = 3, updatedAt = 3)
        coEvery { dao.getMessagesBySessionOnce("source") } returns head
        coEvery { persistence.restoreAll(head) } returns head
        every { context.getString(any(), any()) } returns "Fork: Source"
        return SessionForkUseCase(sessions, persistence, dao, context) to persistence
    }

    @Test
    fun subagentParentAndMessageForkOriginRemainIndependent() {
        val session = ChatSession(
            id = "subagent-fork", title = "Subagent", createdAt = 1, updatedAt = 2,
            workspacePath = "/workspace", parentId = "agent-parent", subagentType = "coder",
            forkParentSessionId = "ordinary-source", forkAnchorMessageId = "ordinary-anchor"
        )
        val stored = ChatSessionEntity.fromDomain(session)
        assertEquals("agent-parent", stored.parentId)
        assertEquals("coder", stored.subagentType)
        assertEquals("ordinary-source", stored.forkParentSessionId)
        assertEquals("ordinary-anchor", stored.forkAnchorMessageId)
    }
}
