package com.aharou.feature.agent.domain.tool.subagent

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.RouteGroupAllocation
import com.aharou.feature.agent.domain.session.MessagePersistenceUseCase
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.subagent.AgentDefinition
import com.aharou.feature.agent.domain.subagent.AgentDefinitionEntry
import com.aharou.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aharou.feature.agent.domain.subagent.AgentDefinitionScope
import com.aharou.feature.agent.domain.subagent.AgentTeam
import com.aharou.feature.agent.domain.subagent.AgentTeamEntry
import com.aharou.feature.agent.domain.subagent.AgentTeamRepository
import com.aharou.feature.agent.domain.subagent.MAIN_AGENT_ADMIN
import com.aharou.feature.agent.domain.subagent.TeamMemberRef
import com.aharou.feature.agent.domain.subagent.TeamStage
import com.aharou.feature.agent.domain.subagent.TeamTask
import com.aharou.feature.agent.domain.subagent.CommunicationEnabledSource
import com.aharou.feature.agent.domain.subagent.MaxRunningSource
import com.aharou.feature.agent.domain.subagent.SubAgentEvent
import com.aharou.feature.agent.domain.subagent.SubAgentEventBus
import com.aharou.feature.agent.domain.subagent.SubAgentEventType
import com.aharou.feature.agent.domain.subagent.SubAgentSettings
import com.aharou.feature.agent.domain.subagent.SubAgentWriteLease
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.settings.data.repository.ModelRouteGroupRepository
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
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
    private val providers = mockk<AIProviderRepository>()
    private val routeGroups = mockk<ModelRouteGroupRepository>(relaxed = true)
    private val routes = spyk(TaskRouteBinding(routeGroups, mockk(), providers, RouteGroupAllocation(null)))
    private val provider = AIProviderConfig("provider", "Provider", ProviderType.OPENAI, "fixture",
        baseUrl = "https://example.invalid", defaultModel = "model", models = listOf("model"))
    private val settings = SubAgentSettings(ApplicationProvider.getApplicationContext<Context>())
    private val registry = TeamRunRegistry()
    private val eventBus = SubAgentEventBus(MaxRunningSource { 15 }, CommunicationEnabledSource { true }, registry)
    private val tool = TaskTool(
        sessions, mockk(), mockk(), eventBus, definitions, mockk(), providers, SubAgentWriteLease(),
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
    fun roleRouteUsesPrepare() = runBlocking {
        val target = AgentDefinition("routed", "", prompt = "p", providerId = "route:g")
        val group = ModelRouteGroup("g", "Role route", listOf(ModelRouteMember(provider.id, "model")))
        tool.modelRoutes = routes
        every { definitions.listEnabled() } returns listOf(AgentDefinitionEntry(target, AgentDefinitionScope.PROJECT))
        coEvery { routeGroups.get("g") } returns group
        coEvery {
            routeGroups.allocateRecipient(child.id, group, group.models, null, null, false)
        } returns group.models.single()
        coEvery { providers.getProviderById(provider.id) } returns provider

        assertCreated(child.id, createFrom(root, target.name))

        coVerify(exactly = 1) { routes.prepare(root, "route:g", null, child.id) }
        coVerify(exactly = 0) { providers.getProviderById("route:g") }
        coVerify(exactly = 0) { providers.getAllProviders() }
        coVerify(exactly = 1) { sessions.upsertSession(child.copy(providerId = provider.id, model = "model")) }
        coVerify(exactly = 1) { routeGroups.bindSessionRoute(child.id, group.id) }
        assertEquals(setOf(child.id), eventBus.activeSubSessionIds.value)
    }

    @Test
    fun publicTeamRunUsesRoleRoutePrepare() = runBlocking {
        settings.setMaxDepth(AgentDefinition.MAX_SUBAGENT_DEPTH)
        val target = AgentDefinition("routed", "", prompt = "p", providerId = "route:g")
        val group = ModelRouteGroup("g", "Role route", listOf(ModelRouteMember(provider.id, "model")))
        tool.modelRoutes = routes
        every { definitions.listEnabled() } returns listOf(AgentDefinitionEntry(target, AgentDefinitionScope.PROJECT))
        coEvery { routeGroups.get("g") } returns group
        coEvery {
            routeGroups.allocateRecipient(child.id, group, group.models, null, null, false)
        } returns group.models.single()
        coEvery { providers.getProviderById(provider.id) } returns provider

        val teamRepository = mockk<AgentTeamRepository>()
        val team = AgentTeam("team", "", listOf(TeamStage("work", listOf(
            TeamTask(agent = target.name, prompt = "work", id = "task")
        ), id = "stage")), "", admins = listOf(MAIN_AGENT_ADMIN),
            members = listOf(TeamMemberRef(target.name)))
        every { teamRepository.forWorkspace("workspace") } returns teamRepository
        every { teamRepository.listAll() } returns listOf(AgentTeamEntry(team, AgentDefinitionScope.PROJECT))

        val messages = mockk<MessagePersistenceUseCase>()
        coEvery { messages.getMessagesOnce(child.id) } returns listOf(
            AgentMessageEntity("message", child.id, "ASSISTANT", "route output", 1L)
        )
        val runRegistry = TeamRunRegistry()
        val runEventBus = spyk(
            SubAgentEventBus(MaxRunningSource { 2 }, CommunicationEnabledSource { true }, runRegistry)
        )
        every { runEventBus.emit(any()) } answers {
            val event = firstArg<SubAgentEvent>()
            callOriginal()
            if (event.type == SubAgentEventType.SPAWNED) {
                runEventBus.emit(event.copy(type = SubAgentEventType.COMPLETED, accepted = true))
            }
        }
        val executor = TeamStageExecutor(runRegistry)
        val teams = TeamTasks(teamRepository, definitions, MaxRunningSource { 2 }, executor,
            ApplicationProvider.getApplicationContext())
        val teamTool = TaskTool(
            sessions, mockk(), messages, runEventBus, definitions, teams, providers, SubAgentWriteLease(),
            executor, runRegistry, settings,
        )
        teamTool.modelRoutes = routes

        val result = teamTool.executeWithContext(mapOf(
            "action" to kotlinx.serialization.json.JsonPrimitive("team_run"),
            "team" to kotlinx.serialization.json.JsonPrimitive("team"),
            "sharedGoal" to kotlinx.serialization.json.JsonPrimitive("shared"),
        ), AgentContext(null, null, "workspace", null, sessionId = root.id)).also {
            check(it is ToolResult.Success) { it.toString() }
        } as ToolResult.Success

        assertEquals("done", result.data.jsonObject.getValue("state").jsonPrimitive.content)
        coVerify(exactly = 1) { routes.prepare(root, "route:g", null, child.id) }
        coVerify(exactly = 0) { providers.getProviderById("route:g") }
    }

    @Test
    fun explicitProviderWins() = runBlocking {
        val target = AgentDefinition("routed", "", prompt = "p", providerId = "route:removed")
        tool.modelRoutes = routes
        every { definitions.listEnabled() } returns listOf(AgentDefinitionEntry(target, AgentDefinitionScope.PROJECT))
        coEvery { providers.getProviderById(provider.id) } returns provider
        coEvery { providers.getAllProviders() } returns flowOf(listOf(provider))

        val result = tool.createSubagent(buildJsonObject {
            put("description", "task")
            put("prompt", "work")
            put("agent", target.name)
            put("provider", provider.id)
        }, AgentContext(null, null, "workspace", null, sessionId = root.id))

        assertCreated(child.id, result)
        coVerify(exactly = 1) { routes.prepare(root, provider.id, null, child.id) }
        coVerify(exactly = 0) { routes.isRouteGroupSelection("route:removed") }
        coVerify(exactly = 0) { routeGroups.get(any()) }
        coVerify(exactly = 1) { sessions.upsertSession(child.copy(providerId = provider.id, model = "model")) }
    }

    @Test
    fun missingRoleRouteFails() = runBlocking {
        val target = AgentDefinition("routed", "", prompt = "p", providerId = "route:removed")
        tool.modelRoutes = routes
        every { definitions.listEnabled() } returns listOf(AgentDefinitionEntry(target, AgentDefinitionScope.PROJECT))
        coEvery { routeGroups.get("removed") } returns null
        coEvery { providers.getProviderById("route:removed") } returns null
        coEvery { providers.getAllProviders() } returns flowOf(emptyList())

        val result = createFrom(root, target.name) as ToolResult.Error

        assertEquals("ROLE_PROVIDER_NOT_FOUND", result.code)
        coVerify(exactly = 0) { routes.prepare(any(), any(), any(), any()) }
        verify(exactly = 0) { sessions.newSubSessionEntity(any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { sessions.upsertSession(any()) }
        assertEquals(emptySet<String>(), eventBus.activeSubSessionIds.value)
    }

    @Test
    fun teamPreflightRejectsBeforeInvokingExecutor() = runBlocking {
        val target = AgentDefinition("allowed", "", prompt = "p")
        every { definitions.listEnabled() } returns listOf(AgentDefinitionEntry(target, AgentDefinitionScope.PROJECT))
        val teamRepository = mockk<AgentTeamRepository>()
        every { teamRepository.forWorkspace("workspace") } returns teamRepository
        every { teamRepository.listAll() } returns listOf(AgentTeamEntry(
            AgentTeam("team", "", listOf(TeamStage("work", listOf(TeamTask(agent = "allowed", prompt = "work",
                id = "task")), id = "stage")), ""),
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

    private suspend fun createFrom(session: ChatSessionEntity, target: String? = null,
        caller: AgentDefinition? = null): ToolResult = tool.createSubagent(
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
