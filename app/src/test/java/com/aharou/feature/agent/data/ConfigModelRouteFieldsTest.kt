package com.aharou.feature.agent.data

import com.aharou.core.config.ConfigCollection
import com.aharou.core.config.ConfigRegistry
import com.aharou.core.config.ConfigValue
import com.aharou.core.config.fields.ClosureField
import com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aharou.feature.settings.data.repository.ModelRouteGroupRepository
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.model.ModelRouteStrategy
import io.mockk.*
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class ConfigModelRouteFieldsTest {
    private fun payload(strategy: ModelRouteStrategy): ConfigValue = ConfigValue.Obj(mapOf(
        "name" to ConfigValue.Str("test"),
        "strategy" to ConfigValue.Str(strategy.name.lowercase()),
        "models" to ConfigValue.Arr(listOf(ConfigValue.Obj(mapOf(
            "providerId" to ConfigValue.Str("provider"),
            "model" to ConfigValue.Str("model"),
            "weight" to ConfigValue.Int(3),
        )))),
    ))

    @Test fun configCollectionKeepsRouteStrategyAndWeightForCreateAndUpdate() {
        val repository = mockk<ModelRouteGroupRepository>()
        val defaults = mockk<DefaultModelSettingsRepository>(relaxed = true)
        val group = ModelRouteGroup("route-id", "test", listOf(ModelRouteMember("provider", "model", 3)), ModelRouteStrategy.WEIGHTED)
        coEvery { repository.create("test", group.models, ModelRouteStrategy.WEIGHTED) } returns group
        coEvery { repository.update("route-id", "test", group.models, ModelRouteStrategy.WEIGHTED) } returns group
        coEvery { repository.get("route-id") } returns group
        val collection = slot<ConfigCollection>()
        val registry = mockk<ConfigRegistry>()
        every { registry.register(capture(collection)) } just runs

        ConfigModelRouteFields(repository, defaults).registerInto(registry)
        assertEquals("route-id", collection.captured.add(payload(ModelRouteStrategy.WEIGHTED)))
        collection.captured.fields("route-id").single().let { field ->
            val read = field.read().jsonString()
            val decoded = Json.parseToJsonElement(read).toString()
            assertEquals(true, decoded.contains("weighted"))
            assertEquals(true, decoded.contains("weight"))
            field.write(payload(ModelRouteStrategy.WEIGHTED))
        }
        coVerify(exactly = 1) { repository.create("test", group.models, ModelRouteStrategy.WEIGHTED) }
        coVerify(exactly = 1) { repository.update("route-id", "test", group.models, ModelRouteStrategy.WEIGHTED) }
        verify(exactly = 1) { registry.register(any<ConfigCollection>()) }
    }
}
