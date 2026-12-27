package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.provider.AIResponse
import com.aharou.feature.agent.domain.provider.AIStreamChunk
import com.aharou.feature.agent.domain.provider.RouteAIProvider
import com.aharou.feature.agent.domain.provider.RetryErrorInfo
import com.aharou.feature.agent.domain.provider.RetryErrorKind
import com.aharou.feature.agent.domain.tool.ToolCall
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteProviderRaceTest {
    @Test fun `first useful output wins and cancels the losing stream`() = runTest {
        var loserCancelled = false
        val slow = provider("slow", flow {
            try {
                emit(AIStreamChunk.TextDelta(""))
                delay(10_000)
                emit(AIStreamChunk.TextDelta("late"))
            } finally {
                loserCancelled = true
            }
        })
        val fast = provider("fast", flow {
            emit(AIStreamChunk.Retrying(1, 1, RetryErrorInfo(RetryErrorKind.NETWORK)))
            emit(AIStreamChunk.TextDelta("winner"))
            emit(AIStreamChunk.Final(AIResponse("winner", inputTokens = 3, outputTokens = 2)))
        })
        val winningIds = mutableListOf<String>()
        val routed = RouteAIProvider(slow, listOf(fast), raceAll = true, retryAlternativesOnRetry = false) {
            winningIds += it.providerId
        }
        val chunks = routed.completeStream("", emptyList()).toList()
        assertEquals(listOf("winner"), chunks.filterIsInstance<AIStreamChunk.TextDelta>().map { it.text })
        assertTrue(loserCancelled)
        assertEquals(listOf("fast"), winningIds)
        assertEquals("fast", routed.providerId)
        assertEquals("fast", routed.model)
    }

    @Test fun `empty streams and errors cannot win`() = runTest {
        val failed = provider("error", flow { throw IllegalStateException("broken") })
        val empty = provider("empty", flow {
            emit(AIStreamChunk.TextDelta(" "))
            emit(AIStreamChunk.ReasoningDelta(""))
            emit(AIStreamChunk.ToolCallDeclared("run"))
            emit(AIStreamChunk.Final(AIResponse("")))
        })
        val good = provider("good", flow { emit(AIStreamChunk.ReasoningDelta("thinking")) })
        val routed = RouteAIProvider(failed, listOf(empty, good), raceAll = true, retryAlternativesOnRetry = false)
        val chunks = routed.completeStream("", emptyList()).toList()
        assertEquals(listOf(AIStreamChunk.ReasoningDelta("thinking")), chunks)
        assertEquals("good", routed.providerId)
    }

    @Test fun `retry fallback starts alternatives only after primary retries`() = runTest {
        val primary = provider("primary", flow {
            emit(AIStreamChunk.Retrying(1, 2, RetryErrorInfo(RetryErrorKind.NETWORK)))
            delay(10_000)
        })
        val backup = provider("backup", flow { emit(AIStreamChunk.TextDelta("backup")) })
        val routed = RouteAIProvider(primary, listOf(backup), raceAll = false, retryAlternativesOnRetry = true)
        val chunks = routed.completeStream("", emptyList()).toList()
        assertEquals(listOf("backup"), chunks.filterIsInstance<AIStreamChunk.TextDelta>().map { it.text })
    }

    @Test fun `valid tool call final is the only winning response`() = runTest {
        val first = provider("first", flow {
            emit(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("call-1", "run", emptyMap())))))
        })
        val second = provider("second", flow { emit(AIStreamChunk.Final(AIResponse("loser"))) })
        val routed = RouteAIProvider(first, listOf(second), raceAll = true, retryAlternativesOnRetry = false)
        val chunks = routed.completeStream("", emptyList()).toList()
        assertEquals(1, chunks.filterIsInstance<AIStreamChunk.Final>().size)
        assertEquals("run", chunks.filterIsInstance<AIStreamChunk.Final>().single().response.toolCalls.single().name)
        assertEquals("first", routed.providerId)
    }

    @Test fun `all candidate failures surface the upstream error`() = runTest {
        val first = provider("first", flow { throw IllegalStateException("primary failure") })
        val second = provider("second", flow { throw IllegalArgumentException("backup failure") })
        val error = runCatching {
            RouteAIProvider(first, listOf(second), raceAll = true, retryAlternativesOnRetry = false)
                .completeStream("", emptyList()).toList()
        }.exceptionOrNull()
        assertTrue(error is com.aharou.feature.agent.domain.provider.RouteCandidatesFailedException)
        assertTrue(error?.message.orEmpty().contains("primary failure"))
        assertTrue(error?.message.orEmpty().contains("backup failure"))
    }

    @Test fun `external cancellation propagates`() = runTest {
        var cancelled = false
        val blocked = provider("blocked", flow {
            try { delay(10_000) } finally { cancelled = true }
        })
        val routed = RouteAIProvider(blocked, emptyList(), raceAll = false, retryAlternativesOnRetry = false)
        val collection = async { routed.completeStream("", emptyList()).collect() }
        collection.cancelAndJoin()
        assertTrue(collection.isCancelled)
        assertTrue(cancelled)
    }

    @Test fun `non-race route preserves primary-only behavior`() = runTest {
        var backupCalled = false
        val primary = provider("primary", flow { emit(AIStreamChunk.TextDelta("primary")) })
        val backup = provider("backup", flow { backupCalled = true; emit(AIStreamChunk.TextDelta("backup")) })
        val routed = RouteAIProvider(primary, listOf(backup), raceAll = false, retryAlternativesOnRetry = false)
        assertEquals(listOf("primary"), routed.completeStream("", emptyList()).toList()
            .filterIsInstance<AIStreamChunk.TextDelta>().map { it.text })
        assertFalse(backupCalled)
    }

    private fun provider(id: String, stream: Flow<AIStreamChunk>): AIProvider = mockk(relaxed = true) {
        every { providerId } returns id
        every { model } returns id
        every { completeStream(any(), any(), any(), any()) } returns stream
    }
}
