package com.aharou.core.config

import android.content.Context
import com.aharou.core.config.audit.ConfigAuditLog
import com.aharou.core.config.confirm.ConfigAutoApprovePolicy
import com.aharou.core.config.confirm.ConfigConfirmationGate
import com.aharou.feature.agent.data.ConfigSkillFields
import com.aharou.feature.agent.data.ConfigTeamControlFields
import com.aharou.feature.agent.data.ConfigTeamRoleFields
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.skill.Skill
import com.aharou.feature.agent.domain.skill.SkillConfigRepository
import com.aharou.feature.agent.domain.skill.SkillEntry
import com.aharou.feature.agent.domain.skill.SkillRepository
import com.aharou.feature.agent.domain.skill.SkillScope
import com.aharou.feature.agent.domain.skill.SkillTypeRepository
import com.aharou.feature.agent.domain.subagent.AgentDefinition
import com.aharou.feature.agent.domain.subagent.RoleToolAccess
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.config.ConfigTool
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class, sdk = [35])
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.LEGACY)
@org.robolectric.annotation.SQLiteMode(org.robolectric.annotation.SQLiteMode.Mode.LEGACY)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class TeamConfigIdentityTest {
    @Test fun missingTurnScopeNeverFallsBackToGlobalRoleAssets() = runBlocking {
        val tool = ConfigTool(mockk<Context>(), mockk(), mockk())
        for (path in listOf("skill.skills", "skill.skills.secret.instructions", "script_tools", "tool.overrides")) {
            val result = tool.execute(mapOf("action" to JsonPrimitive("get"), "path" to JsonPrimitive(path)))
            assertEquals("ROLE_SCOPE_REQUIRED", (result as ToolResult.Error).code)
        }
    }

    @Test fun mcpServerSettingsNeverFallBackToTheGlobalRegistry() = runBlocking {
        val sessions = mockk<SessionUseCase>()
        coEvery { sessions.getSessionById("main") } returns mockk { every { parentId } returns null }
        val roles = mockk<ConfigTeamRoleFields>()
        val tool = ConfigTool(mockk<Context>(), mockk(), sessions, roleFields = roles)
        val member = AgentContext(null, null, "/workspace", null, sessionId = "member")
            .copy(agentDefinition = mockk())

        for (path in listOf("mcp.servers", "mcp.servers.private.headers")) {
            for (action in listOf("list", "get", "reveal", "set", "add", "remove")) {
                val args = mapOf(
                    "action" to JsonPrimitive(action),
                    "path" to JsonPrimitive(path),
                    "value" to JsonPrimitive("{}"),
                    "id" to JsonPrimitive("private"),
                )
                val result = tool.executeWithContext(args, member)
                assertEquals("MCP_CONFIG_RESTRICTED", (result as ToolResult.Error).code)
            }
        }

        val noContext = tool.execute(mapOf(
            "action" to JsonPrimitive("get"), "path" to JsonPrimitive("mcp.servers.private.env"),
        ))
        assertEquals("MCP_CONFIG_RESTRICTED", (noContext as ToolResult.Error).code)
        verify { roles wasNot Called }
    }

    @Test fun roleListingKeepsMcpClientAndSharedScriptsButHidesPrivate() = runBlocking {
        val field = mockk<ConfigField>()
        every { field.path } returns "mcp.servers.private.url"
        every { field.displayName } returns "URL"
        every { field.access } returns ConfigAccess.READWRITE
        val collection = mockk<ConfigCollection>()
        every { collection.basePath } returns "mcp.servers"
        every { collection.childIds() } returns listOf("private")
        every { collection.fields(forId = "private") } returns listOf(field)
        val clientField = mockk<ConfigField>()
        every { clientField.path } returns "mcp.client.idle_timeout_minutes"
        every { clientField.displayName } returns "Idle timeout"
        every { clientField.access } returns ConfigAccess.READWRITE
        val scriptField = mockk<ConfigField>()
        every { scriptField.path } returns "script_tools.private.command"
        every { scriptField.displayName } returns "Command"
        every { scriptField.access } returns ConfigAccess.READWRITE
        val sharedScriptField = mockk<ConfigField>()
        every { sharedScriptField.path } returns "script_tools.shared.command"
        every { sharedScriptField.displayName } returns "Shared command"
        every { sharedScriptField.access } returns ConfigAccess.READWRITE
        val scripts = mockk<ConfigCollection>()
        every { scripts.basePath } returns "script_tools"
        every { scripts.childIds() } returns listOf("private", "shared")
        every { scripts.fields(forId = "private") } returns listOf(scriptField)
        every { scripts.fields(forId = "shared") } returns listOf(sharedScriptField)
        val privateDottedSkillField = mockk<ConfigField>()
        every { privateDottedSkillField.path } returns "skill.skills.shared.hidden.instructions"
        every { privateDottedSkillField.displayName } returns "Instructions"
        every { privateDottedSkillField.access } returns ConfigAccess.READWRITE
        val sharedSkillField = mockk<ConfigField>()
        every { sharedSkillField.path } returns "skill.skills.shared.instructions"
        every { sharedSkillField.displayName } returns "Shared instructions"
        every { sharedSkillField.access } returns ConfigAccess.READWRITE
        val skills = mockk<ConfigCollection>()
        every { skills.basePath } returns "skill.skills"
        every { skills.childIds() } returns listOf("shared", "shared.hidden")
        every { skills.fields(forId = "shared") } returns listOf(sharedSkillField)
        every { skills.fields(forId = "shared.hidden") } returns listOf(privateDottedSkillField)
        val registry = ConfigRegistry.isolated().also {
            it.register(collection)
            it.register(clientField)
            it.register(scripts)
            it.register(skills)
        }
        assertEquals("skill.skills.shared.hidden.instructions",
            registry.resolveField("skill.skills.shared.hidden.instructions")?.path)
        assertEquals(skills to "shared.hidden", registry.collectionRecord("skill.skills.shared.hidden"))
        val roleAccess = mockk<com.aharou.feature.agent.domain.subagent.RoleToolAccess>()
        every { roleAccess.canReadSkill("shared") } returns true
        every { roleAccess.canReadSkill("shared.hidden") } returns false
        val scriptFields = mockk<com.aharou.feature.agent.data.ConfigScriptToolFields>()
        every { scriptFields.canRead("private", roleAccess) } returns false
        every { scriptFields.canRead("shared", roleAccess) } returns true
        val scriptFieldsProvider = mockk<dagger.Lazy<com.aharou.feature.agent.data.ConfigScriptToolFields>>()
        every { scriptFieldsProvider.get() } returns scriptFields
        val tool = ConfigTool(mockk<Context>(), mockk(), mockk(), scriptFields = scriptFieldsProvider)

        val member = tool.listFields(registry, mainAgent = false, roleAccess = roleAccess) as ToolResult.Success
        val main = tool.listFields(registry, mainAgent = true, roleAccess = roleAccess) as ToolResult.Success
        assertEquals(false, member.data.toString().contains("mcp.servers"))
        assertTrue(member.data.toString().contains("mcp.client"))
        assertEquals(false, member.data.toString().contains("script_tools.private.command"))
        assertTrue(member.data.toString().contains("script_tools.shared.command"))
        assertTrue(member.data.toString().contains("skill.skills.shared.instructions"))
        assertEquals(false, member.data.toString().contains("skill.skills.shared.hidden.instructions"))
        assertEquals(false, main.data.toString().contains("skill.skills.shared.hidden.instructions"))
        assertTrue(main.data.toString().contains("mcp.servers"))
        assertTrue(main.data.toString().contains("mcp.client"))
        assertEquals(false, main.data.toString().contains("script_tools.private.command"))
        assertTrue(main.data.toString().contains("script_tools.shared.command"))

        val roleScopedCollection = mockk<ConfigCollection>()
        every { roleScopedCollection.basePath } returns "skill.skills"
        every { roleScopedCollection.childIds() } returns listOf("shared")
        every { roleScopedCollection.fields(forId = "shared") } returns listOf(sharedSkillField)
        val scopedSkillFields = mockk<com.aharou.feature.agent.data.ConfigSkillFields>()
        every { scopedSkillFields.forWorkspace("/workspace", roleAccess) } returns scopedSkillFields
        every { scopedSkillFields.registerInto(any()) } answers {
            firstArg<ConfigRegistry>().register(roleScopedCollection)
        }
        val skillFieldsProvider = mockk<dagger.Lazy<com.aharou.feature.agent.data.ConfigSkillFields>>()
        every { skillFieldsProvider.get() } returns scopedSkillFields
        val roleDefinitions = mockk<ConfigTeamRoleFields>()
        val scopedRoleDefinitions = mockk<ConfigTeamRoleFields>()
        every { roleDefinitions.forWorkspace("/workspace") } returns scopedRoleDefinitions
        every { scopedRoleDefinitions.toolAccess(any(), true) } returns roleAccess
        val sessions = mockk<SessionUseCase>()
        val accessTool = ConfigTool(
            mockk<Context>(), mockk(), sessions, roleFields = roleDefinitions, skillFields = skillFieldsProvider,
        )
        val definition = mockk<com.aharou.feature.agent.domain.subagent.AgentDefinition>()
        every { definition.name } returns "member"
        val memberContext = AgentContext(null, null, "/workspace", null, sessionId = "member")
            .copy(agentDefinition = definition)
        val hiddenPath = "skill.skills.shared.hidden.instructions"
        val hiddenGet = accessTool.executeWithContext(mapOf(
            "action" to JsonPrimitive("get"), "path" to JsonPrimitive(hiddenPath),
        ), memberContext)
        val hiddenSet = accessTool.executeWithContext(mapOf(
            "action" to JsonPrimitive("set"), "path" to JsonPrimitive(hiddenPath),
            "value" to JsonPrimitive("\"blocked\""),
        ), memberContext)
        assertEquals("UNKNOWN_PATH", (hiddenGet as ToolResult.Error).code)
        assertEquals("UNKNOWN_PATH", (hiddenSet as ToolResult.Error).code)
    }

    @Test fun roleCanGetAndSetDottedSkillChildAlongsideShorterId() = runBlocking {
        val dottedId = "shared.editable"
        val hiddenId = "shared.hidden"
        val skills = mockk<SkillRepository>()
        val skillConfig = mockk<SkillConfigRepository>()
        val skillTypes = mockk<SkillTypeRepository>()
        every { skills.listAllSkills() } returns listOf(
            SkillEntry(Skill("shared", "", instructions = "short"), SkillScope.GLOBAL),
            SkillEntry(Skill(dottedId, "", instructions = "dotted"), SkillScope.GLOBAL),
            SkillEntry(Skill(hiddenId, "", instructions = "hidden"), SkillScope.GLOBAL),
        )
        every { skills.isBuiltinName(any()) } returns false
        every { skillTypes.workspaceKey() } returns "/workspace"
        val disabledNames = mutableSetOf<String>()
        every { skillConfig.disabledNames(SkillScope.GLOBAL) } answers { disabledNames.toSet() }
        every { skillConfig.setDisabled(any(), true, SkillScope.GLOBAL) } answers {
            disabledNames += firstArg<String>()
        }

        val role = AgentDefinition(
            name = "member", description = "fixture", skills = listOf("shared", dottedId), prompt = "fixture",
        )
        val otherRole = role.copy(name = "other", skills = listOf(hiddenId))
        val roles = mockk<ConfigTeamRoleFields>()
        every { roles.forWorkspace("/workspace") } returns roles
        every { roles.toolAccess("member", true) } returns RoleToolAccess(
            listOf(role, otherRole),
            role.name,
            member = true,
        )
        val tool = ConfigTool(
            mockk<Context>(), mockk(), mockk(), roleFields = roles,
            skillFields = dagger.Lazy { ConfigSkillFields(skills, skillConfig, skillTypes) },
        )
        val context = AgentContext(
            null, null, "/workspace", null, sessionId = "member", mode = AgentMode.AUTO, agentDefinition = role,
        )
        suspend fun accessDisabled(id: String, action: String): ToolResult = tool.executeWithContext(mapOf(
            "action" to JsonPrimitive(action), "path" to JsonPrimitive("skill.skills.$id.disabled"),
            "value" to JsonPrimitive("true"),
        ), context)
        suspend fun getDisabled(id: String): String? =
            (accessDisabled(id, "get") as ToolResult.Success).data.jsonObject["value"]?.jsonPrimitive?.content

        val previousPolicy = ConfigConfirmationGate.autoApprovePolicy
        mockkObject(ConfigAuditLog.Companion)
        try {
            every { ConfigAuditLog.get() } returns mockk<ConfigAuditLog>(relaxUnitFun = true)
            ConfigAutoApprovePolicy.install()

            assertEquals("false", getDisabled(dottedId))
            assertTrue(accessDisabled(dottedId, "set") is ToolResult.Success)
            assertEquals("true", getDisabled(dottedId))
            assertEquals("false", getDisabled("shared"))
            for (action in listOf("get", "set")) {
                assertEquals("UNKNOWN_PATH", (accessDisabled(hiddenId, action) as ToolResult.Error).code)
            }
            assertEquals(setOf(dottedId), disabledNames)
        } finally {
            ConfigConfirmationGate.autoApprovePolicy = previousPolicy
            unmockkObject(ConfigAuditLog.Companion)
        }
    }

    @Test fun memberCannotMutateGlobalScriptToolCollection() = runBlocking {
        val sessions = mockk<SessionUseCase>()
        val roles = mockk<ConfigTeamRoleFields>()
        val scripts = mockk<dagger.Lazy<com.aharou.feature.agent.data.ConfigScriptToolFields>>()
        val tool = ConfigTool(mockk<Context>(), mockk(), sessions, roleFields = roles, scriptFields = scripts)
        val member = AgentContext(null, null, "/workspace", null, sessionId = "member")
            .copy(agentDefinition = mockk())

        for (path in listOf("script_tools", "script_tools.private")) {
            for (action in listOf("add", "remove")) {
                val args = mapOf(
                    "action" to JsonPrimitive(action),
                    "path" to JsonPrimitive(path),
                    "value" to JsonPrimitive("{}"),
                    "id" to JsonPrimitive("private"),
                )
                val memberResult = tool.executeWithContext(args, member)
                assertEquals("SCRIPT_TOOL_ADMIN_DENIED", (memberResult as ToolResult.Error).code)
                val noContextResult = tool.execute(args)
                assertEquals("SCRIPT_TOOL_ADMIN_DENIED", (noContextResult as ToolResult.Error).code)
            }
        }
        verify { scripts wasNot Called }
        verify { roles wasNot Called }
    }

    @Test fun mainAgentWithoutWorkspaceCannotAccessRoleScopedScriptTools() = runBlocking {
        val sessions = mockk<SessionUseCase>()
        coEvery { sessions.getSessionById("main") } returns mockk { every { parentId } returns null }
        val scriptFields = mockk<com.aharou.feature.agent.data.ConfigScriptToolFields>(relaxed = true)
        val scripts = mockk<dagger.Lazy<com.aharou.feature.agent.data.ConfigScriptToolFields>>()
        every { scripts.get() } returns scriptFields
        val tool = ConfigTool(mockk<Context>(), mockk(), sessions, scriptFields = scripts)

        val result = tool.executeWithContext(
            mapOf("action" to JsonPrimitive("list"), "path" to JsonPrimitive("script_tools")),
            AgentContext(null, null, "", null, sessionId = "main"),
        )

        assertEquals("ROLE_SCOPE_REQUIRED", (result as ToolResult.Error).code)
        verify { scripts wasNot Called }
        verify { scriptFields wasNot Called }
    }

    @Test fun mainAgentTeamDetailsUseTheAuthorizedWorkspaceRegistry() = runBlocking {
        val sessions = mockk<SessionUseCase>()
        coEvery { sessions.getSessionById("main") } returns mockk { every { parentId } returns null }
        val fields = mockk<ConfigTeamControlFields>()
        val scoped = mockk<ConfigTeamControlFields>()
        val path = "teams.project:6162.routes"
        every { fields.forWorkspace("/authorized") } returns scoped
        every { scoped.mainAgentMayRead(path) } returns true
        every { scoped.registerInto(any()) } answers {
            firstArg<ConfigRegistry>().register(com.aharou.core.config.fields.ClosureField(
                path = path, displayName = "Fixture", description = "Fixture", valueSchema = ConfigSchema.Str(),
                access = ConfigAccess.READONLY, reader = { ConfigValue.Str("authorized-workspace") },
                writer = { error("read-only fixture") }))
        }
        val result = ConfigTool(mockk<Context>(), fields, sessions).executeWithContext(mapOf(
            "action" to JsonPrimitive("get"), "path" to JsonPrimitive(path)),
            AgentContext(null, null, "/authorized", null, sessionId = "main"))
        assertTrue(result is ToolResult.Success)
        assertTrue((result as ToolResult.Success).data.toString().contains("authorized-workspace"))
        verify(exactly = 1) { scoped.registerInto(any()) }
    }

    @Test fun missingStoredSessionIsNotAMainAgentEvenWhenItsDefinitionIsNull() = runBlocking {
        val sessions = mockk<SessionUseCase>()
        coEvery { sessions.getSessionById("missing") } returns null
        val fields = mockk<ConfigTeamControlFields>()
        val tool = ConfigTool(mockk<Context>(), fields, sessions)
        val result = tool.executeWithContext(mapOf("action" to JsonPrimitive("get"),
            "path" to JsonPrimitive("teams.project:6162.nodes")
        ),
        AgentContext(null, null, "/workspace", null, sessionId = "missing")
    )
        assertEquals("TEAM_DETAILS_RESTRICTED", (result as ToolResult.Error).code)
        verify { fields wasNot Called }
    }
}
