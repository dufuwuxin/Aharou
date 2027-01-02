package com.aharou.feature.settings.data.repository

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aharou.core.datastore.preferencesCorruptionHandler
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.model.RouteGroupAllocation
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.model.ModelRouteStrategy
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.defaultModelDataStore by preferencesDataStore(
    name = "default_model_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/**
 * 持久化「新会话默认模型」（providerId + model 两字符串）。
 *
 * 用户在空会话中切换模型时，除绑定当前会话外还会写入此处；之后新建会话
 * 默认绑定该模型（见 AIAgentViewModel.createSession）。未设置时新建会话不绑定，
 * 回退全局 active provider。DataStore 用法与 VisionModelSettingsRepository 一致。
 */
@Singleton
class DefaultModelSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val routeGroupRepository: ModelRouteGroupRepository,
    private val allocation: RouteGroupAllocation,
) {
    private companion object {
        val PROVIDER_ID_KEY = stringPreferencesKey("default_provider_id")
        val MODEL_KEY = stringPreferencesKey("default_model")
    }

    /** 当前持久化的新会话默认 providerId 流；未设置时为空字符串。 */
    val providerIdFlow: Flow<String> = context.defaultModelDataStore.data.map { it[PROVIDER_ID_KEY] ?: "" }

    /** 当前持久化的新会话默认 model 流；未设置时为空字符串。 */
    val modelFlow: Flow<String> = context.defaultModelDataStore.data.map { it[MODEL_KEY] ?: "" }

    val routeGroupsFlow: Flow<List<ModelRouteGroup>> = routeGroupRepository.groups

    /** 读取失败也必须使预览失效，不能让上一次有效组掩盖损坏配置。 */
    val routeGroupInvalidations: Flow<Unit> = routeGroupRepository.readState.map { }

    suspend fun getRouteGroup(id: String): ModelRouteGroup? = routeGroupRepository.get(id)

    suspend fun routeForSession(sessionId: String): String? = routeGroupRepository.routeForSession(sessionId)

    internal suspend fun <T> withRequestLock(session: ChatSessionEntity?, block: suspend () -> T): T {
        val sessionId = session?.id.orEmpty()
        val selection = session?.providerId?.takeIf(String::isNotBlank) ?: getDefaultProviderId()
        val routeId = routeGroupRepository.routeForSession(sessionId)
            ?: ModelRouteGroup.idFromSelection(selection)
            ?: return block()
        return allocation.withRequestLock(sessionId, routeId, block)
    }

    suspend fun bindSessionRoute(sessionId: String, routeId: String?) =
        routeGroupRepository.bindSessionRoute(sessionId, routeId)

    suspend fun isRouteSelection(session: com.aharou.feature.agent.data.local.entity.ChatSessionEntity?): Boolean =
        (session?.let { routeForSession(it.id) } != null) ||
            (session?.providerId?.takeIf(String::isNotBlank) ?: getDefaultProviderId()).startsWith("route:")

    suspend fun resolveRouting(
        session: com.aharou.feature.agent.data.local.entity.ChatSessionEntity?,
        providers: AIProviderRepository,
    ): AIProviderConfig? {
        session?.let { current ->
            routeForSession(current.id)?.let { id ->
                val preferred = if (current.parentId != null && routeGroupRepository.isAllocatedMember(current.id)) {
                    val providerId = current.providerId
                    val model = current.model
                    if (providerId != null && model != null) ModelRouteMember(providerId, model) else null
                } else null
                return resolveRoute("route:$id", current.id, providers, preferred)
            }
        }
        val selection = session?.providerId?.takeIf(String::isNotBlank) ?: getDefaultProviderId()
        if (selection.startsWith("route:")) {
            val recipientId = session?.id ?: "recipient:global"
            return resolveRoute(selection, recipientId, providers)
        }
        if (session?.parentId != null && routeGroupRepository.isAllocatedMember(session.id)) {
            val provider = session.providerId?.let {
                providers.getProviderById(it)
            } ?: error("MODEL_ROUTE_ASSIGNED_PROVIDER_REMOVED")
            check(
                provider.isEnabled && provider.hasUsableApiKey && session.model in provider.models
            ) {
                "MODEL_ROUTE_ASSIGNED_MODEL_UNAVAILABLE"
            }
            return provider.copy(selectedModel = requireNotNull(session.model))
        }
        return null
    }

    suspend fun reserveRouting(
        session: ChatSessionEntity?,
        providers: AIProviderRepository,
        selectionOverride: String? = null,
    ): AIProviderConfig? {
        if (session?.parentId != null && routeGroupRepository.isAllocatedMember(session.id)) {
            return resolveRouting(session, providers)
        }
        val selection = selectionOverride
            ?: routeForSession(session?.id.orEmpty())?.let { "route:$it" }
            ?: session?.providerId?.takeIf(String::isNotBlank)
            ?: getDefaultProviderId()
        val id = ModelRouteGroup.idFromSelection(selection) ?: return null
        val group = getRouteGroup(id) ?: error("MODEL_ROUTE_GROUP_REMOVED")
        val winner = if (group.strategy == ModelRouteStrategy.ORDERED && selectionOverride != null && session != null) {
            routeGroupRepository.successfulRecipientAllocation(session.id, id)
                ?.takeIf { member ->
                    group.models.any { it.providerId == member.providerId && it.model == member.model }
                }
                ?.let { member ->
                    providers.getProviderById(member.providerId)?.takeIf {
                        it.isEnabled && it.hasUsableApiKey && member.model in it.models
                    }?.copy(selectedModel = member.model)
                }
        } else null
        val selected = winner ?: allocation.reserveRequest(
            group,
            findProvider = providers::getProviderById,
            onDrainSelection = { selected ->
                if (session != null) {
                    val member = group.models.first {
                        it.providerId == selected.id && it.model == selected.effectiveModel
                    }
                    check(routeGroupRepository.bindRecipientAllocation(
                        session.id, id, member, expectedGroup = group,
                    )) { "MODEL_ROUTE_GROUP_CHANGED" }
                } else {
                    check(getRouteGroup(id) == group) { "MODEL_ROUTE_GROUP_CHANGED" }
                }
            },
        )
        return selected
    }

    suspend fun resolveRoute(
        selection: String,
        recipientId: String,
        providers: AIProviderRepository,
        preferred: ModelRouteMember? = null,
        excluded: ModelRouteMember? = null,
        replaceExisting: Boolean = false,
    ): AIProviderConfig {
        val id = requireNotNull(ModelRouteGroup.idFromSelection(selection))
        val group = getRouteGroup(id) ?: error("MODEL_ROUTE_GROUP_REMOVED")
        return resolveRouteInGroup(group, recipientId, providers, preferred, excluded, replaceExisting)
    }

    private suspend fun resolveRouteInGroup(
        group: ModelRouteGroup,
        recipientId: String,
        providers: AIProviderRepository,
        preferred: ModelRouteMember?,
        excluded: ModelRouteMember?,
        replaceExisting: Boolean,
    ): AIProviderConfig {
        val ordered = allocation.rankedOrder(group) ?: group.models
        val available = ordered.mapNotNull { member ->
            val provider = providers.getProviderById(member.providerId) ?: return@mapNotNull null
            if (!provider.isEnabled || !provider.hasUsableApiKey || member.model !in
                provider.models) return@mapNotNull null
            member
        }
        if (available.isEmpty()) error("MODEL_ROUTE_MODEL_UNAVAILABLE")
        val assigned = routeGroupRepository.allocateRecipient(
            recipientId = recipientId,
            group = group,
            orderedAvailable = available,
            preferred = preferred,
            excluded = excluded,
            replaceExisting = replaceExisting,
        )
        val provider = providers.getProviderById(assigned.providerId) ?: error("MODEL_ROUTE_PROVIDER_REMOVED")
        check(provider.isEnabled && provider.hasUsableApiKey && assigned.model in provider.models) {
            "MODEL_ROUTE_MODEL_UNAVAILABLE"
        }
        return provider.copy(selectedModel = assigned.model)
    }

    suspend fun commitRoute(
        session: ChatSessionEntity?,
        providerId: String? = null,
        model: String? = null,
        selectionOverride: String? = null,
        bindSessionRoute: Boolean = true,
        expectedGroup: ModelRouteGroup? = null,
    ): Boolean {
        val selection = selectionOverride
            ?: routeGroupRepository.routeForSession(session?.id.orEmpty())?.let { "route:$it" }
            ?: session?.providerId?.takeIf { it.isNotBlank() }
            ?: getDefaultProviderId()
        val id = ModelRouteGroup.idFromSelection(selection) ?: return false
        val group = getRouteGroup(id) ?: return false
        if (expectedGroup != null && group != expectedGroup) return false
        val sessionId = session?.id ?: return false
        val selectedProvider = providerId ?: session.providerId.orEmpty()
        val selectedModel = model ?: session.model.orEmpty()
        if (selectedProvider.isBlank() || selectedModel.isBlank()) return false
        val weight = group.models.firstOrNull {
            it.providerId == selectedProvider && it.model == selectedModel
        }?.weight ?: 1
        val member = ModelRouteMember(selectedProvider, selectedModel, weight)
        val committed = when {
            bindSessionRoute -> routeGroupRepository.commitRecipientRoute(sessionId, id, member, group)
            group.strategy == ModelRouteStrategy.ORDERED ->
                routeGroupRepository.commitRecipientWinner(sessionId, id, member, group)
            else -> routeGroupRepository.bindRecipientAllocation(sessionId, id, member, group)
        }
        if (!committed) return false
        if (session.parentId == null || !routeGroupRepository.isAllocatedMember(session.id)) {
            allocation.commitRequest(group, selectedProvider, selectedModel)
        }
        return true
    }

    /**
     * 路由组分配失败后推进到下一候选；仅当该会话绑定的是路由组时生效。
     * 返回是否推进了候选（非路由组返回 false，调用方按原失败处理）。
     */
    suspend fun advanceRoute(session: ChatSessionEntity?, providers: AIProviderRepository): Boolean {
        val providerId = routeGroupRepository.routeForSession(session?.id.orEmpty())
            ?.let { "route:$it" }
            ?: session?.providerId?.takeIf { it.isNotBlank() }
            ?: getDefaultProviderId()
        val id = ModelRouteGroup.idFromSelection(providerId) ?: return false
        val sessionId = session?.id ?: return false
        val group = getRouteGroup(id) ?: return false
        val selected = routeGroupRepository.recipientAllocation(sessionId, id)
            ?: ModelRouteMember(session.providerId.orEmpty(), session.model.orEmpty())
        if (selected.providerId.isBlank() || selected.model.isBlank()) return false
        if (group.strategy == ModelRouteStrategy.DRAIN &&
            (session.parentId == null || !routeGroupRepository.isAllocatedMember(session.id))) {
            allocation.failRequest(group, selected.providerId, selected.model)
            return true
        }
        resolveRouteInGroup(
            group = group,
            recipientId = sessionId,
            providers = providers,
            preferred = null,
            excluded = selected,
            replaceExisting = true,
        )
        return true
    }

    /** 写入新会话默认模型（设空字符串即等同 [clear]）。 */
    suspend fun setDefaultModel(providerId: String, model: String) {
        context.defaultModelDataStore.edit {
            it[PROVIDER_ID_KEY] = providerId
            it[MODEL_KEY] = model
        }
    }

    suspend fun clearRoute(id: String) {
        context.defaultModelDataStore.edit {
            if (it[PROVIDER_ID_KEY] == "route:$id") { it.remove(PROVIDER_ID_KEY); it.remove(MODEL_KEY) }
        }
    }

    /** 清空配置——新建会话回退到全局 active provider。 */
    suspend fun clear() {
        context.defaultModelDataStore.edit {
            it.remove(PROVIDER_ID_KEY)
            it.remove(MODEL_KEY)
        }
    }

    /** 读取一次当前新会话默认 providerId（冷读用）。 */
    suspend fun getDefaultProviderId(): String = providerIdFlow.first()

    /** 读取一次当前新会话默认 model（冷读用）。 */
    suspend fun getDefaultModel(): String = modelFlow.first()
}
