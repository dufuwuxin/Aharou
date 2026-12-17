package com.aharou.feature.agent.domain.middleware

import android.app.Application
import com.aharou.feature.agent.data.remote.anthropic.AnthropicApi
import com.aharou.feature.agent.data.remote.openai.OpenAIApi
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.provider.AnthropicAdapter
import com.aharou.feature.agent.domain.provider.OpenAIAdapter
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.settings.domain.model.ProviderType
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@ConscryptMode(ConscryptMode.Mode.OFF)
class ProviderShortcutWireTest {
    @Test
    fun anthropicOneHour_changesOnlyExistingWireBreakpoints() = runBlocking {
        val original = capture(ProviderType.ANTHROPIC)
        val system = original.getValue("system").jsonArray
        val tools = original.getValue("tools").jsonArray
        val messages = original.getValue("messages").jsonArray
        val user = messages.last().jsonObject
        val content = user.getValue("content").jsonArray
        assertEquals(Json.parseToJsonElement("""{"type":"ephemeral"}"""), system.single().jsonObject["cache_control"])
        assertFalse(tools.first().jsonObject.containsKey("cache_control"))
        val expected = JsonObject(original + mapOf(
            "system" to JsonArray(listOf(oneHour(system.single().jsonObject))),
            "tools" to JsonArray(tools.dropLast(1) + oneHour(tools.last().jsonObject)),
            "messages" to JsonArray(messages.dropLast(1) + JsonObject(user + (
                "content" to JsonArray(content.dropLast(1) + oneHour(content.last().jsonObject))
            )))
        ))

        assertEquals(expected, capture(ProviderType.ANTHROPIC, """{"anthropicCacheOneHour":true}"""))
    }

    @Test
    fun anthropicOneHour_disabledAndUncachedRequestsStayUnchanged() = runBlocking {
        val original = capture(ProviderType.ANTHROPIC)
        for (raw in listOf(
            "{}",
            """{"anthropicCacheOneHour":false}""",
            """{"enabled":false,"anthropicCacheOneHour":true}""",
            """{"parallelToolCalls":true}"""
        )) {
            assertEquals(raw, original, capture(ProviderType.ANTHROPIC, raw))
        }
        val uncached = capture(ProviderType.ANTHROPIC, cacheBreakpoints = false)
        assertEquals(
            uncached,
            capture(ProviderType.ANTHROPIC, """{"anthropicCacheOneHour":true}""", cacheBreakpoints = false)
        )
    }

    @Test
    fun openAiParallelToolCalls_sendsBothExplicitBooleanValues() = runBlocking {
        val original = capture(ProviderType.OPENAI)
        for (value in listOf(true, false)) {
            assertEquals(
                "parallelToolCalls=$value",
                JsonObject(original + ("parallel_tool_calls" to JsonPrimitive(value))),
                capture(ProviderType.OPENAI, """{"parallelToolCalls":$value}""")
            )
        }
    }

    @Test
    fun openAiParallelToolCalls_nullDisabledAndToollessRequestsStayUnchanged() = runBlocking {
        val original = capture(ProviderType.OPENAI)
        assertFalse(original.containsKey("parallel_tool_calls"))
        for (raw in listOf(
            "{}",
            """{"parallelToolCalls":null}""",
            """{"enabled":false,"parallelToolCalls":true}""",
            """{"anthropicCacheOneHour":true}"""
        )) {
            assertEquals(raw, original, capture(ProviderType.OPENAI, raw))
        }
        val withoutTools = capture(ProviderType.OPENAI, withTools = false)
        assertFalse(withoutTools.containsKey("parallel_tool_calls"))
        for (value in listOf(true, false)) {
            assertEquals(
                withoutTools,
                capture(ProviderType.OPENAI, """{"parallelToolCalls":$value}""", withTools = false)
            )
        }
    }

    @Test
    fun openAiParallelToolCalls_userOverridesRunAfterShortcutInOrder() = runBlocking {
        val original = capture(ProviderType.OPENAI)
        val cases = listOf(
            """{"parallelToolCalls":true,"paramOverrides":[{"path":"parallel_tool_calls","op":"REMOVE"}]}""" to null,
            """{"parallelToolCalls":true,"paramOverrides":[{"path":"parallel_tool_calls","value":false}]}""" to false,
            (
                """{"parallelToolCalls":true,""" +
                """"paramOverrides":[{"path":"parallel_tool_calls","value":false}""" +
                """,{"path":"parallel_tool_calls","value":true}]}"""
            ) to true,
            (
                """{"parallelToolCalls":true,""" +
                """"paramOverrides":[{"path":"parallel_tool_calls","value":false}""" +
                """,{"path":"parallel_tool_calls","op":"REMOVE"}]}"""
            ) to null,
            (
                """{"parallelToolCalls":false,""" +
                """"paramOverrides":[{"path":"parallel_tool_calls","op":"REMOVE"}""" +
                """,{"path":"parallel_tool_calls","value":true}]}"""
            ) to true,
            (
                """{"parallelToolCalls":true,""" +
                """"paramOverrides":[{"path":"parallel_tool_calls","op":"SET",""" +
                """"value":false,"whenProvider":"ANTHROPIC"}]}"""
            ) to true,
            (
                """{"parallelToolCalls":true,""" +
                """"paramOverrides":[{"path":"parallel_tool_calls","op":"REMOVE",""" +
                """"whenModel":"unmatched-model"}]}"""
            ) to true
        )
        for ((raw, value) in cases) {
            val expected = if (value == null) original else JsonObject(original + ("parallel_tool_calls" to
                JsonPrimitive(value)))
            assertEquals(raw, expected, capture(ProviderType.OPENAI, raw))
        }
    }

