package com.aharou.feature.agent.domain.model

import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.model.ModelRouteStrategy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 新策略排序的回归测试：信号缺失时必须 fail-open 回退列表顺序，
 * 有信号时按策略排序；异常信号不得让分配失败。
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RouteGroupStrategyTest {
    private val a = ModelRouteMember("p1", "model-a")
    private val b = ModelRouteMember("p2", "model-b")
    private val c = ModelRouteMember("p3", "model-c")
    private val models = listOf(a, b, c)

    private fun group(strategy: ModelRouteStrategy) = ModelRouteGroup("g", "g", models, strategy)

    private fun signals(
        tokens: Map<ModelRouteMember, Long> = emptyMap(),
        durations: Map<ModelRouteMember, Double> = emptyMap(),
        prices: Map<ModelRouteMember, Double> = emptyMap(),
        windows: Map<ModelRouteMember, Int> = emptyMap(),
    ) = object : RouteStrategySignals {
        override suspend fun recentTokens(group: ModelRouteGroup) = tokens
        override suspend fun recentDurationMillis(group: ModelRouteGroup) = durations
        override suspend fun pricePerMillion(group: ModelRouteGroup) = prices
        override suspend fun contextWindowTokens(group: ModelRouteGroup) = windows
    }

    @Test
    fun `concurrent ranked groups use their own strategy signals`() = runTest {
        val allocation = RouteGroupAllocation(object : RouteStrategySignals {
            override suspend fun recentTokens(group: ModelRouteGroup) =
                if (group.id == "first") mapOf(a to 100L, b to 1L) else mapOf(a to 1L, b to 100L)
            override suspend fun recentDurationMillis(group: ModelRouteGroup) = emptyMap<ModelRouteMember, Double>()
            override suspend fun pricePerMillion(group: ModelRouteGroup) = emptyMap<ModelRouteMember, Double>()
            override suspend fun contextWindowTokens(group: ModelRouteGroup) = emptyMap<ModelRouteMember, Int>()
        })
        val first = group(ModelRouteStrategy.LEAST_USED).copy(id = "first", models = listOf(a, b))
        val second = group(ModelRouteStrategy.LEAST_USED).copy(id = "second", models = listOf(a, b))
        val selected = listOf(
            async { allocation.rankedOrder(first)?.first() },
            async { allocation.rankedOrder(second)?.first() },
        ).awaitAll()

        assertEquals(listOf(b, a), selected)
    }

    @Test
    fun `ordered always picks the first member`() = runTest {
        val allocation = RouteGroupAllocation(signals())
        assertEquals(a.providerId, allocation.peekOrdered("s", group(ModelRouteStrategy.ORDERED)).providerId)
    }

    @Test
    fun `rotate advances the starting member each time`() = runTest {
        val allocation = RouteGroupAllocation(signals())
        val g = group(ModelRouteStrategy.ROTATE)
        assertEquals(a.providerId, allocation.peekOrdered("s", g).providerId)
        allocation.advance("s", g)
        assertEquals(b.providerId, allocation.peekOrdered("s", g).providerId)
        allocation.advance("s", g)
        assertEquals(c.providerId, allocation.peekOrdered("s", g).providerId)
        allocation.advance("s", g)
        assertEquals(a.providerId, allocation.peekOrdered("s", g).providerId)
    }

    @Test
    fun `least used prefers the member with fewer tokens`() = runTest {
        val allocation = RouteGroupAllocation(signals(tokens = mapOf(a to 9_000L, b to 10L)))
        assertEquals(b.providerId, allocation.peekOrdered("s", group(ModelRouteStrategy.LEAST_USED)).providerId)
    }

    @Test
    fun `least used puts unrecorded members after recorded ones`() = runTest {
        val allocation = RouteGroupAllocation(signals(tokens = mapOf(a to 9_000L, c to 5L)))
        // 有记录的 c 最少，无记录的 b 排最后
        assertEquals(c.providerId, allocation.peekOrdered("s", group(ModelRouteStrategy.LEAST_USED)).providerId)
    }

    @Test
    fun `cheapest prefers the lower priced member`() = runTest {
        val allocation = RouteGroupAllocation(signals(prices = mapOf(a to 12.0, b to 0.5)))
        assertEquals(b.providerId, allocation.peekOrdered("s", group(ModelRouteStrategy.CHEAPEST)).providerId)
    }

    @Test
    fun `fastest prefers the shorter average duration`() = runTest {
        val allocation = RouteGroupAllocation(signals(durations = mapOf(a to 8_000.0, b to 200.0)))
        assertEquals(b.providerId, allocation.peekOrdered("s", group(ModelRouteStrategy.FASTEST)).providerId)
    }

    @Test
    fun `small first prefers the smaller context window`() = runTest {
        val allocation = RouteGroupAllocation(signals(windows = mapOf(a to 1_000_000, b to 32_000)))
        assertEquals(b.providerId, allocation.peekOrdered("s", group(ModelRouteStrategy.SMALL_FIRST)).providerId)
    }

    @Test
    fun `free first puts zero cost models ahead of paid ones`() = runTest {
        val allocation = RouteGroupAllocation(signals(prices = mapOf(a to 5.0, b to 0.0)))
        assertEquals(b.providerId, allocation.peekOrdered("s", group(ModelRouteStrategy.FREE_FIRST)).providerId)
    }

    @Test
    fun `drain stays on the same member until advanced`() = runTest {
        val allocation = RouteGroupAllocation(signals())
        val g = group(ModelRouteStrategy.DRAIN)
        assertEquals(a.providerId, allocation.peekOrdered("s", g).providerId)
        assertEquals("drain 未 advance 时保持粘滞", a.providerId, allocation.peekOrdered("s", g).providerId)
        allocation.advance("s", g)
        assertEquals(b.providerId, allocation.peekOrdered("s", g).providerId)
        assertEquals(b.providerId, allocation.peekOrdered("s", g).providerId)
    }

    @Test
    fun `same session route requests serialize selection and commit`() = runTest {
        val allocation = RouteGroupAllocation(signals())
        val route = group(ModelRouteStrategy.ROUND_ROBIN)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val selected = mutableListOf<String>()

        val first = async {
            allocation.withRequestLock("session", route.id) {
                val config = allocation.peekAvailableOrdered("session", route, { providerFor(it) })
                selected += config.id
                firstStarted.complete(Unit)
                releaseFirst.await()
                allocation.advanceRequest("session", route, config.id, config.effectiveModel)
            }
        }
        firstStarted.await()
        val second = async {
            allocation.withRequestLock("session", route.id) {
                secondStarted.complete(Unit)
                val config = allocation.peekAvailableOrdered("session", route, { providerFor(it) })
                selected += config.id
                allocation.advanceRequest("session", route, config.id, config.effectiveModel)
            }
        }
        val otherSessionStarted = CompletableDeferred<Unit>()
        val otherSession = async {
            allocation.withRequestLock("other-session", route.id) { otherSessionStarted.complete(Unit) }
        }
        val otherGroupStarted = CompletableDeferred<Unit>()
        val otherGroup = async {
            allocation.withRequestLock("session", "other-group") { otherGroupStarted.complete(Unit) }
        }
        runCurrent()
        assertFalse(secondStarted.isCompleted)
        assertTrue(otherSessionStarted.isCompleted)
        assertTrue(otherGroupStarted.isCompleted)

        releaseFirst.complete(Unit)
        advanceUntilIdle()
        first.await()
        second.await()
        otherSession.await()
        otherGroup.await()
        assertEquals(listOf(a.providerId, b.providerId), selected)
    }

    @Test
    fun `request lock releases waiting requests after exception and cancellation`() = runTest {
        val failureAllocation = RouteGroupAllocation(signals())
        val failureStarted = CompletableDeferred<Unit>()
        val failRequest = CompletableDeferred<Unit>()
        val acquiredAfterFailure = CompletableDeferred<Unit>()
        val failed = async {
            try {
                failureAllocation.withRequestLock("session", "g") {
                    failureStarted.complete(Unit)
                    failRequest.await()
                    error("request failed")
                }
            } catch (_: IllegalStateException) {
            }
        }
        failureStarted.await()
        val afterFailure = async {
            failureAllocation.withRequestLock("session", "g") { acquiredAfterFailure.complete(Unit) }
        }
        runCurrent()
        assertFalse(acquiredAfterFailure.isCompleted)
        failRequest.complete(Unit)
        advanceUntilIdle()
        failed.await()
        afterFailure.await()
        assertTrue(acquiredAfterFailure.isCompleted)

        val cancellationAllocation = RouteGroupAllocation(signals())
        val cancellationStarted = CompletableDeferred<Unit>()
        val acquiredAfterCancellation = CompletableDeferred<Unit>()
        val cancelled = launch {
            cancellationAllocation.withRequestLock("session", "g") {
                cancellationStarted.complete(Unit)
                awaitCancellation()
            }
        }
        cancellationStarted.await()
        val afterCancellation = async {
            cancellationAllocation.withRequestLock("session", "g") { acquiredAfterCancellation.complete(Unit) }
        }
        runCurrent()
        assertFalse(acquiredAfterCancellation.isCompleted)
        cancelled.cancelAndJoin()
        advanceUntilIdle()
        afterCancellation.await()
        assertTrue(acquiredAfterCancellation.isCompleted)
    }

    @Test
    fun `cancelled waiting request does not retain the route lock`() = runTest {
        val allocation = RouteGroupAllocation(signals())
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val first = launch {
            allocation.withRequestLock("session", "g") {
                firstStarted.complete(Unit)
                releaseFirst.await()
            }
        }
        firstStarted.await()

        val secondInvoked = CompletableDeferred<Unit>()
        val secondAcquired = CompletableDeferred<Unit>()
        val second = launch {
            secondInvoked.complete(Unit)
            allocation.withRequestLock("session", "g") {
                secondAcquired.complete(Unit)
            }
        }
        secondInvoked.await()
        runCurrent()
        assertFalse(second.isCompleted)
        assertFalse(secondAcquired.isCompleted)

        second.cancelAndJoin()
        releaseFirst.complete(Unit)
        first.join()

        val thirdAcquired = CompletableDeferred<Unit>()
        val third = launch {
            allocation.withRequestLock("session", "g") {
                thirdAcquired.complete(Unit)
            }
        }
        third.join()
        assertTrue(thirdAcquired.isCompleted)
    }

    @Test
    fun `missing signals fall back to list order for every ranked strategy`() = runTest {
        for (strategy in listOf(
            ModelRouteStrategy.LEAST_USED, ModelRouteStrategy.CHEAPEST,
            ModelRouteStrategy.FASTEST, ModelRouteStrategy.SMALL_FIRST, ModelRouteStrategy.FREE_FIRST,
        )) {
            val allocation = RouteGroupAllocation(signals())
            assertEquals("$strategy 无信号应回退列表首", a.providerId, allocation.peekOrdered("s", group(strategy)).providerId)
        }
    }

    @Test
    fun `null signals keep old behavior`() = runTest {
        val allocation = RouteGroupAllocation(null)
        assertEquals(a.providerId, allocation.peekOrdered("s", group(ModelRouteStrategy.CHEAPEST)).providerId)
    }

    @Test
    fun `throwing signals degrade to list order instead of failing the allocation`() = runTest {
        val broken = object : RouteStrategySignals {
            override suspend fun recentTokens(group: ModelRouteGroup): Map<ModelRouteMember, Long> = error("db down")
            override suspend fun recentDurationMillis(
                group: ModelRouteGroup
            ): Map<ModelRouteMember, Double> = error("db down")
            override suspend fun pricePerMillion(
                group: ModelRouteGroup
            ): Map<ModelRouteMember, Double> = error("db down")
            override suspend fun contextWindowTokens(
                group: ModelRouteGroup
            ): Map<ModelRouteMember, Int> = error("db down")
        }
        val allocation = RouteGroupAllocation(broken)
        assertEquals(a.providerId, allocation.peekOrdered("s", group(ModelRouteStrategy.CHEAPEST)).providerId)
    }

    private suspend fun providerFor(id: String) = when (id) {
        a.providerId -> provider(a.providerId, a.model)
        b.providerId -> provider(b.providerId, b.model)
        c.providerId -> provider(c.providerId, c.model)
        else -> null
    }

    private fun modelFor(id: String) = models.first { it.providerId == id }.model

    private fun provider(id: String, model: String, enabled: Boolean = true, apiKey: String = "k") = AIProviderConfig(
        id = id, name = id, type = ProviderType.OPENAI, apiKey = apiKey, baseUrl = "https://x.invalid",
        defaultModel = model, models = listOf(model), isEnabled = enabled,
    )

    @Test
    fun `resolveOrdered skips disabled member and picks first usable from rotation start`() = runTest {
        val allocation = RouteGroupAllocation(signals())
        val g = ModelRouteGroup("g", "g", listOf(a, b, c), ModelRouteStrategy.ROUND_ROBIN)
        val config = allocation.resolveOrdered("s", g) { id -> when (id) {
            a.providerId -> provider("p1", "model-a", enabled = false)
            b.providerId -> provider("p2", "model-b")
            else -> null
        } }
        assertEquals("p2", config.id)
        assertEquals("model-b", config.effectiveModel)
    }

    @Test
    fun `resolveOrdered advances round robin slot on success`() = runTest {
        val allocation = RouteGroupAllocation(signals())
        val g = ModelRouteGroup("g", "g", listOf(a, b, c), ModelRouteStrategy.ROUND_ROBIN)
        val first = allocation.resolveOrdered("s", g) { id -> provider(id, modelFor(id), apiKey = "k") }
        val second = allocation.resolveOrdered("s", g) { id -> provider(id, modelFor(id), apiKey = "k") }
        // ROUND_ROBIN：成功即推进，第二次起点应轮换（不会重复同一成员）。
        assertNotEquals(first.id, second.id)
    }

    @Test
    fun `round robin request preview advances only after commit`() = runTest {
        val allocation = RouteGroupAllocation(signals())
        val g = ModelRouteGroup("g", "g", listOf(a, b), ModelRouteStrategy.ROUND_ROBIN)
        suspend fun selected() = allocation.peekAvailableOrdered("main", g, findProvider = { id ->
            provider(id, modelFor(id), apiKey = "k")
        })
        val first = selected()
        assertEquals(first.id, selected().id)
        assertEquals("p1", first.id)
        allocation.advanceRequest("main", g, first.id, first.selectedModel)
        val second = selected()
        assertEquals("p2", second.id)
        allocation.advanceRequest("main", g, second.id, second.selectedModel)
        assertEquals(first.id, selected().id)
        val child = allocation.peekAvailableOrdered("child", g, { id -> provider(id, modelFor(id), apiKey = "k") }, b)
        assertEquals("p2", child.id)
        allocation.advanceRequest("child", g, child.id, child.selectedModel)
        assertEquals(first.id, selected().id)
    }

    @Test
    fun `round robin requests alternate two members across six commits`() = runTest {
        val allocation = RouteGroupAllocation(signals())
        val g = ModelRouteGroup("g", "g", listOf(a, b), ModelRouteStrategy.ROUND_ROBIN)
        val selected = List(6) {
            val config = allocation.peekAvailableOrdered("main", g, ::providerFor)
            assertEquals(config.id, allocation.peekAvailableOrdered("main", g, ::providerFor).id)
            allocation.advanceRequest("main", g, config.id, config.selectedModel)
            config.id
        }
        assertEquals(listOf("p1", "p2", "p1", "p2", "p1", "p2"), selected)
    }

    @Test
    fun `resolveOrdered cycles usable members without advancing after unavailable providers`() = runTest {
        val allocation = RouteGroupAllocation(signals())
        val g = ModelRouteGroup("g", "g", listOf(a, b, c), ModelRouteStrategy.ROUND_ROBIN)
        val unavailableProviders = listOf<suspend (String) -> AIProviderConfig?>(
            { null },
            { id -> provider(id, modelFor(id), enabled = false) },
            { id -> provider(id, modelFor(id), apiKey = "").copy(baseUrl = "") },
            { id -> provider(id, modelFor(id)).copy(models = emptyList()) },
        )
        val selected = List(6) { round ->
            val failure = runCatching {
                allocation.resolveOrdered("s", g, unavailableProviders[round % unavailableProviders.size])
            }.exceptionOrNull()
            assertEquals("MODEL_ROUTE_MODEL_UNAVAILABLE", failure?.message)
            allocation.resolveOrdered("s", g) { id ->
                provider(id, modelFor(id), enabled = id != a.providerId)
            }.id
        }
        assertEquals(listOf("p2", "p3", "p2", "p3", "p2", "p3"), selected)
    }

    @Test
    fun `resolveOrdered drain stays sticky until failure`() = runTest {
        val allocation = RouteGroupAllocation(signals())
        val g = ModelRouteGroup("g", "g", listOf(a, b, c), ModelRouteStrategy.DRAIN)
        val first = allocation.resolveOrdered("s", g) { id -> provider(id, modelFor(id), apiKey = "k") }
        val second = allocation.resolveOrdered("s", g) { id -> provider(id, modelFor(id), apiKey = "k") }
        assertEquals(first.id, second.id)
    }

    @Test
    fun `resolveOrdered throws when all members unusable`() = runTest {
        val allocation = RouteGroupAllocation(signals())
        val g = ModelRouteGroup("g", "g", listOf(a, b, c), ModelRouteStrategy.ORDERED)
        val failure = runCatching {
            allocation.resolveOrdered("s", g) { id -> provider(id, modelFor(id), enabled = false) }
        }.exceptionOrNull()
        assertEquals("MODEL_ROUTE_MODEL_UNAVAILABLE", failure?.message)
    }
}
