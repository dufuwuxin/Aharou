package com.aharou.feature.settings.domain.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** An ordered set of public provider/model references used as one selectable model. */
enum class ModelRouteStrategy { ROUND_ROBIN, WEIGHTED }

data class ModelRouteGroup(
    val id: String,
    val name: String,
    val models: List<ModelRouteMember>,
    val strategy: ModelRouteStrategy = ModelRouteStrategy.ROUND_ROBIN,
    val retryOtherOnFailure: Boolean = false,
    val raceAllModels: Boolean = false,
    val raceWifiOnly: Boolean = true,
) {
    val selectionId: String get() = "route:$id"
    fun raceEnabledOn(isWifi: Boolean): Boolean = raceAllModels && (!raceWifiOnly || isWifi)

    companion object {
        fun idFromSelection(selectionId: String): String? =
            selectionId.takeIf { it.startsWith("route:") }?.removePrefix("route:")?.takeIf { it.isNotBlank() }
    }
}

data class ModelRouteMember(val providerId: String, val model: String, val weight: Int = 1)

data class ModelRouteGroupForm(
    val name: String,
    val models: List<ModelRouteMember>,
    val strategy: ModelRouteStrategy = ModelRouteStrategy.ROUND_ROBIN,
    val retryOtherOnFailure: Boolean = false,
    val raceAllModels: Boolean = false,
    val raceWifiOnly: Boolean = true,
)

/** Stable JSON codec shared by DataStore and the config bridge. */
object ModelRouteGroupCodec {
    private val json = Json { ignoreUnknownKeys = false }

    fun encode(groups: List<ModelRouteGroup>): String = buildJsonArray {
        groups.forEach { group ->
            add(buildJsonObject {
                put("id", JsonPrimitive(group.id))
                put("name", JsonPrimitive(group.name))
                put("models", members(group.models))
                put("strategy", JsonPrimitive(group.strategy.name.lowercase()))
                put("retryOtherOnFailure", JsonPrimitive(group.retryOtherOnFailure))
                put("raceAllModels", JsonPrimitive(group.raceAllModels))
                put("raceWifiOnly", JsonPrimitive(group.raceWifiOnly))
            })
        }
    }.toString()

    fun decode(raw: String): List<ModelRouteGroup> {
        if (raw.isBlank()) return emptyList()
        return json.parseToJsonElement(raw).jsonArray.map { item ->
            val value = item.jsonObject
            ModelRouteGroupCodec.validate(ModelRouteGroup(
                id = value.requiredText("id"),
                name = value.requiredText("name"),
                models = decodeMembers(value["models"] ?: error("models is required")),
                strategy = value["strategy"]?.jsonPrimitive?.content?.let(::parseStrategy)
                    ?: ModelRouteStrategy.ROUND_ROBIN,
                retryOtherOnFailure = value.booleanOrDefault("retryOtherOnFailure", false),
                raceAllModels = value.booleanOrDefault("raceAllModels", false),
                raceWifiOnly = value.booleanOrDefault("raceWifiOnly", true),
            ))
        }
    }

    fun form(group: ModelRouteGroup): JsonObject = buildJsonObject {
        put("name", JsonPrimitive(group.name))
        put("models", members(group.models))
        put("strategy", JsonPrimitive(group.strategy.name.lowercase()))
        put("retryOtherOnFailure", JsonPrimitive(group.retryOtherOnFailure))
        put("raceAllModels", JsonPrimitive(group.raceAllModels))
        put("raceWifiOnly", JsonPrimitive(group.raceWifiOnly))
    }

    fun parseForm(raw: String): ModelRouteGroupForm {
        val value = json.parseToJsonElement(raw).jsonObject
        require(value.keys.all { it in setOf("name", "models", "strategy", "retryOtherOnFailure", "raceAllModels", "raceWifiOnly") } && value.keys.containsAll(setOf("name", "models"))) {
            "model route form fields are invalid"
        }
        val form = ModelRouteGroupForm(
            name = value.requiredText("name").trim(),
            models = decodeMembers(value["models"] ?: error("models is required")),
            strategy = value["strategy"]?.let { parseStrategy(it.jsonPrimitive.content) }
                ?: ModelRouteStrategy.ROUND_ROBIN,
            retryOtherOnFailure = value.booleanOrDefault("retryOtherOnFailure", false),
            raceAllModels = value.booleanOrDefault("raceAllModels", false),
            raceWifiOnly = value.booleanOrDefault("raceWifiOnly", true),
        )
        require(form.name.isNotBlank()) { "name must not be blank" }
        require(form.name.length <= 80) { "name is too long" }
        require(form.models.isNotEmpty()) { "models must not be empty" }
        require(form.models.none { it.providerId.startsWith("route:") }) { "providerId must be a real provider id" }
        return form
    }

    fun validate(group: ModelRouteGroup): ModelRouteGroup {
        require(group.id.isNotBlank() && !group.id.contains(':')) { "invalid route id" }
        parseForm(form(group).toString())
        return group
    }

    private fun members(values: List<ModelRouteMember>): JsonArray = buildJsonArray {
        values.forEach { member ->
            add(buildJsonObject {
                put("providerId", JsonPrimitive(member.providerId))
                put("model", JsonPrimitive(member.model))
                if (member.weight != 1) put("weight", JsonPrimitive(member.weight))
            })
        }
    }

    private fun parseStrategy(raw: String): ModelRouteStrategy = when (raw.trim().lowercase()) {
        "round_robin" -> ModelRouteStrategy.ROUND_ROBIN
        "weighted" -> ModelRouteStrategy.WEIGHTED
        else -> error("strategy is unsupported")
    }

    private fun decodeMembers(element: kotlinx.serialization.json.JsonElement): List<ModelRouteMember> =
        element.jsonArray.map { item ->
            val value = item.jsonObject
            require(value.keys.all { it in setOf("providerId", "model", "weight") } &&
                value.keys.containsAll(setOf("providerId", "model"))) { "model reference fields are invalid" }
            val weightValue = value["weight"]
            val weight = when (weightValue) {
                null -> 1
                else -> (weightValue as? JsonPrimitive)?.intOrNull ?: error("weight must be an integer")
            }
            require(weight in 1..1000) { "model weight must be between 1 and 1000" }
            ModelRouteMember(value.requiredText("providerId"), value.requiredText("model"), weight)
                .also { require(it.providerId.isNotBlank() && it.model.isNotBlank()) }
        }

    private fun JsonObject.booleanOrDefault(key: String, default: Boolean): Boolean =
        this[key]?.let { it.jsonPrimitive.booleanOrNull ?: error("$key must be a boolean") } ?: default

    private fun JsonObject.requiredText(key: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("$key must be a string")
}
