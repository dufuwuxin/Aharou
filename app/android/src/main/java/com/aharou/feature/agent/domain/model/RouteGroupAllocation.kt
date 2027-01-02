package com.aharou.feature.agent.domain.model

import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.model.ModelRouteStrategy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import javax.inject.Inject
import javax.inject.Singleton

data class RouteModelBinding(val providerId: String?, val model: String?)

/**
 * 路由组策略排序所需的外部信号。全部惰性可选：拿不到数据时各策略回退到列表顺序，
 * 不阻塞分配（对齐 Magpie 的 fail-open：排序是提示，不是硬门槛）。
 */
interface RouteStrategySignals {
    /** 每个成员近 7 天的输入+输出 token 总量；无记录的成员不在 map 里。 */
    suspend fun recentTokens(group: ModelRouteGroup): Map<ModelRouteMember, Long>

    /** 每个成员的平均耗时毫秒；无记录的成员不在 map 里。 */
    suspend fun recentDurationMillis(group: ModelRouteGroup): Map<ModelRouteMember, Double>

    /** 每个成员的每百万 token 总价（输入+输出，美元）；未知价格不在 map 里。 */
    suspend fun pricePerMillion(group: ModelRouteGroup): Map<ModelRouteMember, Double>

    /** 每个成员的上下文窗口 token 数；未知不在 map 里。 */
    suspend fun contextWindowTokens(group: ModelRouteGroup): Map<ModelRouteMember, Int>
}

