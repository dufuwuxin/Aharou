package com.aharou.feature.agent.domain.model

import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.model.ModelRouteStrategy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 新策略排序的回归测试：信号缺失时必须 fail-open 回退列表顺序，
 * 有信号时按策略排序；异常信号不得让分配失败。
 */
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
        override suspend fun recentTokens() = tokens
        override suspend fun recentDurationMillis() = durations
        override suspend fun pricePerMillion() = prices
        override suspend fun contextWindowTokens() = windows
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
            override suspend fun recentTokens(): Map<ModelRouteMember, Long> = error("db down")
            override suspend fun recentDurationMillis(): Map<ModelRouteMember, Double> = error("db down")
            override suspend fun pricePerMillion(): Map<ModelRouteMember, Double> = error("db down")
            override suspend fun contextWindowTokens(): Map<ModelRouteMember, Int> = error("db down")
        }
        val allocation = RouteGroupAllocation(broken)
        assertEquals(a.providerId, allocation.peekOrdered("s", group(ModelRouteStrategy.CHEAPEST)).providerId)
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
