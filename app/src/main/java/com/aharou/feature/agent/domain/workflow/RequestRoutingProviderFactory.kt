package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.provider.RequestRoute
import com.aharou.feature.agent.domain.provider.RequestRoutingAIProvider
import com.aharou.feature.agent.domain.provider.RouteAIProvider
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import javax.inject.Inject

class RequestRoutingProviderFactory @Inject constructor(
    private val settings: DefaultModelSettingsRepository,
    private val sessions: SessionUseCase,
    private val providers: AIProviderRepository,
    private val networkState: RouteNetworkState,
) {
    suspend fun routeProviderIfConfigured(
        selected: AIProviderConfig,
        sessionId: String?,
        primary: AIProvider,
        createProvider: suspend (AIProviderConfig, String?) -> AIProvider,
    ): AIProvider {
        val session = sessionId?.let { sessions.getSessionById(it) }
        val selection = session?.providerId?.takeIf(String::isNotBlank) ?: settings.getDefaultProviderId()
        val routeId = sessionId?.let { settings.routeForSession(it) } ?: ModelRouteGroup.idFromSelection(selection) ?: return primary
        val group = settings.getRouteGroup(routeId) ?: return primary
        val candidates = group.models.mapNotNull { member ->
            val config = providers.getProviderById(member.providerId) ?: return@mapNotNull null
            if (!config.isEnabled || !config.hasUsableApiKey || member.model !in config.models) return@mapNotNull null
            config.copy(selectedModel = member.model)
        }
        val shouldRace = group.raceEnabledOn(networkState.isWifiConnected())
        if (!shouldRace && !group.retryOtherOnFailure) return primary
        if (candidates.size < 2 && !group.retryOtherOnFailure) return primary
        val routedCandidates = candidates.map { member ->
            val provider = if (member.id == selected.id && member.effectiveModel == selected.effectiveModel) primary
                else RouteMemberProvider(primary, member.id, member.effectiveModel) { createProvider(member, sessionId) }
            member to provider
        }
        val routePrimaryIndex = routedCandidates.indexOfFirst {
            it.first.id == selected.id && it.first.effectiveModel == selected.effectiveModel
        }
        val routePrimary = routedCandidates.getOrNull(routePrimaryIndex) ?: (selected to primary)
        val alternatives = routedCandidates.filterIndexed { index, _ -> index != routePrimaryIndex }.map { it.second }
        return RouteAIProvider(
            routePrimary.second, alternatives, raceAll = shouldRace, retryAlternativesOnRetry = group.retryOtherOnFailure,
            onWinner = { winner ->
                val member = routedCandidates.firstOrNull { it.second === winner }?.first
                if (member != null) sessionId?.let { sid ->
                    sessions.updateProviderModel(sid, member.id, member.effectiveModel)
                    settings.bindSessionRoute(sid, routeId)
                }
            }
        )
    }

    suspend fun createIfConfigured(
        primary: AIProvider,
        sessionId: String?,
        allowed: Boolean,
        resolveProvider: suspend () -> AIProvider,
    ): AIProvider {
        if (!allowed) return primary
        val session = sessionId?.let { sessions.getSessionById(it) }
        if (sessionId == null || settings.routeForSession(sessionId) == null) {
            val selection = session?.providerId?.takeIf(String::isNotBlank)
                ?: settings.getDefaultProviderId()
            if (!selection.startsWith("route:")) return primary
        }
        return RequestRoutingAIProvider(primary) {
            RequestRoute(resolveProvider()) { winner ->
                settings.commitRoute(
                    sessionId?.let { sessions.getSessionById(it) }, winner.providerId, winner.model
                )
            }
        }
    }

    suspend fun <T> withRequestLock(
        provider: AIProvider,
        sessionId: String?,
        block: suspend () -> T,
    ): T {
        val routedProvider = provider as? RequestRoutingAIProvider ?: return block()
        val session = sessionId?.let { sessions.getSessionById(it) }
        return settings.withRequestLock(session) {
            routedProvider.prepareRequest()
            block()
        }
    }
}
