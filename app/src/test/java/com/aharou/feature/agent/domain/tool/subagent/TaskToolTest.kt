package com.aharou.feature.agent.domain.tool.subagent

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.subagent.CommunicationEnabledSource
import com.aharou.feature.agent.domain.subagent.MaxRunningSource
import com.aharou.feature.agent.domain.subagent.SubAgentEventBus
import com.aharou.feature.agent.domain.subagent.SubAgentSettings
import com.aharou.feature.agent.domain.subagent.SubAgentWriteLease
import com.aharou.feature.agent.domain.tool.ToolResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class TaskToolTest {
    private val root = ChatSessionEntity("root", "project", 1, 1, "workspace")
    private val child = root.copy(id = "child", parentId = root.id)
    private val grandchild = root.copy(id = "grandchild", parentId = child.id)
    private val sessions = mockk<SessionUseCase>(relaxed = true)
    private val settings = SubAgentSettings(ApplicationProvider.getApplicationContext<Context>())
    private val registry = TeamRunRegistry()
    private val eventBus = SubAgentEventBus(MaxRunningSource { 15 }, CommunicationEnabledSource { true }, registry)
    private val tool = TaskTool(
        sessions, mockk(), mockk(), eventBus, mockk(), mockk(), mockk(), SubAgentWriteLease(),
        mockk(), registry, settings,
    )

    @Before
    fun prepareSessions() {
        for (session in listOf(root, child, grandchild)) {
            coEvery { sessions.getSessionById(session.id) } returns session
        }
        every { sessions.newSubSessionEntity(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            when (secondArg<String>()) {
                root.id -> child
                child.id -> grandchild
                else -> error("Unexpected member creation from depth 2")
            }
        }
    }

    @Test
    fun depthZeroRejectsCreationFromRootWithoutSideEffects() = runBlocking {
        settings.setMaxDepth(0)

        assertDepthRejected(createFrom(root))
        coVerify(exactly = 0) { sessions.upsertSession(any()) }
        assertEquals(emptySet<String>(), eventBus.activeSubSessionIds.value)
    }

    @Test
    fun depthOneAllowsRootCreationButRejectsNestedCreation() = runBlocking {
        settings.setMaxDepth(1)

        assertCreated(child.id, createFrom(root))
        assertDepthRejected(createFrom(child))
        coVerify(exactly = 1) { sessions.upsertSession(any()) }
        assertEquals(setOf(child.id), eventBus.activeSubSessionIds.value)
    }

    @Test
    fun defaultDepthAllowsTwoLevelsButRejectsAThird() = runBlocking {
        assertCreated(child.id, createFrom(root))
        assertCreated(grandchild.id, createFrom(child))
        assertDepthRejected(createFrom(grandchild))
        coVerify(exactly = 2) { sessions.upsertSession(any()) }
        assertEquals(setOf(child.id, grandchild.id), eventBus.activeSubSessionIds.value)
    }

    private suspend fun createFrom(session: ChatSessionEntity): ToolResult = tool.createProjectMember(
        "task", "work", null, AgentContext(null, null, "workspace", null, sessionId = session.id),
    )

    private fun assertCreated(id: String, result: ToolResult) {
        assertEquals(id, (result as ToolResult.Success).data.jsonObject.getValue("id").jsonPrimitive.content)
    }

    private fun assertDepthRejected(result: ToolResult) {
        assertEquals("MAX_SUBAGENT_DEPTH_EXCEEDED", (result as ToolResult.Error).code)
    }
}