@Singleton
class RouteGroupAllocation @Inject constructor(
    private val signals: RouteStrategySignals?,
) {
    private data class WeightedState(
        val members: List<ModelRouteMember>,
        val current: MutableMap<Int, Long> = mutableMapOf(),
    )

    // DRAIN index is meaningful only for the ordered member snapshot that produced it.
    private data class DrainCursor(val models: List<ModelRouteMember>, val next: Long)

    private val nextSlot = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, Long>()
    private val drainCursors = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, DrainCursor>()
    private val requestSlot = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, Long>()
    private val weightedState = mutableMapOf<Pair<String, String>, WeightedState>()
    private val requestParent = "request:shared"
    private data class RequestLockEntry(val mutex: Mutex, var users: Int = 0)
    private val requestLocks = mutableMapOf<Pair<String, String>, RequestLockEntry>()

    private fun currentDrainSlot(key: Pair<String, String>, group: ModelRouteGroup): Long =
        drainCursors[key]?.takeIf { it.models == group.models }?.next ?: 0L

    private fun setDrainSlot(key: Pair<String, String>, group: ModelRouteGroup, next: Long) {
        drainCursors[key] = DrainCursor(group.models.toList(), next)
    }

    /** Serialize one session's route selection and commit without blocking other sessions. */
    internal suspend fun <T> withRequestLock(parent: String, groupId: String, block: suspend () -> T): T {
        val key = parent to groupId
        val entry = synchronized(requestLocks) {
            requestLocks.getOrPut(key) { RequestLockEntry(Mutex()) }.also { it.users++ }
        }
        try {
            entry.mutex.lock()
            try {
                return block()
            } finally {
                entry.mutex.unlock()
            }
        } finally {
            synchronized(requestLocks) {
                if (--entry.users == 0) requestLocks.remove(key)
            }
        }
    }


    // Request slots belong to the group, not to recipient bindings, and survive cancellation after selection.
    internal suspend fun reserveRequest(
        group: ModelRouteGroup,
        onDrainSelection: suspend (AIProviderConfig) -> Unit = {},
        findProvider: suspend (String) -> AIProviderConfig?,
    ): AIProviderConfig = withRequestLock(requestParent, group.id) {
        val selected = peekAvailableOrdered(requestParent, group, findProvider)
        if (group.strategy == ModelRouteStrategy.DRAIN) {
            onDrainSelection(selected)
            val index = group.models.indexOfFirst {
                it.providerId == selected.id && it.model == selected.effectiveModel
            }
            setDrainSlot(requestParent to group.id, group, index.toLong())
        } else {
            advanceRequest(requestParent, group, selected.id, selected.effectiveModel)
        }
        selected
    }

    internal suspend fun commitRequest(group: ModelRouteGroup, providerId: String, model: String) {
        if (group.strategy != ModelRouteStrategy.DRAIN) return
        withRequestLock(requestParent, group.id) {
            val selected = group.models.indexOfFirst { it.providerId == providerId && it.model == model }
            if (selected >= 0) setDrainSlot(requestParent to group.id, group, selected.toLong())
        }
    }

    internal suspend fun failRequest(group: ModelRouteGroup, providerId: String, model: String) {
        if (group.strategy != ModelRouteStrategy.DRAIN) return
        withRequestLock(requestParent, group.id) {
            val key = requestParent to group.id
            val failed = group.models.indexOfFirst { it.providerId == providerId && it.model == model }
            val current = currentDrainSlot(key, group)
            if (failed >= 0 && current.mod(group.models.size.toLong()).toInt() == failed) {
                setDrainSlot(key, group, failed.toLong() + 1L)
            }
        }
    }

    suspend fun peekOrdered(parent: String, group: ModelRouteGroup): RouteModelBinding {
        require(group.models.isNotEmpty())
        val key = parent to group.id
        val index = when (group.strategy) {
            ModelRouteStrategy.ROUND_ROBIN -> ((nextSlot[key] ?: 1L) % group.models.size).toInt()
            ModelRouteStrategy.WEIGHTED -> weightedPeek(key, group)
            ModelRouteStrategy.ROTATE -> ((nextSlot[key] ?: 0L) % group.models.size).toInt()
            ModelRouteStrategy.DRAIN -> (currentDrainSlot(key, group) % group.models.size).toInt()
            else -> rankedIndex(key, group)
        }
        return group.models[index].let { RouteModelBinding(it.providerId, it.model) }
    }

    @Synchronized
    fun peek(parent: String, group: ModelRouteGroup): RouteModelBinding {
        require(group.models.isNotEmpty())
        val key = parent to group.id
        val index = when (group.strategy) {
            ModelRouteStrategy.ROUND_ROBIN -> ((nextSlot[key] ?: 1L) % group.models.size).toInt()
            ModelRouteStrategy.WEIGHTED -> weightedPeek(key, group)
            ModelRouteStrategy.ROTATE -> ((nextSlot[key] ?: 0L) % group.models.size).toInt()
            ModelRouteStrategy.DRAIN -> (currentDrainSlot(key, group) % group.models.size).toInt()
            else -> 0
        }
        return group.models[index].let { RouteModelBinding(it.providerId, it.model) }
    }

    @Synchronized
    fun advance(parent: String, group: ModelRouteGroup) {
        val key = parent to group.id
        when (group.strategy) {
            ModelRouteStrategy.ROUND_ROBIN -> nextSlot[key] = (nextSlot[key] ?: 1L) + 1L
            ModelRouteStrategy.ROTATE -> nextSlot[key] = (nextSlot[key] ?: 0L) + 1L
            // Drain：只有当前成员消费失败（调用方 advance 前已确认成员不可用）才前移；
            // advance 语义即「本次分配已失败，下一次换人」，成功路径不调用 advance。
            ModelRouteStrategy.DRAIN -> setDrainSlot(key, group, currentDrainSlot(key, group) + 1L)
            ModelRouteStrategy.WEIGHTED -> weightedAdvance(key, group)
            else -> Unit
        }
    }

    suspend fun peekAvailableOrdered(
        parent: String,
        group: ModelRouteGroup,
        findProvider: suspend (String) -> AIProviderConfig?,
        preferred: ModelRouteMember? = null,
    ): AIProviderConfig {
        require(group.models.isNotEmpty())
        val key = parent to group.id
        val start = when (group.strategy) {
            ModelRouteStrategy.ROUND_ROBIN -> (requestSlot[key]
                ?: preferred?.let(group.models::indexOf)?.takeIf { it >= 0 }?.toLong()
                ?: 0L).mod(group.models.size.toLong()).toInt()
            ModelRouteStrategy.WEIGHTED -> weightedPeek(key, group)
            ModelRouteStrategy.ROTATE -> (requestSlot[key] ?: 0L).mod(group.models.size.toLong()).toInt()
            ModelRouteStrategy.DRAIN -> currentDrainSlot(key, group).mod(group.models.size.toLong()).toInt()
            else -> 0
        }
        val ordered = when (group.strategy) {
            ModelRouteStrategy.ORDERED, ModelRouteStrategy.LEAST_USED, ModelRouteStrategy.CHEAPEST,
            ModelRouteStrategy.FASTEST, ModelRouteStrategy.SMALL_FIRST, ModelRouteStrategy.FREE_FIRST ->
                rankedOrder(group) ?: group.models
            else -> group.models.drop(start) + group.models.take(start)
        }
        return ordered.firstNotNullOfOrNull { resolveMember(it, findProvider) }
            ?: error("MODEL_ROUTE_MODEL_UNAVAILABLE")
    }

    private suspend fun rankedIndex(key: Pair<String, String>, group: ModelRouteGroup): Int {
        val order = rankedOrder(group) ?: return 0
        return group.models.indexOf(order.first()).coerceAtLeast(0)
    }

    /**
     * 稳定排序出一个候选次序；信号缺失或查询失败时返回 null（调用方回退列表顺序）。
     * 只在 peek 前调用一次，advance 对排序类策略不推进状态。
     */
    suspend fun rankedOrder(group: ModelRouteGroup): List<ModelRouteMember>? {
        val impl = signals ?: return null
        return try {
            when (group.strategy) {
                ModelRouteStrategy.ORDERED -> group.models
                ModelRouteStrategy.ROTATE, ModelRouteStrategy.ROUND_ROBIN, ModelRouteStrategy.WEIGHTED,
                ModelRouteStrategy.DRAIN,
                -> group.models
                ModelRouteStrategy.LEAST_USED -> sortByMap(group, impl.recentTokens(group)) { it }
                ModelRouteStrategy.CHEAPEST -> sortByMap(group, impl.pricePerMillion(group)) { it }
                ModelRouteStrategy.FASTEST -> sortByMap(group, impl.recentDurationMillis(group)) { it }
                ModelRouteStrategy.SMALL_FIRST -> sortByMap(group, impl.contextWindowTokens(group)) { it }
                ModelRouteStrategy.FREE_FIRST -> sortByMap(
                    group,
                    impl.pricePerMillion(group)
                ) { price -> if (price <= 0.0) 0.0 else 1.0 }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }
    }

    /** 已知的排前按值升序，未知的稳定排后（Magpie：priced before unpriced；未测量不饿死则靠 probe，此处简化为排后）。 */
    private inline fun <T : Comparable<T>> sortByMap(
        group: ModelRouteGroup,
        values: Map<ModelRouteMember, T>,
        crossinline transform: (T) -> T,
    ): List<ModelRouteMember> {
        val known = group.models.filter { it in values }.sortedBy { transform(values.getValue(it)) }
        return known + group.models.filterNot { it in values }
    }

    @Synchronized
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

    @Synchronized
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

    fun advanceRequest(parent: String, group: ModelRouteGroup, providerId: String? = null, model: String? = null) {
        val key = parent to group.id
        when (group.strategy) {
            ModelRouteStrategy.ROUND_ROBIN, ModelRouteStrategy.ROTATE -> {
                val selected = group.models.indexOfLast { it.providerId == providerId && it.model == model }
                requestSlot[key] = if (selected >= 0) selected.toLong() + 1L else (requestSlot[key] ?: 0L) + 1L
            }
            else -> advance(parent, group)
        }
    }

    @Synchronized
    fun assign(
        parentSessionId: String,
        group: ModelRouteGroup?,
        providerId: String? = null,
        model: String? = null
    ): RouteModelBinding? = when {
        providerId != null || model != null -> {
            val matched = group?.models?.firstOrNull {
                (providerId == null || it.providerId == providerId) && (model == null || it.model == model)
            }
            RouteModelBinding(providerId ?: matched?.providerId, model ?: matched?.model)
        }
        group == null || group.models.isEmpty() -> null
        else -> peek(parentSessionId, group).also { advance(parentSessionId, group) }
    }

    /**
     * 按策略排序后取第一个可用成员；轮转类从当前起点沿组内顺序回绕扫描，
     * 排序类用 [rankedOrder] 的完整候选序列。全部不可用时抛
     * MODEL_ROUTE_MODEL_UNAVAILABLE（与 resolveModelRoute 同口径）。
     * 该方法返回时立即推进；主对话请求需用 [reserveRequest]，预览仍用 [peekAvailableOrdered]。
     */
    suspend fun resolveOrdered(
        parent: String,
        group: ModelRouteGroup,
        findProvider: suspend (String) -> AIProviderConfig?,
    ): AIProviderConfig {
        require(group.models.isNotEmpty())
        if (group.strategy == ModelRouteStrategy.ROUND_ROBIN ||
            group.strategy == ModelRouteStrategy.ROTATE ||
            group.strategy == ModelRouteStrategy.DRAIN ||
            group.strategy == ModelRouteStrategy.WEIGHTED
        ) {
            val key = parent to group.id
            val start = when (group.strategy) {
                ModelRouteStrategy.ROUND_ROBIN -> (nextSlot[key] ?: 1L).mod(group.models.size.toLong()).toInt()
                ModelRouteStrategy.WEIGHTED -> weightedPeek(key, group)
                ModelRouteStrategy.DRAIN -> currentDrainSlot(key, group).mod(group.models.size.toLong()).toInt()
                else -> (nextSlot[key] ?: 0L).mod(group.models.size.toLong()).toInt()
            }
            for (offset in 0 until group.models.size) {
                val member = group.models[(start + offset) % group.models.size]
                resolveMember(member, findProvider)?.let {
                    // 轮转类成功即推进槽位（每次请求轮换）；DRAIN 由失败路径 advance，这里保持粘滞。
                    when (group.strategy) {
                        ModelRouteStrategy.ROUND_ROBIN, ModelRouteStrategy.ROTATE ->
                            nextSlot[key] = ((start + offset) % group.models.size).toLong() + 1L
                        ModelRouteStrategy.DRAIN -> Unit
                        else -> advance(parent, group)
                    }
                    return it
                }
            }
            error("MODEL_ROUTE_MODEL_UNAVAILABLE")
        }
        val ordered = rankedOrder(group) ?: group.models
        for (member in ordered) {
            resolveMember(member, findProvider)?.let { return it }
        }
        error("MODEL_ROUTE_MODEL_UNAVAILABLE")
    }

    private suspend fun resolveMember(member: ModelRouteMember,
        findProvider: suspend (String) -> AIProviderConfig?): AIProviderConfig? {
        val provider = findProvider(member.providerId) ?: return null
        return if (!provider.isEnabled || !provider.hasUsableApiKey || member.model !in provider.models) null
        else provider.copy(selectedModel = member.model)
    }
}
