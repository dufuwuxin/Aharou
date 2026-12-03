package com.aharou.feature.agent.domain.session

import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.context.ContextCategory
import com.aharou.feature.agent.domain.context.ContextEntry
import com.aharou.feature.agent.domain.context.ContextKind
import com.aharou.feature.agent.domain.context.ContextLibraryRepository
import com.aharou.feature.agent.domain.context.ContextLoad
import com.aharou.feature.agent.domain.context.ContextOrigin
import com.aharou.feature.agent.domain.memory.MemoryScope
import com.aharou.feature.agent.domain.steward.StewardSettingsStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionTemporaryContextCleanupTest {
    private fun session(id: String, workspace: String = "/ws", parent: String? = null) =
        ChatSessionEntity(id, id, 1, 1, workspacePath = workspace, parentId = parent)

    private fun entry(id: String, category: ContextCategory, sessionId: String? = null,
                      scope: MemoryScope = MemoryScope.GLOBAL, root: String? = null) = ContextEntry(
        id = id, title = id, description = "", content = id, scope = scope,
        kind = ContextKind.REFERENCE, loading = ContextLoad.INDEX, origin = ContextOrigin.MEMORY,
        sourceLabel = id, version = "v1", category = category, sessionId = sessionId, workspaceRoot = root
    )

    private fun useCase(chats: ChatSessionDao, contexts: ContextLibraryRepository) = SessionUseCase(
        chats, mockk<AgentMessageDao>(relaxed = true), mockk<MessageArchiveStore>(relaxed = true),
        StewardSettingsStore.Noop
    ).also { it.contextLibrary = javax.inject.Provider { contexts } }

    @Test
    fun deleteSession_removesParentAndChildTemporaryEntriesOnly() = runTest {
        val chats = mockk<ChatSessionDao>(relaxed = true)
        coEvery { chats.getById("parent") } returns session("parent")
        coEvery { chats.getSubSessionsByParentOnce("parent") } returns listOf(session("child", parent = "parent"))
        val contexts = mockk<ContextLibraryRepository>()
        val parentTemp = entry("parent-temp", ContextCategory.TEMPORARY, "parent")
        val childTemp = entry("child-temp", ContextCategory.TEMPORARY, "child")
        val otherTemp = entry("other-temp", ContextCategory.TEMPORARY, "other")
        val longTerm = entry("long-term", ContextCategory.LONG_TERM)
        val rule = entry("rule", ContextCategory.RULE)
        every { contexts.list("/ws", null) } returns listOf(parentTemp, childTemp, otherTemp, longTerm, rule)
        every { contexts.delete(parentTemp, "/ws") } returns true
        every { contexts.delete(childTemp, "/ws") } returns true

        assertEquals(listOf("parent", "child"), useCase(chats, contexts).deleteSession("parent"))

        verify(exactly = 1) { contexts.delete(parentTemp, "/ws") }
        verify(exactly = 1) { contexts.delete(childTemp, "/ws") }
        verify(exactly = 0) { contexts.delete(otherTemp, any()) }
        verify(exactly = 0) { contexts.delete(longTerm, any()) }
        verify(exactly = 0) { contexts.delete(rule, any()) }
    }

    @Test
    fun deleteSessionsByWorkspace_removesItsSessionTempsAcrossGlobalAndProjectScopes() = runTest {
        val chats = mockk<ChatSessionDao>(relaxed = true)
        coEvery { chats.getAllSessionsByWorkspaceOnce("/ws") } returns listOf(
            session("root"), session("child", parent = "root")
        )
        val contexts = mockk<ContextLibraryRepository>()
        val rootTemp = entry("root-global", ContextCategory.TEMPORARY, "root")
        val childProjectTemp = entry("child-project", ContextCategory.TEMPORARY, "child", MemoryScope.PROJECT, "/ws")
        val foreignTemp = entry("foreign", ContextCategory.TEMPORARY, "foreign")
        val longTerm = entry("long-term", ContextCategory.LONG_TERM, scope = MemoryScope.PROJECT, root = "/ws")
        val rule = entry("rule", ContextCategory.RULE, scope = MemoryScope.PROJECT, root = "/ws")
        every { contexts.list("/ws", null) } returns listOf(rootTemp, childProjectTemp, foreignTemp, longTerm, rule)
        every { contexts.delete(rootTemp, "/ws") } returns true
        every { contexts.delete(childProjectTemp, "/ws") } returns true

        assertEquals(2, useCase(chats, contexts).deleteSessionsByWorkspace("/ws"))

        verify(exactly = 1) { contexts.delete(rootTemp, "/ws") }
        verify(exactly = 1) { contexts.delete(childProjectTemp, "/ws") }
        verify(exactly = 0) { contexts.delete(foreignTemp, any()) }
        verify(exactly = 0) { contexts.delete(longTerm, any()) }
        verify(exactly = 0) { contexts.delete(rule, any()) }
    }
    @Test
    fun deleteSession_contextVersionConflictLeavesSessionUntouched() = runTest {
        val chats = mockk<ChatSessionDao>(relaxed = true)
        coEvery { chats.getById("session") } returns session("session")
        coEvery { chats.getSubSessionsByParentOnce("session") } returns emptyList()
        val contexts = mockk<ContextLibraryRepository>()
        val temporary = entry("session-temp", ContextCategory.TEMPORARY, "session")
        every { contexts.list("/ws", null) } returns listOf(temporary)
        every { contexts.delete(temporary, "/ws") } returns false

        var failure: IllegalStateException? = null
        try {
            useCase(chats, contexts).deleteSession("session")
        } catch (caught: IllegalStateException) {
            failure = caught
        }

        assertEquals("TEMPORARY_CONTEXT_CHANGED:${temporary.id}", failure?.message)
        coVerify(exactly = 0) { chats.delete("session") }
    }

}
