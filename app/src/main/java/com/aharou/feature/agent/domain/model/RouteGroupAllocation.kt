package com.aharou.feature.agent.domain.model

import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.model.ModelRouteStrategy
import javax.inject.Inject
import javax.inject.Singleton

data class RouteModelBinding(val providerId: String?, val model: String?)

@Singleton
class RouteGroupAllocation @Inject constructor() {
    private data class WeightedState(
        val members: List<ModelRouteMember>,
        val current: MutableMap<Int, Long> = mutableMapOf(),
    )

    private val nextSlot = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, Long>()
    private val weightedState = mutableMapOf<Pair<String, String>, WeightedState>()

    @Synchronized
    fun peek(parent: String, group: ModelRouteGroup): RouteModelBinding {
        require(group.models.isNotEmpty())
        val key = parent to group.id
        val index = when (group.strategy) {
            ModelRouteStrategy.ROUND_ROBIN -> ((nextSlot[key] ?: 1L) % group.models.size).toInt()
            ModelRouteStrategy.WEIGHTED -> weightedPeek(key, group)
        }
        return group.models[index].let { RouteModelBinding(it.providerId, it.model) }
    }

    @Synchronized
    fun advance(parent: String, group: ModelRouteGroup) {
        val key = parent to group.id
        when (group.strategy) {
            ModelRouteStrategy.ROUND_ROBIN -> nextSlot[key] = (nextSlot[key] ?: 1L) + 1L
            ModelRouteStrategy.WEIGHTED -> weightedAdvance(key, group)
        }
    }

    private fun weightedPeek(key: Pair<String, String>, group: ModelRouteGroup): Int {
        val state = weightedState[key]
        if ((state == null || state.members != group.models) && group.models.size > 1) return 1
        val current = state?.current.orEmpty()
        var bestIndex = 0
        var bestWeight = Long.MIN_VALUE
        group.models.forEachIndexed { index, member ->
            val candidate = (current[index] ?: 0L) + member.weight
            if (candidate > bestWeight) {
                bestWeight = candidate
                bestIndex = index
            }
        }
        return bestIndex
    }

    private fun weightedAdvance(key: Pair<String, String>, group: ModelRouteGroup) {
        var state = weightedState[key]
        if (state == null || state.members != group.models) {
            state = WeightedState(group.models.toList())
            val total = group.models.sumOf { it.weight.toLong() }
            group.models.forEachIndexed { index, member -> state.current[index] = member.weight.toLong() }
            val selectedIndex = if (group.models.size > 1) 1 else 0
            state.current[selectedIndex] = state.current.getValue(selectedIndex) - total
            weightedState[key] = state
            return
        }
        val current = state.current
        var total = 0L
        var selectedIndex = 0
        var selectedWeight = Long.MIN_VALUE
        group.models.forEachIndexed { index, member ->
            val candidate = (current[index] ?: 0L) + member.weight
            current[index] = candidate
            total += member.weight
            if (candidate > selectedWeight) {
                selectedWeight = candidate
                selectedIndex = index
            }
        }
        current[selectedIndex] = (current[selectedIndex] ?: 0L) - total
    }

    @Synchronized
    fun assign(parentSessionId: String, group: ModelRouteGroup?, providerId: String? = null, model: String? = null): RouteModelBinding? {
        if (providerId != null || model != null) {
            val matched = group?.models?.firstOrNull { (providerId == null || it.providerId == providerId) && (model == null || it.model == model) }
            return RouteModelBinding(providerId ?: matched?.providerId, model ?: matched?.model)
        }
        if (group == null || group.models.isEmpty()) return null
        return peek(parentSessionId, group).also { advance(parentSessionId, group) }
    }
}
