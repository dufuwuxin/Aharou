package com.aharou.feature.plugin

import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.tool.ToolRegistry
import com.aharou.feature.plugin.domain.model.HostRuntimeSpec
import com.aharou.feature.plugin.domain.model.PluginManifest
import com.aharou.feature.plugin.runtime.HostPluginBridge
import com.aharou.feature.plugin.runtime.HostPluginLoader
import com.aharou.feature.plugin.runtime.HostPluginRuntime
import com.aharou.plugin.api.AharouPlugin
import dagger.Lazy
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HostPluginScopedHooksTest {
    @get:Rule val temp = TemporaryFolder()
    private val registry = ToolRegistry()
    private val loader = mockk<HostPluginLoader>()
    private val bridge = mockk<HostPluginBridge>(relaxed = true)
    private val runtime = HostPluginRuntime(loader, Lazy { bridge }, Lazy { registry })
    private val plugin = HookPlugin()
    private val request = """{ "messages": [], "model": "fixture-model" }"""
    private val event = """{ "type": "text", "text": "original" }"""

    private fun manifest(mode: String = "SCOPED") = PluginManifest(
        id = "fixture",
        name = "Fixture",
        permissions = if (mode == "SCOPED") listOf("CONTEXT_INJECTION", "MODEL_HOOKS") else emptyList(),
        hostRuntime = HostRuntimeSpec("dex", "example.Plugin", "classes.dex", capabilityMode = mode),
    )

    @Test fun scopedPluginWithoutGrantsSkipsAllHooksAndPreservesInputs() = runBlocking {
        every { loader.load(any(), any()) } returns plugin
        runtime.load(manifest(), temp.root)
        try {
            assertTrue(runtime.isLoaded("fixture"))
            val context = AgentContext(null, null, temp.root.path, null)
            assertEquals("native", runtime.onContext(context, "native"))
            assertEquals(request, runtime.onModelRequest(request))
            assertEquals(event, runtime.onModelEvent(event))
            assertEquals(listOf(0, 0, 0), plugin.calls)
        } finally {
            runtime.unload("fixture")
        }
        Unit
    }

    @Test fun scopedContextInjectionGrantOnlyChangesSystemPrompt() = runBlocking {
        every { loader.load(any(), any()) } returns plugin
        runtime.load(manifest(), temp.root, setOf("CONTEXT_INJECTION"))
        try {
            assertTrue(runtime.isLoaded("fixture"))
            val context = AgentContext(null, null, temp.root.path, null)
            assertEquals("native_context_hook", runtime.onContext(context, "native"))
            assertEquals(request, runtime.onModelRequest(request))
            assertEquals(event, runtime.onModelEvent(event))
            assertEquals(listOf(1, 0, 0), plugin.calls)
        } finally {
            runtime.unload("fixture")
        }
        Unit
    }

    @Test fun scopedModelHooksGrantOnlyChangesModelRequestAndEvent() = runBlocking {
        every { loader.load(any(), any()) } returns plugin
        runtime.load(manifest(), temp.root, setOf("MODEL_HOOKS"))
        try {
            assertTrue(runtime.isLoaded("fixture"))
            val context = AgentContext(null, null, temp.root.path, null)
            assertEquals("native", runtime.onContext(context, "native"))
            assertEquals(
                Json.parseToJsonElement("""{"messages":[],"model":"fixture-model","requestHook":true}"""),
                Json.parseToJsonElement(runtime.onModelRequest(request)),
            )
            assertEquals(
                Json.parseToJsonElement("""{"type":"text","text":"original","eventHook":true}"""),
                Json.parseToJsonElement(runtime.onModelEvent(event)),
            )
            assertEquals(listOf(0, 1, 1), plugin.calls)
        } finally {
            runtime.unload("fixture")
        }
        Unit
    }

    @Test fun legacyPluginWithoutDeclarationsOrGrantsRetainsAllHooks() = runBlocking {
        every { loader.load(any(), any()) } returns plugin
        runtime.load(manifest("legacy"), temp.root)
        try {
            assertTrue(runtime.isLoaded("fixture"))
            val context = AgentContext(null, null, temp.root.path, null)
            assertEquals("native_context_hook", runtime.onContext(context, "native"))
            assertEquals(
                Json.parseToJsonElement("""{"messages":[],"model":"fixture-model","requestHook":true}"""),
                Json.parseToJsonElement(runtime.onModelRequest(request)),
            )
            assertEquals(
                Json.parseToJsonElement("""{"type":"text","text":"original","eventHook":true}"""),
                Json.parseToJsonElement(runtime.onModelEvent(event)),
            )
            assertEquals(listOf(1, 1, 1), plugin.calls)
        } finally {
            runtime.unload("fixture")
        }
        Unit
    }

    private class HookPlugin : AharouPlugin {
        private var contextCalls = 0
        private var requestCalls = 0
        private var eventCalls = 0
        val calls: List<Int> get() = listOf(contextCalls, requestCalls, eventCalls)

        override fun onContext(contextJson: String): String {
            contextCalls++
            val input = Json.parseToJsonElement(contextJson).jsonObject
            val prompt = input.getValue("systemPrompt").jsonPrimitive.content
            return JsonObject(input + ("systemPrompt" to JsonPrimitive(prompt + "_context_hook"))).toString()
        }

        override fun onModelRequest(requestJson: String): String {
            requestCalls++
            val input = Json.parseToJsonElement(requestJson).jsonObject
            return JsonObject(input + ("requestHook" to JsonPrimitive(true))).toString()
        }

        override fun onModelEvent(eventJson: String): String {
            eventCalls++
            val input = Json.parseToJsonElement(eventJson).jsonObject
            return JsonObject(input + ("eventHook" to JsonPrimitive(true))).toString()
        }
    }
}
