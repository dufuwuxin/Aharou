package com.aharou.feature.agent.domain.tool.subagent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Safe main-agent receipt: preserve actionable stage status without leaking member bodies. */
internal object TeamRunPublicResult {
    fun render(data: JsonObject, team: JsonElement): JsonObject = buildJsonObject {
        put("team", team)
        for (key in listOf("state", "runId", "reworkRounds", "reason")) data[key]?.let { put(key, it) }
        val history = data["history"] as? JsonArray ?: return@buildJsonObject
        put("stages", buildJsonArray {
            history.forEach { raw ->
                val item = raw as? JsonObject ?: return@forEach
                val result = item["result"] as? JsonObject
                add(buildJsonObject {
                    for (key in listOf("stage", "node", "round", "error", "message")) item[key]?.let { put(key, it) }
                    result?.get("state")?.let { put("state", it) }
                    result?.get("layers")?.let { put("layers", it) }
                    (result?.get("taskStates") as? JsonObject)?.let { put("taskStates", it) }
                    (result?.get("error") ?: item["error"])?.let { put("error", it) }
                    (result?.get("message") ?: item["message"])?.let { put("message", it) }
                })
            }
        })
    }
}
