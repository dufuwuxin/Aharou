package com.aharou.feature.settings.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelRouteGroupTest {
    @Test fun `legacy storage defaults to round robin and unit weight`() {
        val decoded = ModelRouteGroupCodec.decode("""[{"id":"legacy","name":"Old","models":[{"providerId":"p","model":"A"}]}]""").single()
        assertEquals(ModelRouteStrategy.ROUND_ROBIN, decoded.strategy)
        assertEquals(1, decoded.models.single().weight)
    }

    @Test fun `route behavior switches persist and default safely for old config`() {
        val legacy = ModelRouteGroupCodec.decode("""[{"id":"legacy","name":"Old","models":[{"providerId":"p","model":"A"}]}]""").single()
        assertEquals(false, legacy.retryOtherOnFailure)
        assertEquals(false, legacy.raceAllModels)
        assertEquals(true, legacy.raceWifiOnly)
        val group = legacy.copy(retryOtherOnFailure = true, raceAllModels = true, raceWifiOnly = false)
        assertEquals(group, ModelRouteGroupCodec.decode(ModelRouteGroupCodec.encode(listOf(group))).single())
        assertEquals(group.retryOtherOnFailure, ModelRouteGroupCodec.parseForm(ModelRouteGroupCodec.form(group).toString()).retryOtherOnFailure)
        assertEquals(group.raceAllModels, ModelRouteGroupCodec.parseForm(ModelRouteGroupCodec.form(group).toString()).raceAllModels)
        assertEquals(group.raceWifiOnly, ModelRouteGroupCodec.parseForm(ModelRouteGroupCodec.form(group).toString()).raceWifiOnly)
        val wifiOnly = group.copy(raceWifiOnly = true)
        assertEquals(false, wifiOnly.raceEnabledOn(false))
        assertEquals(true, wifiOnly.raceEnabledOn(true))
        assertEquals(true, group.raceEnabledOn(false))
        assertEquals(false, legacy.raceEnabledOn(true))
    }

    @Test fun `legacy config forms default to round robin`() {
        val form = ModelRouteGroupCodec.parseForm("""{"name":"Old","models":[{"providerId":"p","model":"A"}]}""")
        assertEquals(ModelRouteStrategy.ROUND_ROBIN, form.strategy)
    }

    @Test fun `storage preserves weighted strategy and values`() {
        val group = ModelRouteGroup("weighted", "Weighted", listOf(
            ModelRouteMember("p1", "A", 3), ModelRouteMember("p2", "B", 1)
        ), ModelRouteStrategy.WEIGHTED)
        assertEquals(listOf(group), ModelRouteGroupCodec.decode(ModelRouteGroupCodec.encode(listOf(group))))
    }

    @Test fun `storage preserves model order and provider identity`() {
        val group = ModelRouteGroup("test-1", "Ordered", listOf(
            ModelRouteMember("z", "same"), ModelRouteMember("a", "same"), ModelRouteMember("z", "other")
        ))
        assertEquals(listOf(group), ModelRouteGroupCodec.decode(ModelRouteGroupCodec.encode(listOf(group))))
        assertEquals("route:test-1", group.selectionId)
        assertEquals("test-1", ModelRouteGroup.idFromSelection(group.selectionId))
        assertNull(ModelRouteGroup.idFromSelection("provider-1"))
    }

    @Test fun `non-string route references are not accepted as public identifiers`() {
        for (value in listOf("true", "42", "null")) {
            assertTrue(runCatching { ModelRouteGroupCodec.parseForm("""{"name":"Test","strategy":"round_robin","models":[{"providerId":$value,"model":"A"}]}""") }.isFailure)
            assertTrue(runCatching { ModelRouteGroupCodec.parseForm("""{"name":"Test","strategy":"round_robin","models":[{"providerId":"p","model":$value}]}""") }.isFailure)
        }
    }

    @Test fun `config accepts only ordered public model references`() {
        val form = ModelRouteGroupCodec.parseForm("""{"name":"Test","strategy":"round_robin","models":[{"providerId":"z","model":"B"},{"providerId":"a","model":"A"}]}""")
        assertEquals(listOf(ModelRouteMember("z", "B"), ModelRouteMember("a", "A")), form.models)
        assertThrows(IllegalArgumentException::class.java) {
            ModelRouteGroupCodec.parseForm("""{"name":"Test","strategy":"round_robin","models":[{"providerId":"z","model":"B","apiKey":"private"}]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ModelRouteGroupCodec.parseForm("""{"name":"Test","strategy":"round_robin","models":[]}""")
        }
        assertThrows(IllegalStateException::class.java) {
            ModelRouteGroupCodec.parseForm("""{"name":"Test","strategy":"random","models":[{"providerId":"z","model":"B"}]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ModelRouteGroupCodec.parseForm("""{"name":"Test","strategy":"weighted","models":[{"providerId":"z","model":"B","weight":0}]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ModelRouteGroupCodec.parseForm("""{"name":"Test","strategy":"round_robin","models":[{"providerId":"route:nested","model":"B"}]}""")
        }
    }
}
