package com.aharou.feature.agent.domain.model

import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ModelRouteGroupCodec
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.model.ModelRouteStrategy
import com.aharou.feature.settings.domain.model.ProviderType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class RouteGroupAllocationTest {
    private val a = RouteModelBinding("one", "A")
    private val b = RouteModelBinding("two", "B")
    private val c = RouteModelBinding("three", "C")
    private val group = ModelRouteGroup("route-1", "Ordered", listOf(
        ModelRouteMember("one", "A"), ModelRouteMember("two", "B"), ModelRouteMember("three", "C")
    ))

    @Test fun `strategy signal cancellation propagates to caller`() = runTest {
        val cancellation = CancellationException("cancelled")
        val signals = object : RouteStrategySignals {
            override suspend fun recentTokens(group: ModelRouteGroup): Map<ModelRouteMember, Long> = throw cancellation
            override suspend fun recentDurationMillis(group: ModelRouteGroup) = emptyMap<ModelRouteMember, Double>()
            override suspend fun pricePerMillion(group: ModelRouteGroup) = emptyMap<ModelRouteMember, Double>()
            override suspend fun contextWindowTokens(group: ModelRouteGroup) = emptyMap<ModelRouteMember, Int>()
        }
        val allocation = RouteGroupAllocation(signals)
        val measured = group.copy(strategy = com.aharou.feature.settings.domain.model.ModelRouteStrategy.LEAST_USED)
        val thrown = try {
            allocation.rankedOrder(measured)
            null
        } catch (failure: CancellationException) {
            failure
        }
        assertSame(cancellation, thrown)
    }

    @Test fun `ordinary strategy signal failure falls back to list order`() = runTest {
        val signals = object : RouteStrategySignals {
            override suspend fun recentTokens(group: ModelRouteGroup): Map<ModelRouteMember, Long> =
                error("usage lookup failed")
            override suspend fun recentDurationMillis(group: ModelRouteGroup) = emptyMap<ModelRouteMember, Double>()
            override suspend fun pricePerMillion(group: ModelRouteGroup) = emptyMap<ModelRouteMember, Double>()
            override suspend fun contextWindowTokens(group: ModelRouteGroup) = emptyMap<ModelRouteMember, Int>()
        }
        val allocation = RouteGroupAllocation(signals)
        val measured = group.copy(strategy = com.aharou.feature.settings.domain.model.ModelRouteStrategy.LEAST_USED)

        assertNull(allocation.rankedOrder(measured))
    }

    @Test fun `members follow slot one onward and wrap to the main slot`() {
        val allocation = RouteGroupAllocation(null)
        assertEquals(listOf(b, c, a, b, c), List(5) { allocation.assign("parent", group) })
        assertEquals(b, allocation.assign("different-parent", group))
        assertEquals(
            List(3) {
                a
            },
            List(3) { allocation.assign("one-slot", group.copy(models = group.models.take(1))) }
        )
    }

    @Test fun `fixed bindings do not spend ordered slots or inherit synthetic ids`() {
        val allocation = RouteGroupAllocation(null)
        assertEquals(
            RouteModelBinding("fixed-provider", "fixed-model"),
            allocation.assign("parent", group, "fixed-provider", "fixed-model")
        )
        assertEquals(c, allocation.assign("parent", group, model = "C"))
        assertEquals(
            RouteModelBinding("fixed-provider", null),
            allocation.assign("parent", group, providerId = "fixed-provider")
        )
        assertEquals(b, allocation.assign("parent", group, providerId = "two"))
        assertEquals(RouteModelBinding(null, "unlisted"), allocation.assign("parent", group, model = "unlisted"))
        assertEquals(b, allocation.assign("parent", group))
    }

    @Test fun `editing launch order cannot rewrite allocated bindings`() {
        val allocation = RouteGroupAllocation(null)
        val existing = allocation.assign("parent", group)
        assertEquals(c, allocation.assign("parent", group.copy(name = "Renamed")))
        assertEquals(a, allocation.assign("parent", group.copy(models = listOf(group.models[2], group.models[0]))))
        assertNull(allocation.assign("parent", null))
        assertEquals(b, existing)
    }

    @Test fun `weighted strategy preserves weighted ratio and peek does not spend a slot`() {
        val allocation = RouteGroupAllocation(null)
        val weighted = group.copy(
            strategy = com.aharou.feature.settings.domain.model.ModelRouteStrategy.WEIGHTED,
            models = listOf(group.models[0].copy(weight = 3), group.models[1].copy(weight = 1)),
        )
        assertEquals(b, allocation.peek("weighted", weighted))
        val selected = List(40) { allocation.assign("weighted", weighted) }
        assertEquals(30, selected.count { it == a })
        assertEquals(10, selected.count { it == b })
    }

    @Test fun `weighted strategy always skips the main slot for the first member`() {
        val allocation = RouteGroupAllocation(null)
        val weighted = group.copy(
            strategy = com.aharou.feature.settings.domain.model.ModelRouteStrategy.WEIGHTED,
            models = listOf(group.models[0].copy(weight = 1000), group.models[1].copy(weight = 1)),
        )
        assertEquals(b, allocation.peek("parent", weighted))
        assertEquals(b, allocation.assign("parent", weighted))
        assertEquals(a, allocation.assign("parent", weighted))
    }

    @Test fun `weighted allocation state is independent by parent and group`() {
        val allocation = RouteGroupAllocation(null)
        val weighted = group.copy(
            strategy = com.aharou.feature.settings.domain.model.ModelRouteStrategy.WEIGHTED,
            models = group.models.take(2),
        )
        assertEquals(b, allocation.peek("parent", weighted))
        assertEquals(b, allocation.assign("parent", weighted))
        assertEquals(b, allocation.assign("other", weighted))
        assertEquals(a, allocation.assign("parent", weighted))
        assertEquals(b, allocation.assign("parent", group.copy(id = "other")))
    }

    @Test fun `editing weighted members resets state but keeps the first follower slot`() {
        val allocation = RouteGroupAllocation(null)
        val weighted = group.copy(strategy = com.aharou.feature.settings.domain.model.ModelRouteStrategy.WEIGHTED)
        allocation.assign("parent", weighted)
        allocation.assign("parent", weighted)
        val changed = weighted.copy(models = listOf(weighted.models[0].copy(weight = 4), weighted.models[1]))
        assertEquals(b, allocation.peek("parent", changed))
        assertEquals(b, allocation.assign("parent", changed))
        assertEquals(a, allocation.assign("parent", changed))
    }

    @Test fun `legacy stored groups reserve with round robin by default`() = runTest {
        val legacy = ModelRouteGroupCodec.decode(
            """[{"id":"legacy","name":"Old","models":[{"providerId":"one","model":"A"},{"providerId":"two","model":"B"}]}]"""
        ).single()
        val configs = mapOf(
            "one" to AIProviderConfig(
                id = "one", name = "one", type = ProviderType.OPENAI, apiKey = "test-key",
                baseUrl = "https://example.invalid", defaultModel = "A", models = listOf("A"),
            ),
            "two" to AIProviderConfig(
                id = "two", name = "two", type = ProviderType.OPENAI, apiKey = "test-key",
                baseUrl = "https://example.invalid", defaultModel = "B", models = listOf("B"),
            ),
        )
        val allocation = RouteGroupAllocation(null)

        assertEquals(ModelRouteStrategy.ROUND_ROBIN, legacy.strategy)
        assertEquals(
            listOf("one", "two", "one"),
            listOf(
                allocation.reserveRequest(legacy) { configs[it] }.id,
                allocation.reserveRequest(legacy) { configs[it] }.id,
                allocation.reserveRequest(legacy) { configs[it] }.id,
            ),
        )
    }

    @Test fun `drain reservation advances only after failure and stays on committed member`() = runTest {
        val drain = group.copy(strategy = ModelRouteStrategy.DRAIN, models = group.models.take(2))
        val configs = drain.models.associate { member ->
            member.providerId to AIProviderConfig(
                id = member.providerId, name = member.providerId, type = ProviderType.OPENAI, apiKey = "test-key",
                baseUrl = "https://example.invalid", defaultModel = member.model, models = listOf(member.model),
            )
        }
        val allocation = RouteGroupAllocation(null)
        suspend fun reserve() = allocation.reserveRequest(drain) { configs[it] }

        assertEquals("one", reserve().id)
        allocation.failRequest(drain, "one", "A")
        assertEquals("two", reserve().id)
        allocation.commitRequest(drain, "two", "B")
        assertEquals("two", reserve().id)
    }

    @Test fun `drain cursor ignores previous group member order`() = runTest {
        val oldGroup = group.copy(strategy = ModelRouteStrategy.DRAIN, models = group.models.take(2))
        val newGroup = oldGroup.copy(models = oldGroup.models.reversed())
        val configs = oldGroup.models.associate { member ->
            member.providerId to AIProviderConfig(
                id = member.providerId, name = member.providerId, type = ProviderType.OPENAI, apiKey = "test-key",
                baseUrl = "https://example.invalid", defaultModel = member.model, models = listOf(member.model),
            )
        }
        val allocation = RouteGroupAllocation(null)
        var available = configs - oldGroup.models.first().providerId

        assertEquals("two", allocation.reserveRequest(oldGroup) { available[it] }.id)
        available = configs
        assertEquals("two", allocation.reserveRequest(newGroup) { available[it] }.id)
    }

    @Test fun `concurrent request reservations share one group cursor`() = runTest {
        for (strategy in listOf(
            ModelRouteStrategy.ROTATE,
            ModelRouteStrategy.ROUND_ROBIN,
            ModelRouteStrategy.WEIGHTED
        )) {
            val allocation = RouteGroupAllocation(null)
            val route = group.copy(strategy = strategy, models = group.models.take(2))
            val configs = route.models.associate { member ->
                member.providerId to AIProviderConfig(
                    id = member.providerId, name = member.providerId, type = ProviderType.OPENAI, apiKey = "test-key",
                    baseUrl = "https://example.invalid", defaultModel = member.model, models = listOf(member.model),
                )
            }
            val selected = List(60) {
                async {
                    allocation.reserveRequest(route) { id ->
                        yield()
                        configs[id]
                    }.id
                }
            }.awaitAll()

            assertEquals(mapOf("one" to 30, "two" to 30), selected.groupingBy { it }.eachCount())
            assertEquals("one", allocation.reserveRequest(route) { configs[it] }.id)
        }
    }

    @Test fun `concurrent parent allocations have no lost advances`() {
        val allocation = RouteGroupAllocation(null)
        val executor = Executors.newFixedThreadPool(6)
        try {
            val results = executor.invokeAll(List(80) { Callable { allocation.assign("parent", group) } })
                .map { it.get() }.groupingBy { it }.eachCount()
            assertEquals(mapOf(a to 26, b to 27, c to 27), results)
            assertEquals(a, allocation.assign("parent", group))
        } finally {
            executor.shutdownNow()
        }
    }
}