    @Test
    fun openAiParallelToolCalls_preservesProtectedWireFields() = runBlocking {
        val original = capture(ProviderType.OPENAI)
        val raw =
            (
            """{"parallelToolCalls":true,"paramOverrides":[{"path":"model",""" +
            """"value":"changed"},{"path":"tools","value":[]},""" +
            """{"path":"stream","value":true}]}"""
        )
        assertEquals(
            JsonObject(original + ("parallel_tool_calls" to JsonPrimitive(true))),
            capture(ProviderType.OPENAI, raw)
        )
    }

    private fun oneHour(block: JsonObject): JsonObject = JsonObject(block + (
        "cache_control" to JsonObject(block.getValue("cache_control").jsonObject + ("ttl" to JsonPrimitive("1h")))
    ))

    private suspend fun capture(
        type: ProviderType,
        rawConfig: String = "{}",
        withTools: Boolean = true,
        cacheBreakpoints: Boolean = true
    ): JsonObject = MockWebServer().use { server ->
        val response = when (type) {
            ProviderType.ANTHROPIC ->
                (
                """{"id":"msg_fixture","type":"message","role":"assistant",""" +
                """"model":"claude-3-5-sonnet-20241022",""" +
                """"content":[{"type":"text","text":"ok"}],""" +
                """"stop_reason":"end_turn","usage":{"input_tokens":1,""" +
                """"output_tokens":1}}"""
            )
            ProviderType.OPENAI ->
                (
                """{"id":"chat_fixture","object":"chat.completion","created":0,""" +
                """"model":"gpt-4-turbo","choices":[{"index":0,""" +
                """"message":{"role":"assistant","content":"ok"},""" +
                """"finish_reason":"stop"}],"usage":{"prompt_tokens":1,""" +
                """"completion_tokens":1,"total_tokens":2}}"""
            )
            else -> error("Unsupported fixture provider: $type")
        }
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(response))
        val client = OkHttpClient.Builder()
            .connectionSpecs(listOf(ConnectionSpec.CLEARTEXT))
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
        try {
            val retrofit = Retrofit.Builder()
                .baseUrl(server.url("/"))
                .client(client)
                .addConverterFactory(GsonConverterFactory.create())
                .build()
            val provider: AIProvider = when (type) {
                ProviderType.ANTHROPIC -> AnthropicAdapter(retrofit.create(AnthropicApi::class.java)).apply {
                    cacheBreakpointsEnabled = cacheBreakpoints
                }
                ProviderType.OPENAI -> OpenAIAdapter(retrofit.create(OpenAIApi::class.java))
            }
            provider.baseUrl = server.url("/").toString()
            provider.maxNetworkRetries = 0
            applyProviderParamOverrides(rawConfig, "wire-fixture", type.name, provider.model, provider)
            val tools = if (!withTools) emptyList() else listOf("readFile", "writeFile").map { name ->
                mockk<AgentTool>().also { tool ->
                    every { tool.name } returns name
                    every { tool.description } returns "测试工具"
                    every { tool.toJsonSchema() } returns mapOf(
                        "type" to "object",
                        "properties" to mapOf("cache_control" to mapOf("type" to "object",
                            "default" to mapOf("type" to "ephemeral")))
                    )
                }
            }
            val input = Json.parseToJsonElement(
                (
                """{"cache_control":{"type":"ephemeral"},""" +
                """"nested":{"cache_control":{"type":"ephemeral","ttl":"5m"}},""" +
                """"text":"原始输入"}"""
            )).jsonObject
            provider.complete(
                "固定系统提示",
                listOf(
                    AgentMessage.UserMessage(content = "初始文本"),
                    AgentMessage.AssistantMessage(
                        content = "原始回答",
                        reasoning = "原始思考",
                        signature = "sig-preserved",
                        thinkingBlocksJson =
                            (
                            """[{"type":"thinking","thinking":"原始思考",""" +
                            """"signature":"sig-preserved"},{"type":"redacted_thinking",""" +
                            """"data":"opaque-preserved"}]"""
                        ),
                        toolCalls = listOf(ToolCall("call_fixture", "readFile", input))
                    ),
                    AgentMessage.ToolResultMessage(id = "call_fixture", toolName = "readFile", result = "原始工具结果"),
                    AgentMessage.UserMessage(content = "末尾文本")
                ),
                tools,
                null
            )
            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull("Provider must send an HTTP request", request)
            assertEquals("POST", request!!.method)
            assertEquals(if (type == ProviderType.ANTHROPIC) "/v1/messages" else "/v1/chat/completions", request.path)
            Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }
}
