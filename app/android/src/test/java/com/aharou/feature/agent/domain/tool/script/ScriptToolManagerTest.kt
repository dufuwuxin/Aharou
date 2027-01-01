package com.aharou.feature.agent.domain.tool.script

import android.content.Context
import com.aharou.core.config.ConfigCollection
import com.aharou.core.config.ConfigRegistry
import com.aharou.core.config.ConfigValue
import com.aharou.feature.agent.data.ConfigScriptToolFields
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.permission.PermissionDecision
import com.aharou.feature.agent.domain.permission.PermissionRule
import com.aharou.feature.agent.domain.permission.PermissionRulesRepository
import com.aharou.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aharou.feature.agent.domain.tool.ToolRegistry
import com.aharou.feature.agent.domain.tool.custom.CustomCommandRender
import com.aharou.feature.agent.domain.tool.custom.CustomToolParameter
import com.aharou.feature.agent.domain.tool.custom.CustomToolParameterType
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScriptToolManagerTest {
    @get:Rule val temp = TemporaryFolder()
    private fun newManager(registry: ToolRegistry): ScriptToolManager {
        val context = mockk<Context>()
        every { context.filesDir } returns temp.root
        return ScriptToolManager(context, mockk(relaxed = true), registry)
    }

    @Test fun liveContextNeverRegistersAsFunctionToolAndReloadPreservesType() {
        val registry = ToolRegistry()
        val manager = newManager(registry)
        val ordinary = ScriptToolDefinition("ordinary", "Ordinary", "cat")
        val live = ordinary.copy(name = "live", type = ScriptToolType.LIVE_CONTEXT)
        manager.add(ordinary)
        manager.add(live)
        assertTrue(registry.hasTool(ordinary.toolName))
        assertFalse(registry.hasTool(live.toolName))
        val restored = newManager(ToolRegistry())
        restored.reload()
        assertEquals(listOf(ordinary, live), restored.definitions.value)
        val revision = manager.revision
        manager.update(ordinary.name, ordinary.copy(enabled = false))
        manager.update(ordinary.name, ordinary)
        assertTrue(manager.revision > revision)
        manager.update(ordinary.name, ordinary.copy(type = ScriptToolType.LIVE_CONTEXT))
        assertFalse(registry.hasTool(ordinary.toolName))
        manager.setEnabled(live.name, false)
        assertFalse(registry.hasTool(live.toolName))
    }

    @Test fun templateSchemaAndApprovalCommandUseDeclaredArguments() = runTest {
        val registry = ToolRegistry()
        val manager = newManager(registry)
        val definition = ScriptToolDefinition(
            "templated", "Run template", "printf %s {{text}}\ncat /workspace/example", templateMode = true,
            parameters = listOf(CustomToolParameter("text", CustomToolParameterType.STRING, "Text", required = true)),
        )
        manager.add(definition)
        val tool = requireNotNull(registry.getTool(definition.toolName))
        val args = mapOf("tool_title" to JsonPrimitive("Run script"), "text" to JsonPrimitive("safe value"))
        val schema = tool.toJsonSchema()
        assertEquals(false, schema["additionalProperties"])
        val properties = schema.getValue("properties") as Map<*, *>
        assertEquals("string", (properties["text"] as Map<*, *>)["type"])
        assertTrue(properties.containsKey("tool_title"))
        assertFalse(properties.containsKey("input"))
        assertEquals(listOf("tool_title", "text"), tool.toJsonSchema().getValue("required"))
        val expected = (definition.renderTemplateForExecution(mapOf("text" to JsonPrimitive("safe value"))))
            as CustomCommandRender.Success
        assertEquals("printf %s 'safe value'\ncat /workspace/example", tool.permissionCommand(args))
        assertEquals(expected.command, tool.buildPermissionRequest("call", args, "preview").summary)
        val rules = mockk<PermissionRulesRepository>()
        coEvery { rules.loadEffectiveFor(any()) } returns listOf(
            PermissionRule("Bash", "cat /workspace/example", PermissionDecision.DENY),
        )
        val policy = ToolPermissionPolicyEngine(rules, mockk(relaxed = true))
        val decision = policy.evaluate(tool, tool.name, args, AgentMode.BUILD, "/workspace")
        assertEquals(ToolPermissionPolicyEngine.Verdict.DENY, decision.verdict)

        val legacy = definition.copy(name = "legacy", templateMode = false, parameters = emptyList())
        manager.add(legacy)
        val legacyTool = requireNotNull(registry.getTool(legacy.toolName))
        val legacyArgs = mapOf("input" to buildJsonObject { put("text", JsonPrimitive("safe value")) })
        assertEquals(legacy.command, legacyTool.permissionCommand(legacyArgs))
        assertEquals(legacy.command, legacyTool.buildPermissionRequest("legacy", legacyArgs, "preview").summary)
    }

    @Test fun scopedScriptConfigCannotListReadOrRemoveAnotherRolesTool() {
        val manager = newManager(ToolRegistry())
        val script = ScriptToolDefinition("private", "Private", "printf safe")
        manager.add(script)
        val owner = com.aharou.feature.agent.domain.subagent.AgentDefinition(
            "owner", "", privateTools = listOf(script.toolName), prompt = "run")
        val scoped = ConfigRegistry.isolated()
        ConfigScriptToolFields(manager).registerInto(scoped,
            com.aharou.feature.agent.domain.subagent.RoleToolAccess(listOf(owner), null, false))
        val scripts = requireNotNull(scoped.collection("script_tools"))
        assertTrue(scripts.childIds().isEmpty())
        assertTrue(scripts.fields(script.name).isEmpty())
        assertTrue(runCatching { scripts.remove(script.name) }.isFailure)
        assertEquals(script, manager.definitions.value.single())
    }

    @Test fun templateModeAndParameterSchemaPersistThroughConfigAndReload() {
        val manager = newManager(ToolRegistry())
        manager.add(ScriptToolDefinition("templated", "Run template", "printf %s {{text}}"))
        val fields = ConfigScriptToolFields(manager)
        val collection = slot<ConfigCollection>()
        val config = mockk<ConfigRegistry>()
        every { config.register(capture(collection)) } just Runs
        fields.registerInto(config)
        val byPath = collection.captured.fields("templated").associateBy { it.path.substringAfterLast('.') }
        val parameter = CustomToolParameter("text", CustomToolParameterType.STRING, "Text", required = true)
        val parameterValue = ConfigValue.Arr(listOf(ConfigValue.Obj(mapOf(
            "name" to ConfigValue.Str(parameter.name), "type" to ConfigValue.Str("string"),
            "description" to ConfigValue.Str(parameter.description), "required" to ConfigValue.Bool(true),
        ))))
        byPath.getValue("parameters").write(parameterValue)
        byPath.getValue("template_mode").write(ConfigValue.Bool(true))
        val restored = newManager(ToolRegistry()).also { it.reload() }.definitions.value.single()
        assertTrue(restored.templateMode)
        assertEquals(listOf(parameter), restored.parameters)
        assertEquals(parameterValue, byPath.getValue("parameters").read())
        assertTrue(runCatching { byPath.getValue("parameters").write(ConfigValue.Str("[]")) }.isFailure)
        val invalidType = ConfigValue.Arr(listOf(ConfigValue.Obj(mapOf(
            "name" to ConfigValue.Str("text"), "type" to ConfigValue.Str("object"),
            "description" to ConfigValue.Str("Text"), "required" to ConfigValue.Bool(true),
        ))))
        assertTrue(runCatching { byPath.getValue("parameters").write(invalidType) }.isFailure)
    }

    @Test fun configTypeAndBoundsRoundTripThroughRealManager() {
        val manager = newManager(ToolRegistry())
        val fields = ConfigScriptToolFields(manager)
        val collection = slot<ConfigCollection>()
        val config = mockk<ConfigRegistry>()
        every { config.register(capture(collection)) } just Runs
        fields.registerInto(config)
        collection.captured.add(ConfigValue.Obj(mapOf(
            "name" to ConfigValue.Str("live"), "description" to ConfigValue.Str("Current"),
            "command" to ConfigValue.Str("cat"), "type" to ConfigValue.Str("live_context"),
            "timeout_seconds" to ConfigValue.Int(2), "output_limit" to ConfigValue.Int(32),
        )))
        val byPath = collection.captured.fields("live").associateBy { it.path.substringAfterLast('.') }
        assertEquals(ConfigValue.Str("live_context"), byPath.getValue("type").read())
        byPath.getValue("output_limit").write(ConfigValue.Int(64))
        byPath.getValue("timeout_seconds").write(ConfigValue.Int(3))
        val restored = newManager(ToolRegistry()).also { it.reload() }.definitions.value.single()
        assertEquals(64, restored.outputLimit)
        assertEquals(3, restored.timeoutSeconds)
        assertEquals(ScriptToolType.LIVE_CONTEXT, restored.type)
        byPath.getValue("type").write(ConfigValue.Str("tool"))
        assertEquals(ScriptToolType.TOOL, manager.definitions.value.single().type)
        assertTrue(runCatching { byPath.getValue("type").write(ConfigValue.Str("unknown")) }.isFailure)
        assertTrue(runCatching { byPath.getValue("output_limit").write(ConfigValue.Int(0)) }.isFailure)
    }
}
