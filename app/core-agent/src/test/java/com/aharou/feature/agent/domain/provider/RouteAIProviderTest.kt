package com.aharou.feature.agent.domain.provider

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ToolCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class RouteAIProviderTest {
    @Test fun eachRequestIncludingToolContinuationResolvesAgain() = runBlocking {
        val calls = mutableListOf<String>()
        var slot = 0
        var firstACall = true
        val a = fake("a") {
            calls += "a"
            emit(AIStreamChunk.Final(AIResponse("a", toolCalls = if (firstACall) {
                firstACall = false
                listOf(ToolCall("tool-1", "probe", emptyMap()))
            } else emptyList())))
        }
        val b = fake("b") { calls += "b"; emit(AIStreamChunk.Final(AIResponse("b"))) }
        val members = listOf(a, b)
        val provider = RequestRoutingAIProvider(a) {
            RequestRoute(members[slot % members.size]) { slot++ }
        }
        val assistant = AgentMessage.AssistantMessage(
            content = "",
            toolCalls = listOf(ToolCall("tool-1", "probe", emptyMap()))
        )
        provider.completeStream("", emptyList(), emptyList(), null).toList()
        provider.completeStream(
            "",
            listOf(assistant, AgentMessage.ToolResultMessage(toolName = "probe", result = "ok")),
            emptyList(),
            null
        ).toList()
        provider.completeStream(
            "",
            listOf(
                assistant,
                AgentMessage.ToolResultMessage(toolName = "probe", result = "ok"),
                AgentMessage.AssistantMessage(content = "b")
            ),
            emptyList(),
            null
        ).toList()
        assertEquals(listOf("a", "b", "a"), calls)
        assertEquals(3, slot)
    }

    @Test fun raceWinnerKeepsLeafPrivateStateOrigin() = runBlocking {
        val primary = fake("route-primary") {
            kotlinx.coroutines.delay(100)
            emit(AIStreamChunk.Final(AIResponse("late", privateStateOrigin = "origin-primary")))
        }
        val backup = fake("actual-leaf") {
            emit(AIStreamChunk.Final(AIResponse("winner", privateStateOrigin = "origin-leaf")))
        }
        val provider = RouteAIProvider(
            primary = primary,
            alternatives = listOf(backup),
            raceAll = true,
            retryAlternativesOnRetry = false
        )

        val response = provider.completeStream("", emptyList(), emptyList(), null).toList()
            .filterIsInstance<AIStreamChunk.Final>().single().response

        assertEquals("winner", response.content)
        assertEquals("origin-leaf", response.privateStateOrigin)
        assertEquals("actual-leaf", provider.providerId)
    }

    @Test fun failureCancellationAndAbortDoNotCommit() = runBlocking {
        for (finish in listOf("failure", "failed", "cancellation")) {
            var commits = 0
            val member = fake("a") {
                when (finish) {
                    "failure" -> error("offline")
                    "cancellation" -> throw CancellationException("stop")
                    else -> emit(AIStreamChunk.Final(AIResponse("", stopReason = finish)))
                }
            }
            val provider = RequestRoutingAIProvider(member) { RequestRoute(member) { commits++ } }
            runCatching { provider.completeStream("", emptyList(), emptyList(), null).toList() }.getOrNull()
            assertEquals(finish, 0, commits)
        }
    }

    @Test fun truncatedRaceWinnerDoesNotCommitRecipientBinding() = runBlocking {
        var commits = 0
        val primary = fake("a") { emit(AIStreamChunk.Final(AIResponse("partial", stopReason = "length"))) }
        val backup = fake("b") { emit(AIStreamChunk.Final(AIResponse("late"))) }
        val provider = RequestRoutingAIProvider(primary) {
            RequestRoute(RouteAIProvider(
                primary,
                listOf(backup),
                raceAll = true,
                retryAlternativesOnRetry = false,
                onSuccess = { commits++ },
            ))
        }

        val final = provider.complete("", emptyList(), emptyList(), null)

        assertEquals("partial", final.content)
        assertEquals(0, commits)
    }

    @Test fun preparedRequestIsUsedOnceAndCompleteAlsoResolves() = runBlocking {
        var resolutions = 0
        val member = fake("a") { emit(AIStreamChunk.Final(AIResponse("ok"))) }
        val provider = RequestRoutingAIProvider(member) { resolutions++; RequestRoute(member) }
        provider.prepareRequest()
        assertEquals("ok", provider.complete("", emptyList(), emptyList(), null).content)
        assertEquals(1, resolutions)
        provider.complete("", emptyList(), emptyList(), null)
        assertEquals(2, resolutions)
    }

    private fun fake(id: String,
        response: suspend kotlinx.coroutines.flow.FlowCollector<AIStreamChunk>.() -> Unit): AIProvider =
        object : AIProvider {
            override var apiKey = ""
            override var baseUrl = ""
            override var useFullUrl = false
            override var useResponseApi = false
            override var model = id
            override var providerId = id
            override var logSessionId: String? = null
            override var customHeaders = emptyMap<String, String>()
            override var keySwitcher: (suspend (Throwable, String, Set<String>) -> KeySwitchOutcome?)? = null
            override var maxOutputTokens: Int? = null
            override var temperature: Float? = null
            override var topP: Float? = null
            override var firstByteTimeoutMs = 0L
            override var streamIdleTimeoutMs = 0L
            override var maxNetworkRetries = 0
            override suspend fun complete(
                systemPrompt: String,
                messages: List<AgentMessage>,
                tools: List<AgentTool>,
                reasoningEffort: String?
            ) =
                error("stream expected")
            override fun completeStream(
                systemPrompt: String,
                messages: List<AgentMessage>,
                tools: List<AgentTool>,
                reasoningEffort: String?
            ): Flow<AIStreamChunk> = flow(response)
        }
}
