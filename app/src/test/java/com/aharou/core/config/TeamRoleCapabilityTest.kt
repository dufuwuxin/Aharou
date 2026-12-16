package com.aharou.core.config

import com.aharou.feature.agent.data.ConfigTeamControlFields
import com.aharou.feature.agent.data.ConfigTeamRoleFields
import com.aharou.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aharou.feature.agent.domain.subagent.AgentDefinitionScope
import com.aharou.feature.agent.domain.subagent.AgentTeamForm
import com.aharou.feature.agent.domain.subagent.AgentTeamParser
import com.aharou.feature.agent.domain.subagent.AgentTeamRepository
import com.aharou.feature.agent.domain.subagent.AgentTeamStageForm
import com.aharou.feature.agent.domain.subagent.AgentTeamTaskForm
import com.aharou.feature.agent.domain.subagent.GlobalDirectoryAgentSource
import com.aharou.feature.agent.domain.subagent.ProjectDirectoryAgentSource
import com.aharou.feature.agent.domain.subagent.TeamMemberRef
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.config.teamCapabilityRequest
import com.aharou.feature.agent.domain.teamworkflow.TeamWorkflowRepository
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.testutil.TestFileAccessProvider
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TeamRoleCapabilityTest {
    @After fun revoke() { TeamEditCapability.revoke() }

    @Test fun scopedCrudPersistsReparsesRejectsStaleAndReferencedDeletion() {
        val sandbox = Files.createTempDirectory("role-capability").toFile()
        try {
            fun backend(root: File): FileAccessProvider {
                val delegate = TestFileAccessProvider()
                fun path(value: String) = File(root, value.removePrefix("~/")).path
                return mockk<FileAccessProvider>(relaxed = true).also { access ->
                    every { access.checked() } returns access
                    every { access.isDirectory(any()) } answers { delegate.isDirectory(path(firstArg())) }
                    every { access.isFile(any()) } answers { delegate.isFile(path(firstArg())) }
                    every { access.exists(any()) } answers { delegate.exists(path(firstArg())) }
                    every { access.listFiles(any()) } answers { delegate.listFiles(path(firstArg())) }
                    every { access.readFile(any()) } answers { delegate.readFile(path(firstArg())) }
                    every { access.writeFile(any(), any(), any(), any()) } answers {
                        delegate.writeFile(path(firstArg()), arg(1), arg(2), arg(3))
                    }
                    every { access.delete(any()) } answers { delegate.delete(path(firstArg())) }
                }
            }
            val a = backend(File(sandbox, "a"))
            val b = backend(File(sandbox, "b"))
            every { b.forWorkspace("/a") } returns a
            val repo =
                AgentDefinitionRepository(
                    GlobalDirectoryAgentSource(b),
                    ProjectDirectoryAgentSource(b),
                    mockk(relaxed = true),
                    b
                )
            val teams = AgentTeamRepository(b)
            val workflows = TeamWorkflowRepository(b, teams)
            val controls = ConfigTeamControlFields(teams, workflows)
            val roles = ConfigTeamRoleFields(repo, b)
            val base = TeamEditCapability.issue("/a")
            fun request(action: String, path: String, value: String? = null) =
                teamCapabilityRequest(
                    mockk(),
                    action,
                    TeamEditCapability.childAddress(base, path),
                    value,
                    "/a",
                    controls,
                    roles
                )
            fun read(path: String) = (request("get", path) as ToolResult.Success).data.jsonObject
            fun envelope(revision: JsonElement, value: JsonElement) = buildJsonObject {
                put("expectedRevision", revision); put("value", value)
            }.toString()
            val collection = read("roles")
            val form = buildJsonObject {
                put("name", "Fixture"); put("description", "role"); put("prompt", "original prompt")
                put("providerId", "provider"); put("model", "model"); put("reasoningEffort", "high"); put("mode",
                    "AUTO")
                put("allowedTools", buildJsonArray { add("readFile") }); put("disallowedTools",
                    buildJsonArray { add("Bash") })
                put("skills", buildJsonArray {}); put("inject", buildJsonArray { add("memory") })
                put("tags", buildJsonArray { add("fixture") }); put("keywordInjections", buildJsonArray {
                    add(buildJsonObject { put("keywords", buildJsonArray { add("test") }); put("injectContent",
                        "content") })
                })
            }
            val unknown = buildJsonObject { put("scope", "unknown"); put("form", form) }
            assertTrue(request("add", "roles", envelope(collection.getValue("revision"), unknown)) is ToolResult.Error)
            val legacyForm = JsonObject(form + ("mode" to JsonPrimitive("ALLOW")))
            val legacyCreate = buildJsonObject { put("scope", "project"); put("form", legacyForm) }
            assertTrue(
                request(
                    "add",
                    "roles",
                    envelope(collection.getValue("revision"), legacyCreate)
                ) is ToolResult.Error
            )
            val global = buildJsonObject { put("scope", "global"); put("form", form) }
            assertTrue(request("add", "roles", envelope(collection.getValue("revision"), global)) is ToolResult.Success)
            val legacyRole = repo.forWorkspace("/a").listInScope(AgentDefinitionScope.GLOBAL).single()
            assertEquals("Fixture", legacyRole.name)
            assertTrue(legacyRole.allowedAgents.isEmpty())
            val removeGlobal = buildJsonObject { put("id", "global:46697874757265") }
            assertTrue(
                request(
                    "remove",
                    "roles",
                    envelope(read("roles").getValue("revision"), removeGlobal)
                ) is ToolResult.Success
            )
            val allowedAgents = buildJsonArray { add("Mobile App Builder"); add("Code Reviewer") }
            val add = buildJsonObject { put("scope", "project"); put("form",
                JsonObject(form + ("allowedAgents" to allowedAgents))) }
            assertTrue(request("add", "roles", envelope(read("roles").getValue("revision"), add)) is ToolResult.Success)
            val field = "roles.project:46697874757265.form"
            val before = read(field)
            val changed = JsonObject(legacyForm + ("prompt" to JsonPrimitive("updated prompt")))
            val invalidAllowedAgents =
                JsonObject(
                    before.getValue("value").jsonObject + (
                        "allowedAgents" to buildJsonArray {
                add("Code Reviewer"); add(" ")
            }))
            assertTrue(
                request(
                    "set",
                    field,
                    envelope(before.getValue("revision"), invalidAllowedAgents)
                ) is ToolResult.Error
            )
            val update = envelope(before.getValue("revision"), changed)
            assertTrue(request("set", field, update) is ToolResult.Success)
            assertTrue(request("set", field, update) is ToolResult.Error)
            assertTrue(request("set", field, "{\"value\":$changed}") is ToolResult.Error)
            val parsed = repo.forWorkspace("/a").listInScope(AgentDefinitionScope.PROJECT).single()
            assertEquals("updated prompt", parsed.prompt)
            assertEquals("AUTO", parsed.mode?.name)
            assertEquals("AUTO", read(field).getValue("value").jsonObject.getValue("mode").jsonPrimitive.content)
            assertEquals(listOf("readFile"), parsed.allowedTools)
            assertEquals(listOf("Mobile App Builder", "Code Reviewer"), parsed.allowedAgents)
            assertEquals(allowedAgents, read(field).getValue("value").jsonObject.getValue("allowedAgents"))
            assertEquals(listOf("fixture"), parsed.tags)
            assertEquals("content", parsed.keywordInjections.single().injectContent)
            assertTrue(repo.listAll().isEmpty())
            val callerForm = JsonObject(form + mapOf(
                "name" to JsonPrimitive("Caller"), "allowedAgents" to buildJsonArray { add("Fixture") }
            ))
            val addCaller = buildJsonObject { put("scope", "project"); put("form", callerForm) }
            assertTrue(
                request(
                    "add",
                    "roles",
                    envelope(read("roles").getValue("revision"), addCaller)
                ) is ToolResult.Success
            )
            val globalCaller = buildJsonObject { put("scope", "global"); put("form", callerForm) }
            assertTrue(
                request(
                    "add",
                    "roles",
                    envelope(read("roles").getValue("revision"), globalCaller)
                ) is ToolResult.Success
            )
            assertTrue(
                teamCapabilityRequest(
                    mockk(),
                    "get",
                    TeamEditCapability.childAddress(base, field),
                    null,
                    "/b",
                    controls,
                    roles
                ) is ToolResult.Error
            )
            val teamFile = File(sandbox, "a/workspace/.aharou/teams/references.md")
            checkNotNull(teamFile.parentFile).mkdirs()
            teamFile.writeText(AgentTeamParser.serialize(AgentTeamForm(name = "Ref", admins = listOf("Fixture"),
                members = listOf(TeamMemberRef("Fixture")), stages = listOf(AgentTeamStageForm(title = "Work",
                    members = listOf("Fixture"),
                    tasks = listOf(AgentTeamTaskForm(agent = "Fixture", prompt = "Run"))
                )
            )
        )
    )
)
            val remove = buildJsonObject { put("id", "project:46697874757265") }
            assertTrue(request("remove", "roles", envelope(read("roles").getValue("revision"),
                remove)) is ToolResult.Error)
            val renamed = JsonObject(changed + ("name" to JsonPrimitive("Renamed")))
            assertTrue(request("set", field, envelope(read(field).getValue("revision"), renamed)) is ToolResult.Error)
            assertTrue(teamFile.delete())
            assertTrue(request("remove", "roles", envelope(read("roles").getValue("revision"),
                remove)) is ToolResult.Error)
            val removeCaller = buildJsonObject { put("id", "project:43616c6c6572") }
            assertTrue(
                request(
                    "remove",
                    "roles",
                    envelope(read("roles").getValue("revision"), removeCaller)
                ) is ToolResult.Success
            )
            assertTrue(request("remove", "roles", envelope(read("roles").getValue("revision"),
                remove)) is ToolResult.Error)
            val removeGlobalCaller = buildJsonObject { put("id", "global:43616c6c6572") }
            assertTrue(
                request(
                    "remove",
                    "roles",
                    envelope(read("roles").getValue("revision"), removeGlobalCaller)
                ) is ToolResult.Success
            )
            assertTrue(
                request(
                    "remove",
                    "roles",
                    envelope(read("roles").getValue("revision"), remove)
                ) is ToolResult.Success
            )
            assertTrue(repo.forWorkspace("/a").listAll().isEmpty())
            TeamEditCapability.revoke()
            assertTrue(request("get", "roles") is ToolResult.Error)
        } finally { sandbox.deleteRecursively() }
    }

    @Test fun creationAndDeletionCollectionsAreEnabledWhileExistingEditsStayCapabilityGated() {
        val teams = mockk<AgentTeamRepository>(relaxed = true)
        val workflows = mockk<TeamWorkflowRepository>(relaxed = true)
        val roles = mockk<AgentDefinitionRepository>(relaxed = true)
        val access = mockk<com.aharou.feature.workspace.domain.FileAccessProvider>(relaxed = true)
        val teamRegistry = ConfigRegistry.isolated()
        ConfigTeamControlFields(teams, workflows).registerInto(teamRegistry)
        assertTrue(teamRegistry.collection("teams")!!.addable)
        assertTrue(teamRegistry.collection("teams")!!.removable)
        val roleRegistry = ConfigRegistry.isolated()
        ConfigTeamRoleFields(roles, access).registerInto(roleRegistry)
        assertTrue(roleRegistry.collection("roles")!!.addable)
        assertTrue(roleRegistry.collection("roles")!!.removable)
        assertFalse(TeamEditCapability.allowed("teams"))
        assertTrue(TeamEditCapability.allowed("roles.global:61.form"))
    }

}
