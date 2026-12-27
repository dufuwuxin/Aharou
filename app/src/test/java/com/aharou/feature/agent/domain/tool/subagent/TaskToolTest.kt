package com.aharou.feature.agent.domain.tool.subagent

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.subagent.AgentDefinition
import com.aharou.feature.agent.domain.subagent.AgentDefinitionEntry
import com.aharou.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aharou.feature.agent.domain.subagent.AgentDefinitionScope
import com.aharou.feature.agent.domain.subagent.AgentTeam
import com.aharou.feature.agent.domain.subagent.AgentTeamEntry
import com.aharou.feature.agent.domain.subagent.AgentTeamRepository
import com.aharou.feature.agent.domain.subagent.TeamStage
import com.aharou.feature.agent.domain.subagent.TeamTask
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
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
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
    private val definitions = mockk<AgentDefinitionRepository>()
    private val settings = SubAgentSettings(ApplicationProvider.getApplicationContext<Context>())
    private val registry = TeamRunRegistry()
    private val eventBus = SubAgentEventBus(MaxRunningSource { 15 }, CommunicationEnabledSource { true }, registry)
    private val tool = TaskTool(
        sessions, mockk(), mockk(), eventBus, definitions, mockk(), mockk(), SubAgentWriteLease(),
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
    fun restrictedRoleRejectsBeforeReadingOrCreatingAnySession() = runBlocking {
        val target = AgentDefinition("allowed", "", prompt = "p")
        every { definitions.listEnabled() } returns listOf(AgentDefinitionEntry(target, AgentDefinitionScope.PROJECT))
        val caller = AgentDefinition("caller", "", prompt = "p", allowedAgents = listOf("different"))

        val result = createFrom(root, "allowed", caller) as ToolResult.Error

        assertEquals("AGENT_NOT_ALLOWED", result.code)
        coVerify(exactly = 0) { sessions.getSessionById(any()) }
        verify(exactly = 0) { sessions.newSubSessionEntity(any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { sessions.upsertSession(any()) }
        assertEquals(emptySet<String>(), eventBus.activeSubSessionIds.value)
    }

    @Test
    fun allowedRoleStillCreatesSelectedTarget() = runBlocking {
        val target = AgentDefinition("allowed", "", prompt = "p")
        every { definitions.listEnabled() } returns listOf(AgentDefinitionEntry(target, AgentDefinitionScope.PROJECT))
        val caller = AgentDefinition("caller", "", prompt = "p", allowedAgents = listOf("allowed"))

        assertCreated(child.id, createFrom(root, "allowed", caller))
        verify(exactly = 1) { sessions.newSubSessionEntity(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun teamPreflightRejectsBeforeInvokingExecutor() = runBlocking {
        val target = AgentDefinition("allowed", "", prompt = "p")
        every { definitions.listEnabled() } returns listOf(AgentDefinitionEntry(target, AgentDefinitionScope.PROJECT))
        val teamRepository = mockk<AgentTeamRepository>()
        every { teamRepository.forWorkspace("workspace") } returns teamRepository
        every { teamRepository.listAll() } returns listOf(AgentTeamEntry(
            AgentTeam("team", "", listOf(TeamStage("work", listOf(TeamTask(agent = "allowed", prompt = "work", id = "task")), id = "stage")), ""),
            AgentDefinitionScope.PROJECT
        ))
        val executor = mockk<TeamStageExecutor>()
        val teams = TeamTasks(teamRepository, definitions, MaxRunningSource { 2 }, executor,
            ApplicationProvider.getApplicationContext())

        val result = teams.run(mapOf("team" to kotlinx.serialization.json.JsonPrimitive("team"),
            "sharedGoal" to kotlinx.serialization.json.JsonPrimitive("shared")), "parent", "workspace",
            callerRole = AgentDefinition("caller", "", prompt = "p", allowedAgents = listOf("different"))) {
            error("disallowed team must not execute")
        }

        assertEquals("AGENT_NOT_ALLOWED", (result as ToolResult.Error).code)
        coVerify(exactly = 0) { executor.run(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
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

    private suspend fun createFrom(session: ChatSessionEntity, target: String? = null, caller: AgentDefinition? = null): ToolResult = tool.createSubagent(
        buildMap {
            put("description", kotlinx.serialization.json.JsonPrimitive("task"))
            put("prompt", kotlinx.serialization.json.JsonPrimitive("work"))
            target?.let { put("agent", kotlinx.serialization.json.JsonPrimitive(it)) }
        },
        AgentContext(null, null, "workspace", null, sessionId = session.id, agentDefinition = caller),
    )

    private fun assertCreated(id: String, result: ToolResult) {
        assertEquals(id, (result as ToolResult.Success).data.jsonObject.getValue("id").jsonPrimitive.content)
    }

    private fun assertDepthRejected(result: ToolResult) {
        assertEquals("MAX_SUBAGENT_DEPTH_EXCEEDED", (result as ToolResult.Error).code)
    }
}
