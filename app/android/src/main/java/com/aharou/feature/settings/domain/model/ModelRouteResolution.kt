package com.aharou.feature.settings.domain.model

/**
 * 按组内列表顺序取第一个可用成员（原语义；未启用策略排序时走这里）。
 */
internal inline fun resolveModelRoute(
    group: ModelRouteGroup?,
    findProvider: (String) -> AIProviderConfig?,
): AIProviderConfig {
    val route = group ?: error("MODEL_ROUTE_GROUP_REMOVED")
    for (member in route.models) {
        val provider = findProvider(member.providerId) ?: continue
        if (provider.isEnabled && provider.hasUsableApiKey && member.model in provider.models) {
            return provider.copy(selectedModel = member.model)
        }
    }
    error("MODEL_ROUTE_MODEL_UNAVAILABLE")
}

/**
 * 按策略排序后的成员顺序取第一个可用成员（RouteGroupAllocation 给出排序）。
 */
internal inline fun resolveModelRouteOrdered(
    orderedMembers: List<ModelRouteMember>,
    findProvider: (String) -> AIProviderConfig?,
): AIProviderConfig {
    for (member in orderedMembers) {
        val provider = findProvider(member.providerId) ?: continue
        if (provider.isEnabled && provider.hasUsableApiKey && member.model in provider.models) {
            return provider.copy(selectedModel = member.model)
        }
    }
    error("MODEL_ROUTE_MODEL_UNAVAILABLE")
}
