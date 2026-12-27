package com.aharou.feature.agent.domain.model

import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.model.ModelRouteStrategy
import com.aharou.feature.settings.domain.model.ProviderType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class RouteGroupExecutionRegressionTest {
    private val a = ModelRouteMember("p1", "model-a")
    private val b = ModelRouteMember("p2", "model-b")
    private val models = listOf(a, b)

    private fun group(strategy: ModelRouteStrategy) = ModelRouteGroup("g", "g", models, strategy)

    private fun provider(member: ModelRouteMember, enabled: Boolean = true) = AIProviderConfig(
        id = member.providerId,
        name = member.providerId,
        type = ProviderType.OPENAI,
        apiKey = "test-key",
        baseUrl = "https://route.invalid",
        defaultModel = member.model,
        models = listOf(member.model),
        isEnabled = enabled,
    )

    @Test
    fun `main round robin starts at first model and alternates the complete sequence`() = runTest {
        val allocation = RouteGroupAllocation(null)
        val route = group(ModelRouteStrategy.ROUND_ROBIN)
        val providers = models.associate { it.providerId to provider(it) }

        val selected = List(6) {
            allocation.resolveOrdered("main", route, providers::get).id
        }

        assertEquals(listOf("p1", "p2", "p1", "p2", "p1", "p2"), selected)
    }
}
