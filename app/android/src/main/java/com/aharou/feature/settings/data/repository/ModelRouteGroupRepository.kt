package com.aharou.feature.settings.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aharou.core.datastore.preferencesCorruptionHandler
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ModelRouteGroupCodec
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.model.ModelRouteStrategy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private val Context.modelRouteGroupDataStore by preferencesDataStore(
    name = "model_route_groups_prefs",
    corruptionHandler = preferencesCorruptionHandler,
)

class ModelRouteGroupDataException(cause: Exception) : IllegalStateException("MODEL_ROUTE_GROUP_DATA_INVALID", cause)

@Singleton
class ModelRouteGroupRepository internal constructor(
    private val dataStore: DataStore<Preferences>,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(context.modelRouteGroupDataStore)

    private companion object {
        val GROUPS_KEY = stringPreferencesKey("groups_json")
        val MEMBERS_KEY = androidx.datastore.preferences.core.stringSetPreferencesKey("allocated_member_sessions")
        const val RECIPIENT_PREFIX = "recipient_route_"
        const val RECIPIENT_WINNER_PREFIX = "recipient_winner_"
        const val SESSION_ROUTE_PREFIX = "route_session_"
    }
    val readState: Flow<Result<List<ModelRouteGroup>>> = dataStore.data.map { preferences ->
        try {
            Result.success(preferences.readGroups())
        } catch (failure: ModelRouteGroupDataException) {
            Result.failure(failure)
        }
    }

    // Existing list subscribers keep the last valid value; corruption is exposed through readState.
    val groups: Flow<List<ModelRouteGroup>> = readState.mapNotNull { it.getOrNull() }

    suspend fun isAllocatedMember(session: String): Boolean = session in dataStore.data.first()[MEMBERS_KEY].orEmpty()

    suspend fun routeForSession(session: String): String? =
        dataStore.data.first()[stringPreferencesKey("route_session_$session")]

    suspend fun bindSessionRoute(session: String, routeId: String?) {
        require(session.isNotBlank())
        dataStore.edit { preferences ->
            val key = stringPreferencesKey(SESSION_ROUTE_PREFIX + session)
            if (routeId.isNullOrBlank()) {
                preferences.remove(key)
            } else {
                preferences.checkRouteExists(routeId)
                preferences[key] = routeId
            }
        }
    }

    suspend fun bindSessionRoute(session: String, group: ModelRouteGroup) {
        require(session.isNotBlank())
        val key = stringPreferencesKey(SESSION_ROUTE_PREFIX + session)
        check(editRecipientRoute(group.id, group) { it[key] = group.id }) {
            "MODEL_ROUTE_GROUP_CHANGED"
        }
    }

    suspend fun clearSessionRouteAllocations(session: String) {
        require(session.isNotBlank())
        val routeKey = stringPreferencesKey(SESSION_ROUTE_PREFIX + session)
        val suffix = "_${digest(session)}"
        dataStore.edit { preferences ->
            preferences.remove(routeKey)
            preferences.asMap().keys.filter {
                (it.name.startsWith(RECIPIENT_PREFIX) || it.name.startsWith(RECIPIENT_WINNER_PREFIX)) &&
                    it.name.endsWith(suffix)
            }.forEach { preferences.remove(it) }
            val allocated = preferences[MEMBERS_KEY].orEmpty() - session
            if (allocated.isEmpty()) preferences.remove(MEMBERS_KEY) else preferences[MEMBERS_KEY] = allocated
        }
    }

    suspend fun markMember(session: String, allocated: Boolean) {
        dataStore.edit {
            val current = it[MEMBERS_KEY].orEmpty()
            it[MEMBERS_KEY] = if (allocated) current + session else current - session
        }
    }

    suspend fun allocateRecipient(
        recipientId: String,
        group: ModelRouteGroup,
        orderedAvailable: List<ModelRouteMember>,
        preferred: ModelRouteMember? = null,
        excluded: ModelRouteMember? = null,
        replaceExisting: Boolean = false,
    ): ModelRouteMember {
        require(recipientId.isNotBlank())
        require(orderedAvailable.isNotEmpty()) { "MODEL_ROUTE_MODEL_UNAVAILABLE" }
        val prefix = recipientPrefix(group.id)
        val assignmentKey = stringPreferencesKey(prefix + digest(recipientId))
        var selected: ModelRouteMember? = null
        dataStore.edit { preferences ->
            val current = preferences.readGroups().firstOrNull { it.id == group.id }
            check(current != null) { "MODEL_ROUTE_GROUP_REMOVED" }
            check(current == group) { "MODEL_ROUTE_GROUP_CHANGED" }
            val candidates = orderedAvailable.distinctBy { it.providerId to it.model }
            val existing = preferences[assignmentKey]?.let(::decodeMember)?.takeIf { it in candidates }
            val chosen = existing?.takeIf { !replaceExisting && it != excluded }
                ?: preferred?.takeIf { it in candidates && it != excluded } ?: run {
                val choices = if (excluded != null && candidates.any { it != excluded }) candidates.filterNot { it ==
                    excluded } else candidates
                val counts = mutableMapOf<ModelRouteMember, Int>()
                preferences.asMap().forEach { (key, value) ->
                    if (key.name.startsWith(prefix) && value is String) {
                        decodeMember(value)?.takeIf { it in candidates }?.let { counts[it] = (counts[it] ?: 0) + 1 }
                    }
                }
                choices.minWithOrNull(
                    compareBy<ModelRouteMember> { member ->
                        val weight = if (group.strategy ==
                            ModelRouteStrategy.WEIGHTED) member.weight.coerceAtLeast(1) else 1
                        (counts[member] ?: 0).toDouble() / weight
                    }.thenBy { candidates.indexOf(it) }
                ) ?: error("MODEL_ROUTE_MODEL_UNAVAILABLE")
            }
            preferences[assignmentKey] = encodeMember(chosen)
            selected = chosen
        }
        return requireNotNull(selected)
    }

    suspend fun recipientAllocation(recipientId: String, groupId: String): ModelRouteMember? {
        if (recipientId.isBlank()) return null
        val key = stringPreferencesKey(recipientPrefix(groupId) + digest(recipientId))
        return dataStore.data.first()[key]?.let(::decodeMember)
    }

    suspend fun successfulRecipientAllocation(recipientId: String, groupId: String): ModelRouteMember? {
        if (recipientId.isBlank()) return null
        val key = stringPreferencesKey(successfulRecipientPrefix(groupId) + digest(recipientId))
        return dataStore.data.first()[key]?.let(::decodeMember)
    }

    suspend fun clearRecipientAllocation(recipientId: String, groupId: String) {
        if (recipientId.isBlank()) return
        val recipientHash = digest(recipientId)
        dataStore.edit {
            it.remove(stringPreferencesKey(recipientPrefix(groupId) + recipientHash))
            it.remove(stringPreferencesKey(successfulRecipientPrefix(groupId) + recipientHash))
        }
    }

    suspend fun bindRecipientAllocation(
        recipientId: String,
        groupId: String,
        member: ModelRouteMember,
        expectedGroup: ModelRouteGroup? = null,
    ): Boolean {
        require(recipientId.isNotBlank())
        val key = stringPreferencesKey(recipientPrefix(groupId) + digest(recipientId))
        return editRecipientRoute(groupId, expectedGroup) { it[key] = encodeMember(member) }
    }

    suspend fun commitRecipientWinner(
        recipientId: String,
        groupId: String,
        member: ModelRouteMember,
        expectedGroup: ModelRouteGroup? = null,
    ): Boolean {
        require(recipientId.isNotBlank())
        val recipientHash = digest(recipientId)
        val allocationKey = stringPreferencesKey(recipientPrefix(groupId) + recipientHash)
        val winnerKey = stringPreferencesKey(successfulRecipientPrefix(groupId) + recipientHash)
        var committed = false
        dataStore.edit { preferences ->
            val current = preferences.readGroups().firstOrNull { it.id == groupId } ?: return@edit
            if (expectedGroup != null && current != expectedGroup) return@edit
            preferences[allocationKey] = encodeMember(member)
            preferences[winnerKey] = encodeMember(member)
            committed = true
        }
        return committed
    }

    suspend fun commitRecipientRoute(
        recipientId: String,
        groupId: String,
        member: ModelRouteMember,
        expectedGroup: ModelRouteGroup? = null,
    ): Boolean {
        require(recipientId.isNotBlank())
        val allocationKey = stringPreferencesKey(recipientPrefix(groupId) + digest(recipientId))
        val routeKey = stringPreferencesKey(SESSION_ROUTE_PREFIX + recipientId)
        return editRecipientRoute(groupId, expectedGroup) {
            it[allocationKey] = encodeMember(member)
            it[routeKey] = groupId
        }
    }

    private suspend fun editRecipientRoute(
        groupId: String,
        expectedGroup: ModelRouteGroup?,
        write: (MutablePreferences) -> Unit,
    ): Boolean {
        var committed = false
        dataStore.edit { preferences ->
            val current = preferences.readGroups().firstOrNull { it.id == groupId }
            if (expectedGroup == null) {
                check(current != null) { "MODEL_ROUTE_GROUP_REMOVED" }
            } else if (current != expectedGroup) return@edit
            write(preferences)
            committed = true
        }
        return committed
    }

    suspend fun snapshot(): List<ModelRouteGroup> = readState.first().getOrThrow()

    suspend fun get(id: String): ModelRouteGroup? = snapshot().firstOrNull { it.id == id }

    suspend fun create(
        name: String,
        models: List<ModelRouteMember>,
        strategy: ModelRouteStrategy = ModelRouteStrategy.ROUND_ROBIN,
        retryOtherOnFailure: Boolean = false,
        raceAllModels: Boolean = false,
        raceWifiOnly: Boolean = true,
    ): ModelRouteGroup {
        val group = ModelRouteGroup(
            UUID.randomUUID().toString(),
            name.trim(),
            models,
            strategy,
            retryOtherOnFailure,
            raceAllModels,
            raceWifiOnly
        ).let(ModelRouteGroupCodec::validate)
        dataStore.edit { preferences ->
            val current = preferences.readGroups()
            preferences[GROUPS_KEY] = ModelRouteGroupCodec.encode(current + group)
        }
        return group
    }

    suspend fun update(
        id: String,
        name: String,
        models: List<ModelRouteMember>,
        strategy: ModelRouteStrategy = ModelRouteStrategy.ROUND_ROBIN,
        retryOtherOnFailure: Boolean = false,
        raceAllModels: Boolean = false,
        raceWifiOnly: Boolean = true,
    ): ModelRouteGroup {
        val nextGroup = ModelRouteGroup(
            id,
            name.trim(),
            models,
            strategy,
            retryOtherOnFailure,
            raceAllModels,
            raceWifiOnly
        ).let(ModelRouteGroupCodec::validate)
        dataStore.edit { preferences ->
            val current = preferences.readGroups()
            require(current.any { it.id == id }) { "model route group not found: $id" }
            preferences[GROUPS_KEY] = ModelRouteGroupCodec.encode(current.map { if (it.id == id) nextGroup else it })
            val winnerPrefix = successfulRecipientPrefix(id)
            preferences.asMap().keys.filter { it.name.startsWith(winnerPrefix) }
                .forEach { preferences.remove(it) }
        }
        return nextGroup
    }

    suspend fun delete(id: String): Boolean {
        var removed = false
        dataStore.edit { preferences ->
            val current = preferences.readGroups()
            if (current.any { it.id == id }) {
                preferences[GROUPS_KEY] = ModelRouteGroupCodec.encode(current.filterNot { it.id == id })
                val allocationPrefix = recipientPrefix(id)
                val winnerPrefix = successfulRecipientPrefix(id)
                preferences.asMap().keys.filter { key ->
                    key.name.startsWith(allocationPrefix) || key.name.startsWith(winnerPrefix) ||
                        (key.name.startsWith(SESSION_ROUTE_PREFIX) && preferences[key] == id)
                }.forEach { preferences.remove(it) }
                removed = true
            }
        }
        return removed
    }

    private fun recipientPrefix(groupId: String): String = "$RECIPIENT_PREFIX${digest(groupId)}_"

    private fun successfulRecipientPrefix(groupId: String): String = "$RECIPIENT_WINNER_PREFIX${digest(groupId)}_"

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private fun encodeMember(member: ModelRouteMember): String = buildJsonObject {
        put("providerId", JsonPrimitive(member.providerId))
        put("model", JsonPrimitive(member.model))
        put("weight", JsonPrimitive(member.weight))
    }.toString()

    private fun decodeMember(raw: String): ModelRouteMember? = runCatching {
        val value = Json.parseToJsonElement(raw).jsonObject
        ModelRouteMember(
            providerId = requireNotNull(value["providerId"]?.jsonPrimitive?.contentOrNull),
            model = requireNotNull(value["model"]?.jsonPrimitive?.contentOrNull),
            weight = value["weight"]?.jsonPrimitive?.intOrNull ?: 1,
        )
    }.getOrNull()

    private fun Preferences.checkRouteExists(id: String) {
        check(readGroups().any { it.id == id }) { "MODEL_ROUTE_GROUP_REMOVED" }
    }

    private fun Preferences.readGroups(): List<ModelRouteGroup> {
        val raw = this[GROUPS_KEY] ?: return emptyList()
        return try {
            require(raw.isNotBlank()) { "model route groups JSON must not be blank" }
            ModelRouteGroupCodec.decode(raw)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            throw ModelRouteGroupDataException(failure)
        }
    }
}
