package com.aharou.feature.agent.domain.provider

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.tool.AgentTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginAIProviderTest {
    private val capabilities = PluginModelCapabilities(
        contextTokens = 64_000,
        supportsTools = true,
        supportsVision = true,
        supportsReasoning = true,
        supportsCustomTemperature = true,
    )

    @Test
    fun completeTransportsSessionModelAndHistoryAndPreservesUsage() = runBlocking {
        var received = ""
        val provider = PluginAIProvider("plugin-x:chat") { ref, request, context ->
            assertEquals("plugin-x:chat", ref)
            received = request
            assertTrue(context.contains("session-1"))
            """{"content":"plugin answer","inputTokens":11,"outputTokens":3,"cachedInputTokens":4,"stopReason":"stop"}"""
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
    fun completeRejectsToolCallThatWasNotInTheRequest() = runBlocking {
        val provider = PluginAIProvider("plugin-x:chat") { _, _, _ ->
            """{"content":"","toolCalls":[{"id":"c1","name":"writeFile","arguments":{}}]}"""
        }
        val failure = runCatching { provider.complete("", emptyList(), emptyList()) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun streamEmitsTextThenFinalAndHonoursCancellationFromCallback() = runBlocking {
        val provider = PluginAIProvider("plugin-x:chat") { _, _, _ -> """{"content":"answer"}""" }
        val chunks = provider.completeStream("", emptyList()).toList()
        assertEquals("answer", (chunks.first() as AIStreamChunk.TextDelta).text)
        assertEquals("answer", (chunks.last() as AIStreamChunk.Final).response.content)
        val cancelled = PluginAIProvider("plugin-x:chat") { _, _, _ -> throw CancellationException("cancel") }
        assertTrue(runCatching { cancelled.completeStream("", emptyList()).toList() }.exceptionOrNull() is CancellationException)
    }
}
