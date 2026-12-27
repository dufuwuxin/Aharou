package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.model.RouteGroupAllocation
import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.provider.AIResponse
import com.aharou.feature.agent.domain.provider.AIStreamChunk
import com.aharou.feature.agent.domain.provider.RouteAIProvider
import com.aharou.feature.agent.domain.provider.RequestRoute
import com.aharou.feature.agent.domain.provider.RequestRoutingAIProvider
import com.aharou.feature.agent.domain.provider.RetryErrorInfo
import com.aharou.feature.agent.domain.provider.RetryErrorKind
import com.aharou.feature.agent.domain.tool.ToolCall
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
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
    @Test fun `independent route is selected over workspace chain provider`() = runTest {
        var workspaceCalls = 0
        var routeCalls = 0
        val workspace = provider("workspace", flow {
            workspaceCalls++
            emit(AIStreamChunk.Final(AIResponse("workspace")))
        })
        val route = provider("route", flow {
            routeCalls++
            emit(AIStreamChunk.Final(AIResponse("route")))
        })
        var commits = 0
        val routed = RequestRoutingAIProvider(workspace) { RequestRoute(route) { commits++ } }

        routed.prepareRequest()
        val response = routed.complete("", emptyList())

        assertEquals("route", response.content)
        assertEquals(0, workspaceCalls)
        assertEquals(1, routeCalls)
        assertEquals(1, commits)
    }

    @Test fun `failed request does not commit and same slot requests serialize`() = runTest {
        var calls = 0
        var active = 0
        var maxActive = 0
        var commits = 0
        var cursor = 0
        val requested = mutableListOf<String>()
        val provider = provider("route", flow {
            active++
            maxActive = maxOf(maxActive, active)
            try {
                if (++calls == 1) throw IllegalStateException("request failed")
                delay(10)
                emit(AIStreamChunk.Final(AIResponse("ok")))
            } finally {
                active--
            }
        })
        val routed = RequestRoutingAIProvider(provider) {
            requested += cursor.toString()
            RequestRoute(provider) { commits++; cursor++ }
        }
        val allocation = RouteGroupAllocation(null)
        val outcomes = (1..2).map {
            async {
                allocation.withRequestLock("session", "route") {
                    routed.prepareRequest()
                    runCatching { routed.complete("", emptyList()) }.getOrNull()?.content
                }
            }
        }.map { it.await() }

        assertEquals(listOf(null, "ok"), outcomes)
        assertEquals(1, maxActive)
        assertEquals(listOf("0", "0"), requested)
        assertEquals(1, commits)
        assertEquals(1, cursor)
    }
    @Test fun `request routing preserves retry fallback and commits winner only on final`() = runTest {
        var backupStarted = false
        val backup = provider("backup", flow {})
        every { backup.completeStream(any(), any(), any(), any()) } answers {
            backupStarted = true
            throw IllegalStateException("backup unavailable")
        }
        val primary = provider("primary", flow {
            emit(AIStreamChunk.Retrying(1, 2, RetryErrorInfo(RetryErrorKind.NETWORK)))
            delay(10)
            emit(AIStreamChunk.Final(AIResponse("primary recovered")))
        })
        var committed = ""
        val routed = RequestRoutingAIProvider(primary) {
            RequestRoute(RouteAIProvider(primary, listOf(backup), raceAll = false, retryAlternativesOnRetry = true)) {
                committed = it.providerId
            }
        }
        val chunks = routed.completeStream("", emptyList()).toList()
        assertTrue(backupStarted)
        assertEquals("primary recovered", chunks.filterIsInstance<AIStreamChunk.Final>().single().response.content)
        assertEquals("primary", committed)
    }

    @Test fun `route race failure after winner output does not commit recipient binding`() = runTest {
        val winner = provider("winner", flow {
            emit(AIStreamChunk.TextDelta("partial"))
            throw IllegalStateException("stream failed after first output")
        })
        val alternative = provider("alternative", flow {
            emit(AIStreamChunk.TextDelta("other"))
        })
        var persisted = false
        var winnerObserved = false
        val routed = RequestRoutingAIProvider(winner) {
            RequestRoute(
                RouteAIProvider(
                    winner,
                    listOf(alternative),
                    raceAll = true,
                    retryAlternativesOnRetry = false,
                    onWinner = { winnerObserved = true },
                    onSuccess = { persisted = true },
                )
            )
        }

        assertTrue(runCatching { routed.completeStream("", emptyList()).toList() }.isFailure)
        assertTrue(winnerObserved)
        assertFalse(persisted)
    }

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

    @Test fun `retry fallback starts next candidate when primary ends without usable output`() = runTest {
        val primary = provider("primary", flow { throw IllegalStateException("primary failed before output") })
        val backup = provider("backup", flow { emit(AIStreamChunk.Final(AIResponse("backup"))) })
        var committed = ""
        val routed = RouteAIProvider(
            primary,
            listOf(backup),
            raceAll = false,
            retryAlternativesOnRetry = true,
            onSuccess = { committed = it.providerId },
        )

        assertEquals("backup", routed.complete("", emptyList()).content)
        assertEquals("backup", committed)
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
        val started = CompletableDeferred<Unit>()
        val blocked = provider("blocked", flow {
            try {
                started.complete(Unit)
                delay(10_000)
            } finally { cancelled = true }
        })
        val routed = RouteAIProvider(blocked, emptyList(), raceAll = false, retryAlternativesOnRetry = false)
        val collection = async { routed.completeStream("", emptyList()).collect() }
        started.await()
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

    @Test fun `image only final wins and binds the winning provider`() = runTest {
        val response = AIResponse("", images = listOf(AgentImage("image/png",
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aM1sAAAAASUVORK5CYII=")))
        var loserCancelled = false
        val primary = provider("primary", flow {
            try { delay(10_000) } finally { loserCancelled = true }
        })
        val image = provider("image", flow { emit(AIStreamChunk.Final(response)) })
        val winners = mutableListOf<String>()
        val routed = RouteAIProvider(primary, listOf(image), true, false) { winners += it.providerId }
        assertEquals(listOf(AIStreamChunk.Final(response)), routed.completeStream("", emptyList()).toList())
        assertEquals(listOf("image"), winners)
        assertEquals("image", routed.model)
        assertTrue(loserCancelled)
    }

    @Test fun `empty refusal final reaches the consumer`() = runTest {
        assertControlFinal("refusal")
    }

    @Test fun `empty context overflow final reaches the consumer`() = runTest {
        assertControlFinal("model_context_window_exceeded")
    }

    @Test fun `empty truncated final reaches the consumer`() = runTest {
        assertControlFinal("length")
    }

    @Test fun `control finals cannot steal later useful backup output`() = runTest {
        for (reason in listOf("refusal", "model_context_window_exceeded", "length")) {
            val primary = provider("control", flow { emit(AIStreamChunk.Final(AIResponse("", stopReason = reason))) })
            val backup = provider("backup", flow {
                delay(10)
                emit(AIStreamChunk.TextDelta("useful"))
                emit(AIStreamChunk.Final(AIResponse("useful")))
            })
            val winners = mutableListOf<String>()
            val routed = RouteAIProvider(primary, listOf(backup), true, false) { winners += it.providerId }
            val chunks = routed.completeStream("", emptyList()).toList()
            assertEquals(listOf(AIStreamChunk.TextDelta("useful"), AIStreamChunk.Final(AIResponse("useful"))), chunks)
            assertEquals(listOf("backup"), winners)
        }
    }

    @Test fun `control fallback preserves candidate order instead of arrival order`() = runTest {
        val response = AIResponse("", stopReason = "refusal", stopDetail = "primary refusal")
        val primary = provider("primary", flow { delay(10); emit(AIStreamChunk.Final(response)) })
        val backup = provider("backup", flow {
            emit(AIStreamChunk.Final(AIResponse("", stopReason = "length")))
        })
        val routed = RouteAIProvider(primary, listOf(backup), true, false)
        assertEquals(response, routed.complete("", emptyList()))
        assertEquals("primary", routed.providerId)
    }

    @Test fun `truly empty streams still fail`() = runTest {
        val routed = RouteAIProvider(provider("primary", flow {}), listOf(provider("backup", flow {})), true, false)
        val error = runCatching { routed.completeStream("", emptyList()).toList() }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals("MODEL_ROUTE_NO_VALID_OUTPUT", error?.message)
    }

    @Test fun `ordinary empty final is not a control response`() = runTest {
        val empty = provider("empty", flow { emit(AIStreamChunk.Final(AIResponse("", stopReason = "stop"))) })
        val error = runCatching {
            RouteAIProvider(empty, emptyList(), false, false).completeStream("", emptyList()).toList()
        }.exceptionOrNull()
        assertEquals("MODEL_ROUTE_NO_VALID_OUTPUT", error?.message)
    }

    @Test fun `unused backup initialization cannot block primary output`() = runTest {
        var initialized = false
        val backup = provider("backup", flow {})
        every { backup.completeStream(any(), any(), any(), any()) } answers {
            initialized = true
            throw IllegalStateException("all backup keys cooling down")
        }
        val primary = provider("primary", flow { emit(AIStreamChunk.Final(AIResponse("healthy"))) })
        val routed = RouteAIProvider(primary, listOf(backup), false, true)
        assertEquals(AIResponse("healthy"), routed.complete("", emptyList()))
        assertFalse(initialized)
    }

    @Test fun `racing backup initialization failure is isolated from healthy primary`() = runTest {
        var initialized = false
        val backup = provider("backup", flow {})
        every { backup.completeStream(any(), any(), any(), any()) } answers {
            initialized = true
            throw IllegalStateException("all backup keys cooling down")
        }
        val primary = provider("primary", flow { delay(10); emit(AIStreamChunk.Final(AIResponse("healthy"))) })
        val routed = RouteAIProvider(primary, listOf(backup), true, false)
        assertEquals(AIResponse("healthy"), routed.complete("", emptyList()))
        assertTrue(initialized)
        assertEquals("primary", routed.providerId)
    }

    @Test fun `retry starts unavailable backup without blocking recovering primary`() = runTest {
        var initialized = false
        val backup = provider("backup", flow {})
        every { backup.completeStream(any(), any(), any(), any()) } answers {
            initialized = true
            throw IllegalStateException("all backup keys cooling down")
        }
        val primary = provider("primary", flow {
            assertFalse(initialized)
            emit(AIStreamChunk.Retrying(1, 2, RetryErrorInfo(RetryErrorKind.NETWORK)))
            delay(10)
            emit(AIStreamChunk.Final(AIResponse("recovered")))
        })
        val routed = RouteAIProvider(primary, listOf(backup), false, true)
        assertEquals(AIResponse("recovered"), routed.complete("", emptyList()))
        assertTrue(initialized)
    }

    @Test fun `external cancellation interrupts candidate initialization`() = runTest {
        val initializing = CompletableDeferred<Unit>()
        var cancelled = false
        val backup = provider("backup", flow {
            try {
                initializing.complete(Unit)
                awaitCancellation()
            } finally { cancelled = true }
        })
        val primary = provider("primary", flow { awaitCancellation() })
        val routed = RouteAIProvider(primary, listOf(backup), true, false)
        val collection = async { routed.completeStream("", emptyList()).collect() }
        initializing.await()
        collection.cancelAndJoin()
        assertTrue(collection.isCancelled)
        assertTrue(cancelled)
    }

    @Test fun `winning backup stays bound for subsequent requests`() = runTest {
        var primaryCalls = 0
        val primary = provider("primary", flow { primaryCalls++; delay(10); emit(AIStreamChunk.TextDelta("late")) })
        val backup = provider("backup", flow { emit(AIStreamChunk.Final(AIResponse("winner"))) })
        val winners = mutableListOf<String>()
        val routed = RouteAIProvider(primary, listOf(backup), true, false) { winners += it.providerId }
        assertEquals(AIResponse("winner"), routed.complete("", emptyList()))
        assertEquals(AIResponse("winner"), routed.complete("", emptyList()))
        assertEquals(1, primaryCalls)
        assertEquals(listOf("backup"), winners)
        assertEquals("backup", routed.providerId)
        assertEquals("backup", routed.model)
    }

    @Test fun `aborted final with content cannot steal later useful backup output`() = runTest {
        val response = AIResponse("I cannot help with that", stopReason = "refusal", stopDetail = "policy")
        val primary = provider("refusal", flow { emit(AIStreamChunk.Final(response)) })
        val backup = provider("backup", flow {
            delay(10)
            emit(AIStreamChunk.Final(AIResponse("useful")))
        })
        val winners = mutableListOf<String>()
        val routed = RouteAIProvider(primary, listOf(backup), true, false) { winners += it.providerId }
        assertEquals(listOf(AIStreamChunk.Final(AIResponse("useful"))), routed.completeStream("", emptyList()).toList())
        assertEquals(listOf("backup"), winners)
    }

    @Test fun `aborted final with content is preserved without useful winner`() = runTest {
        val response = AIResponse("I cannot help with that", stopReason = "refusal", stopDetail = "policy")
        val primary = provider("refusal", flow { emit(AIStreamChunk.Final(response)) })
        val routed = RouteAIProvider(primary, listOf(provider("empty", flow {})), true, false)
        assertEquals(response, routed.complete("", emptyList()))
        assertEquals("refusal", routed.providerId)
    }

    @Test fun `truncated final with content remains a winner but does not commit success`() = runTest {
        val response = AIResponse("partial answer", stopReason = "length")
        val primary = provider("primary", flow { emit(AIStreamChunk.Final(response)) })
        val backup = provider("backup", flow { delay(10); emit(AIStreamChunk.Final(AIResponse("late"))) })
        var committed = false
        val routed = RouteAIProvider(primary, listOf(backup), true, false, onSuccess = { committed = true })
        assertEquals(response, routed.complete("", emptyList()))
        assertEquals("primary", routed.providerId)
        assertFalse(committed)
    }

    @Test fun `aborted final after winner selection is forwarded unchanged`() = runTest {
        val response = AIResponse("partial answer", stopReason = "refusal", stopDetail = "policy")
        val primary = provider("primary", flow {
            emit(AIStreamChunk.TextDelta("partial answer"))
            emit(AIStreamChunk.Final(response))
        })
        val backup = provider("backup", flow { delay(10); emit(AIStreamChunk.Final(AIResponse("late"))) })
        val routed = RouteAIProvider(primary, listOf(backup), true, false)
        assertEquals(listOf(AIStreamChunk.TextDelta("partial answer"), AIStreamChunk.Final(response)),
            routed.completeStream("", emptyList()).toList())
        assertEquals("primary", routed.providerId)
    }

    private suspend fun assertControlFinal(reason: String) {
        val response = AIResponse("", stopReason = reason, stopDetail = "upstream detail", inputTokens = 7, outputTokens = 1)
        val primary = provider("failed", flow { throw IllegalStateException("upstream failure") })
        val control = provider("control", flow { emit(AIStreamChunk.Final(response)) })
        val winners = mutableListOf<String>()
        val routed = RouteAIProvider(primary, listOf(control), true, false) { winners += it.providerId }
        assertEquals(listOf(AIStreamChunk.Final(response)), routed.completeStream("", emptyList()).toList())
        assertEquals(listOf("control"), winners)
        assertEquals("control", routed.providerId)
    }

    private fun provider(id: String, stream: Flow<AIStreamChunk>): AIProvider = mockk(relaxed = true) {
        every { providerId } returns id
        every { model } returns id
        every { completeStream(any(), any(), any(), any()) } returns stream
    }
}
