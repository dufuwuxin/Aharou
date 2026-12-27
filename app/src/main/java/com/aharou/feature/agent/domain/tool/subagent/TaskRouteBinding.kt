package com.aharou.feature.agent.domain.tool.subagent

import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.model.RouteModelBinding
import com.aharou.feature.agent.domain.model.RouteGroupAllocation
import com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aharou.feature.settings.data.repository.ModelRouteGroupRepository
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TaskRouteBinding @Inject constructor(
    private val groups: ModelRouteGroupRepository,
    private val defaults: DefaultModelSettingsRepository,
    private val providers: AIProviderRepository,
    private val allocation: RouteGroupAllocation,
) {
    data class Selection(
        val binding: RouteModelBinding,
        val recipientId: String,
        val group: ModelRouteGroup?,
        val ordered: Boolean,
    )

    suspend fun prepare(
        parent: ChatSessionEntity,
        provider: String?,
        model: String?,
        recipientId: String = parent.id,
    ): Selection {
        val selectedGroup = provider?.let { ModelRouteGroup.idFromSelection(it) }
        val fixedProvider = provider.takeIf { selectedGroup == null }
        val selection = provider?.takeIf { selectedGroup != null } ?: parent.providerId?.takeIf { it.isNotBlank() } ?: defaults.getDefaultProviderId()
        val id = selectedGroup ?: groups.routeForSession(parent.id) ?: ModelRouteGroup.idFromSelection(selection)
        if (id == null) return Selection(RouteModelBinding(provider, model), recipientId, null, false)
        val group = groups.get(id) ?: error("MODEL_ROUTE_GROUP_REMOVED")
        val ordered = fixedProvider == null && model == null
        val binding = if (ordered) {
            val available = (allocation.rankedOrder(group) ?: group.models).filter { member ->
                val config = providers.getProviderById(member.providerId)
                config != null && config.isEnabled && config.hasUsableApiKey && member.model in config.models
            }
            val member = groups.allocateRecipient(
                recipientId = recipientId,
                group = group,
                orderedAvailable = available,
            )
            RouteModelBinding(member.providerId, member.model)
        } else {
            val all = providers.getAllProviders().first()
            val chosenProvider = fixedProvider ?: group.models.firstOrNull { it.model == model }?.providerId
                ?: all.firstOrNull { model in it.models && it.isEnabled && it.hasUsableApiKey }?.id
                ?: error("MODEL_ROUTE_FIXED_MODEL_UNAVAILABLE")
            val config = all.firstOrNull { it.id == chosenProvider } ?: error("MODEL_ROUTE_PROVIDER_REMOVED")
            RouteModelBinding(chosenProvider, model ?: config.effectiveModel)
        }
        val config = providers.getProviderById(requireNotNull(binding.providerId)) ?: error("MODEL_ROUTE_PROVIDER_REMOVED")
        check(config.isEnabled && config.hasUsableApiKey && binding.model in config.models) { "MODEL_ROUTE_MODEL_UNAVAILABLE" }
        return Selection(binding, recipientId, group, ordered)
    }

    suspend fun saveMember(session: ChatSessionEntity, selection: Selection, save: suspend () -> Unit) {
        if (selection.group == null) { save(); return }
        try {
            groups.markMember(session.id, true)
            if (selection.ordered) groups.bindSessionRoute(session.id, selection.group.id)
            save()
        } catch (failure: Throwable) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                if (selection.ordered) {
                    try { groups.clearRecipientAllocation(selection.recipientId, selection.group.id) } catch (cleanupFailure: Throwable) {
                        if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
                    }
                    try { groups.bindSessionRoute(session.id, null) } catch (cleanupFailure: Throwable) {
                        if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
                    }
                }
                try { groups.markMember(session.id, false) } catch (cleanupFailure: Throwable) {
                    if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
                }
            }
            throw failure
        }
    }

}
