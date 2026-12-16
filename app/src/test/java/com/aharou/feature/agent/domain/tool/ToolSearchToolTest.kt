package com.aharou.feature.agent.domain.tool

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.model.AgentContext
import dagger.Lazy
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ToolSearchToolTest {
    private val registry = ToolRegistry()
    private val tool = ToolSearchTool(Lazy { registry })
    private val context = AgentContext(null, null, "/workspace", null, sessionId = "a")

    @Before fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } returns Unit
        registry.register("code_structure", object : AgentTool() {
            override val name = "code_structure"
            override val description = "Kotlin Rust Python symbols repo map"
            override val parameters = emptyMap<String, ToolParameter>()
            override val deferredLoading = true
        })
        registry.bindDiscoveryTools(registry.getAvailableTools(), context)
    }

    @After fun tearDown() { unmockkObject(FileLogger) }

    @Test fun discoveryActivatesOnlyTheCallingSessionWorkspace() = runTest {
        val result = tool.executeWithContext(mapOf("query" to JsonPrimitive("Kotlin symbols")), context)
        assertTrue(result is ToolResult.Success)
        assertTrue(registry.isActivated("code_structure", context))
        assertFalse(registry.isActivated("code_structure", context.copy(sessionId = "b")))
        assertFalse(registry.isActivated("code_structure", context.copy(projectRoot = "/other")))
    }

    @Test fun exactToolNameActivatesOnlyThatToolEvenWithSubstringMatches() = runTest {
        val others = (1..11).map { index -> object : AgentTool() {
            override val name = "code_structure_extra_$index"
            override val description = "related fixture"
            override val parameters = emptyMap<String, ToolParameter>()
        } }
        val allowed = others + registry.getAvailableTools()
        registry.bindDiscoveryTools(allowed, context)
        val result = tool.executeWithContext(mapOf("query" to JsonPrimitive("code_structure")), context)
        assertTrue(result is ToolResult.Success)
        val requested = registry.requestTools(allowed, context).map { it.name }.toSet()
        assertTrue(requested.contains("code_structure"))
        assertTrue(others.none { it.name in requested })
    }

    @Test fun unmatchedQueriesDoNotActivateAnything() = runTest {
        tool.executeWithContext(mapOf("query" to JsonPrimitive("unmatched")), context)
        assertFalse(registry.isActivated("code_structure", context))
    }
    @Test fun ordinaryToolDiscoveryEnablesTheNextRequestInTheSameTurnOnly() = runTest {
        val ordinary = object : AgentTool() {
            override val name = "project_tasks"
            override val description = "project task management"
            override val parameters = emptyMap<String, ToolParameter>()
        }
        registry.register(ordinary.name, ordinary)
        val allowed = registry.getAvailableTools()
        registry.bindDiscoveryTools(allowed, context)
        assertFalse(registry.requestTools(allowed, context).contains(ordinary))
        val result = tool.executeWithContext(mapOf("query" to JsonPrimitive("project_tasks")), context)
        assertTrue((result as ToolResult.Success).data.toString().contains("project_tasks"))
        assertTrue(registry.requestTools(allowed, context).contains(ordinary))
        assertFalse(registry.requestTools(allowed, context.copy(sessionId = "b")).contains(ordinary))
    }

    @Test fun largeSchemaIsNeverPresentedAsTruncatedJson() = runTest {
        val large = object : AgentTool() {
            override val name = "large_schema"
            override val description = "large parameter schema fixture"
            override val parameters = mapOf("required_tail" to ToolParameter(
                "required_tail", ParameterType.STRING, "parameter ".repeat(200), true))
        }
        registry.register(large.name, large)
        registry.bindDiscoveryTools(registry.getAvailableTools(), context)
        val result = tool.executeWithContext(mapOf("query" to JsonPrimitive(large.name)), context) as ToolResult.Success
        val text = result.data.toString()
        assertFalse(text.contains("参数 schema："))
        assertTrue(text.contains("完整参数"))
        val activated = registry.requestTools(registry.getAvailableTools(), context).single { it.name == large.name }
        assertEquals(large.toJsonSchema(), activated.toJsonSchema())
        assertTrue(activated.parameters.getValue("required_tail").required)
        assertFalse(registry.isActivated(large.name, context.copy(sessionId = "other")))
    }

    @Test fun searchCannotDiscoverOrActivateToolsOutsideTheAllowedSnapshot() = runTest {
        registry.bindDiscoveryTools(emptyList(), context)
        tool.executeWithContext(mapOf("query" to JsonPrimitive("code_structure")), context)
        assertFalse(registry.isActivated("code_structure", context))
    }

    @Test fun emptyQueryListsPagesWithoutActivatingAnySchema() = runTest {
        val allowed = (0..11).map { index -> object : AgentTool() {
            override val name = "tool-$index"
            override val description = "tool description $index"
            override val parameters = emptyMap<String, ToolParameter>()
        } }
        registry.bindDiscoveryTools(allowed, context)
        val first = tool.executeWithContext(emptyMap(), context) as ToolResult.Success
        assertTrue(first.data.toString().contains("offset=10"))
        assertTrue(allowed.none { registry.isActivated(it.name, context) })
        val next = tool.executeWithContext(mapOf("offset" to JsonPrimitive(10)), context) as ToolResult.Success
        assertTrue(next.data.toString().contains("tool-11"))
        assertFalse(next.data.toString().contains("tool-0:"))
        assertTrue(allowed.none { registry.isActivated(it.name, context) })
        assertEquals(
            "INVALID_ARGS",
            (
                tool.executeWithContext(
                    mapOf("offset" to JsonPrimitive(-1)),
                    context
                ) as ToolResult.Error
                ).code
        )
    }

}
