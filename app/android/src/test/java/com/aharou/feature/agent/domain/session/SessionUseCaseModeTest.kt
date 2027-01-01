package com.aharou.feature.agent.domain.session

import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.domain.steward.StewardSettingsStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionUseCaseModeTest {
    @Test
    fun enteringPlanUsesAtomicDaoUpdateWithoutReadingOrReplacingSession() = runTest {
        val chats = mockk<ChatSessionDao>(relaxed = true)
        coEvery { chats.updateMode("session", "PLAN") } returns 1
        val useCase = SessionUseCase(
            chats,
            mockk<AgentMessageDao>(relaxed = true),
            mockk<MessageArchiveStore>(relaxed = true),
            StewardSettingsStore.Noop
        )

        assertTrue(useCase.updateMode("session", "PLAN"))

        coVerify(exactly = 1) { chats.updateMode("session", "PLAN") }
        coVerify(exactly = 0) { chats.getById(any()) }
        coVerify(exactly = 0) { chats.upsert(any()) }
    }

    @Test
    fun invalidMissingAndNonPlanModesKeepSafeResults() = runTest {
        val chats = mockk<ChatSessionDao>(relaxed = true)
        coEvery { chats.updateMode("session", "AUTO") } returns 1
        coEvery { chats.updateMode("missing", "PLAN") } returns 0
        val useCase = SessionUseCase(
            chats,
            mockk<AgentMessageDao>(relaxed = true),
            mockk<MessageArchiveStore>(relaxed = true),
            StewardSettingsStore.Noop
        )

        assertTrue(useCase.updateMode("session", "AUTO"))
        assertFalse(useCase.updateMode("missing", "PLAN"))
        assertFalse(useCase.updateMode("session", "unknown"))

        coVerify(exactly = 1) { chats.updateMode("session", "AUTO") }
        coVerify(exactly = 1) { chats.updateMode("missing", "PLAN") }
        coVerify(exactly = 0) { chats.getById(any()) }
        coVerify(exactly = 0) { chats.upsert(any()) }
    }
}
