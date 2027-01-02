package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.provider.RequestRoute
import com.aharou.feature.agent.domain.provider.RequestRoutingAIProvider
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.repository.AIProviderRepository

internal suspend fun routeRequestsPerRecipient(
    provider: AIProvider,
    session: ChatSessionEntity?,
    defaults: DefaultModelSettingsRepository,
    sessionUseCase: SessionUseCase,
    routeSelectionOverride: String? = null,
    resolveProvider: suspend () -> AIProvider,
): AIProvider {
    if (routeSelectionOverride == null && !defaults.isRouteSelection(session)) return provider
    return RequestRoutingAIProvider(provider) {
        val routeId = if (routeSelectionOverride != null) {
            ModelRouteGroup.idFromSelection(routeSelectionOverride)
        } else {
            val current = session?.let { sessionUseCase.getSessionById(it.id) }
            current?.let { defaults.routeForSession(it.id) } ?: ModelRouteGroup.idFromSelection(
                current?.providerId?.takeIf(String::isNotBlank) ?: defaults.getDefaultProviderId(),
            )
        }
        val expectedGroup = routeId?.let { defaults.getRouteGroup(it) }
        val selected = resolveProvider()
        RequestRoute(selected) { winner ->
            if (expectedGroup != null) {
                defaults.commitRoute(
                    session?.let {
                        sessionUseCase.getSessionById(it.id)
                    },
                    winner.providerId,
                    winner.model,
                    routeSelectionOverride,
                    bindSessionRoute = routeSelectionOverride == null,
                    expectedGroup = expectedGroup,
                )
            }
        }
    }
}

internal suspend fun routeConfiguredProvider(
    selected: AIProviderConfig,
    sessionId: String?,
    session: ChatSessionEntity?,
    primary: AIProvider,
    defaults: DefaultModelSettingsRepository,
    providers: AIProviderRepository,
    networkState: RouteNetworkState,
    createProvider: suspend (AIProviderConfig) -> AIProvider,
    selectionOverride: String? = null,
): AIProvider {
    val selection = selectionOverride ?: session?.providerId?.takeIf(String::isNotBlank) ?:
        defaults.getDefaultProviderId()
    val routeId = if (selectionOverride != null) {
        ModelRouteGroup.idFromSelection(selectionOverride)
    } else {
        sessionId?.let { defaults.routeForSession(it) } ?: ModelRouteGroup.idFromSelection(selection)
    } ?: return primary
    val group = defaults.getRouteGroup(routeId) ?: return primary
    val candidates = group.models.mapNotNull { member ->
        val config = providers.getProviderById(member.providerId) ?: return@mapNotNull null
        if (!config.isEnabled || !config.hasUsableApiKey || member.model !in config.models) return@mapNotNull null
        config.copy(selectedModel = member.model)
    }
    val race = group.raceEnabledOn(networkState.isWifiConnected())
    if ((!race && !group.retryOtherOnFailure) || (candidates.size < 2 && !group.retryOtherOnFailure)) return primary
    val routed = candidates.map { member ->
        val provider = if (member.id == selected.id && member.effectiveModel == selected.effectiveModel) primary
            else RouteMemberProvider(primary, member.id, member.effectiveModel) { createProvider(member) }
        member to provider
    }
    val primaryIndex = routed.indexOfFirst {
        it.first.id == selected.id && it.first.effectiveModel == selected.effectiveModel
    }
    val routePrimary = routed.getOrNull(primaryIndex) ?: (selected to primary)
    return com.aharou.feature.agent.domain.provider.RouteAIProvider(
        routePrimary.second,
        routed.filterIndexed { index, _ -> index != primaryIndex }.map { it.second },
        raceAll = race,
        retryAlternativesOnRetry = group.retryOtherOnFailure,
    )
}
