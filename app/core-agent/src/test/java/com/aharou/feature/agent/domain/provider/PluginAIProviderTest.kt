package com.aharou.feature.agent.domain.provider

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ToolCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginAIProviderTest {
    private val capabilities = PluginModelCapabilities(
        contextTokens = 64_000,
        maxOutputTokens = 8192,
        supportsTools = true,
        supportsVision = true,
        supportsReasoning = true,
        supportsCustomTemperature = true,
    )

    @Test
    fun completeTransportsSessionModelAndHistoryAndPreservesUsage() = runBlocking {
        var received = ""
        val provider = PluginAIProvider("plugin-x:chat", capabilities) { ref, request, context ->
            assertEquals("plugin-x:chat", ref)
            received = request
            assertTrue(context.contains("session-1"))
            flowOf("""{"type":"text","text":"plugin answer"}""",
                (
                    """{"type":"final","response":{"content":"plugin answer",""" +
                    """"inputTokens":11,"outputTokens":3,"cachedInputTokens":4,""" +
                    """"stopReason":"stop"}}"""
                ))
        }.apply { model = "model-a"; providerId = "saved-provider"; logSessionId = "session-1" }
        val response = provider.complete("system", listOf(AgentMessage.UserMessage(content = "hello")))
        val request = Json.parseToJsonElement(received).jsonObject
        assertEquals("plugin-x:chat", request["providerId"]!!.jsonPrimitive.content)
        assertEquals("model-a", request["model"]!!.jsonPrimitive.content)
        assertEquals("hello", request["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals("plugin answer", response.content)
        assertEquals(11, response.inputTokens)
        assertEquals(3, response.outputTokens)
        assertEquals(4, response.cachedInputTokens)
    }

    @Test
    fun privateStateCrossesPluginBoundaryOnlyForMatchingPluginIdentity() = runBlocking {
        val endpoint = "https://plugin.example/receiver"
        val sourceOrigin = requireNotNull(
            privateStateOrigin("plugin-x:chat", endpoint, "model-a", "plugin")
        )
        val history = listOf(
            AgentMessage.UserMessage(content = "question"),
            AgentMessage.AssistantMessage(
                id = "assistant-1",
                content = "public answer",
                toolCalls = listOf(ToolCall("call-1", "lookup", emptyMap())),
                reasoning = "private reasoning",
                signature = "private signature",
                thinkingBlocksJson = "private snapshot",
                privateStateOrigin = sourceOrigin,
            ),
            AgentMessage.ToolResultMessage(id = "call-1", toolName = "lookup", result = "public result"),
        )

        suspend fun call(
            providerRef: String,
            checkRequest: (JsonObject) -> Unit,
        ): AIResponse {
            val provider = PluginAIProvider(providerRef, capabilities) { _, request, _ ->
                checkRequest(Json.parseToJsonElement(request).jsonObject)
                flowOf(
                    """
                    {
                      "type": "final",
                      "response": {
                        "content": "done",
                        "reasoning": "new private",
                        "signature": "new signature",
                        "thinkingBlocksJson": "new snapshot"
                      }
                    }
                    """.trimIndent()
                )
            }.apply { model = "model-a"; baseUrl = endpoint }
            return provider.complete("system", history)
        }

        val sameOriginResponse = call("plugin-x:chat") { request ->
            val messages = request["messages"]!!.jsonArray
            val assistant = messages[1].jsonObject
            assertEquals("public answer", assistant["content"]!!.jsonPrimitive.content)
            assertEquals("private reasoning", assistant["reasoning"]!!.jsonPrimitive.content)
            assertEquals("private signature", assistant["signature"]!!.jsonPrimitive.content)
            assertEquals("private snapshot", assistant["thinkingBlocksJson"]!!.jsonPrimitive.content)
            assertTrue("privateStateOrigin" !in assistant)
            val toolCallId = assistant["toolCalls"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content
            val toolResultCallId = messages[2].jsonObject["toolCallId"]!!.jsonPrimitive.content
            assertEquals("call-1", toolCallId)
            assertEquals("call-1", toolResultCallId)
        }
        assertEquals(sourceOrigin, sameOriginResponse.privateStateOrigin)

        val changedPluginResponse = call("plugin-x:other") { request ->
            val messages = request["messages"]!!.jsonArray
            val assistant = messages[1].jsonObject
            assertEquals("public answer", assistant["content"]!!.jsonPrimitive.content)
            assertEquals("", assistant["reasoning"]?.jsonPrimitive?.content.orEmpty())
            assertEquals("", assistant["signature"]?.jsonPrimitive?.content.orEmpty())
            assertEquals("", assistant["thinkingBlocksJson"]?.jsonPrimitive?.content.orEmpty())
            assertTrue("privateStateOrigin" !in assistant)
            val toolCallId = assistant["toolCalls"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content
            val toolResultCallId = messages[2].jsonObject["toolCallId"]!!.jsonPrimitive.content
            assertEquals("call-1", toolCallId)
            assertEquals("call-1", toolResultCallId)
        }
        assertEquals(
            privateStateOrigin("plugin-x:other", endpoint, "model-a", "plugin"),
            changedPluginResponse.privateStateOrigin
        )
    }

    @Test
    fun providerStreamCannotEmitEventsAfterFinalResponse() = runBlocking {
        val provider = PluginAIProvider("plugin-x:chat", capabilities) { _, _, _ ->
            flowOf("""{"type":"final","response":{"content":"done"}}""",
                """{"type":"text","text":"late"}""")
        }
        val failure = runCatching { provider.completeStream("", emptyList()).toList() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
    }

    @Test
    fun providerStreamErrorEventFailsWithoutInventingFinalResponse() = runBlocking {
        val provider = PluginAIProvider("plugin-x:chat", capabilities) { _, _, _ ->
            flowOf("""{"type":"error","message":"upstream denied"}""")
        }
        val failure = runCatching { provider.completeStream("", emptyList()).toList() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertTrue(failure?.message.orEmpty().contains("upstream denied"))
    }

    @Test
    fun completeRejectsToolCallThatWasNotInTheRequest() = runBlocking {
        val provider = PluginAIProvider("plugin-x:chat", capabilities) { _, _, _ ->
            flowOf((
                """{"type":"final","response":{"content":"",""" +
                """"toolCalls":[{"id":"c1","name":"writeFile","arguments":{}}]}}"""
            ))
        }
        val failure = runCatching { provider.complete("", emptyList(), emptyList()) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun streamEmitsTextThenFinalAndHonoursCancellationFromCallback() = runBlocking {
        val provider = PluginAIProvider("plugin-x:chat", capabilities) { _, _, _ ->
            flowOf("""{"type":"text","text":"ans"}""", """{"type":"text","text":"wer"}""",
                """{"type":"final","response":{"content":"answer"}}""")
        }
        val chunks = provider.completeStream("", emptyList()).toList()
        assertEquals("ans", (chunks[0] as AIStreamChunk.TextDelta).text)
        assertEquals("wer", (chunks[1] as AIStreamChunk.TextDelta).text)
        assertEquals("answer", (chunks.last() as AIStreamChunk.Final).response.content)
        val cancelled = PluginAIProvider("plugin-x:chat", capabilities) { _, _, _ ->
            throw CancellationException("cancel")
        }
        assertTrue(
            runCatching {
                cancelled.completeStream("", emptyList()).toList()
            }.exceptionOrNull() is CancellationException
        )
    }
}
