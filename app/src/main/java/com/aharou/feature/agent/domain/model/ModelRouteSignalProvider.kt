package com.aharou.feature.agent.domain.model

import com.aharou.feature.agent.data.local.dao.LlmCallRecordDao
import com.aharou.feature.settings.data.remote.ModelMetadataService
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 把路由组策略排序所需的数据喂给 [RouteGroupAllocation]：
 * 近 7 天用量与耗时来自调用记录（Room），单价与上下文窗口来自模型元数据。
 * 任何一类数据拿不到都回退为「无记录」，由分配器按 fail-open 回退列表顺序。
 */
@Singleton
class ModelRouteSignalProvider @Inject constructor(
    private val llmCallRecordDao: LlmCallRecordDao,
    private val modelMetadataService: ModelMetadataService,
    private val providers: AIProviderRepository,
) : RouteStrategySignals {
    @Volatile
    private var group: ModelRouteGroup? = null

    /** 分配器在每次 peek/advance 前绑定当前组；组切换时信号随之切换。 */
    fun bind(group: ModelRouteGroup) {
        this.group = group
    }

    private suspend fun modelStats() = llmCallRecordDao.getModelStats(
        start = System.currentTimeMillis() - 7L * 24L * 3600L * 1000L,
    ).first()

    override suspend fun recentTokens(): Map<ModelRouteMember, Long> {
        val current = group ?: return emptyMap()
        val stats = modelStats().associateBy { it.model }
        return current.models.mapNotNull { member ->
            stats[member.model]?.let { member to (it.inputTokens + it.outputTokens) }
        }.toMap()
    }

    override suspend fun recentDurationMillis(): Map<ModelRouteMember, Double> {
        val current = group ?: return emptyMap()
        val stats = modelStats().associateBy { it.model }
        return current.models.mapNotNull { member ->
            stats[member.model]?.avgDurationMillis?.let { member to it }
        }.toMap()
    }

    override suspend fun pricePerMillion(): Map<ModelRouteMember, Double> {
        val current = group ?: return emptyMap()
        val result = mutableMapOf<ModelRouteMember, Double>()
        for (member in current.models) {
            val provider = runCatching { providers.getProviderById(member.providerId) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull() ?: continue
            val metadata = runCatching { modelMetadataService.resolve(provider.id, provider.type, member.model) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull() ?: continue
            val input = metadata.inputCostUsdPerM
            val output = metadata.outputCostUsdPerM
            if (input != null || output != null) {
                result[member] = (input ?: 0.0) + (output ?: 0.0)
            }
        }
        return result
    }

    override suspend fun contextWindowTokens(): Map<ModelRouteMember, Int> {
        val current = group ?: return emptyMap()
        val result = mutableMapOf<ModelRouteMember, Int>()
        for (member in current.models) {
            val provider = runCatching { providers.getProviderById(member.providerId) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull() ?: continue
            val metadata = runCatching { modelMetadataService.resolve(provider.id, provider.type, member.model) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull() ?: continue
            if (metadata.contextTokens > 0) result[member] = metadata.contextTokens
        }
        return result
    }
}
