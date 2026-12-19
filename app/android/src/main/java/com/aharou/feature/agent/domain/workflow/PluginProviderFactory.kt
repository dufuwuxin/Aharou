package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.provider.PluginAIProvider
import com.aharou.feature.agent.domain.provider.PluginModelCapabilities
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.plugin.domain.PluginManager
import javax.inject.Inject

class PluginProviderFactory @Inject constructor(
    private val pluginManager: PluginManager,
    private val sessionUseCase: SessionUseCase,
) {
    suspend fun create(reference: String, sessionId: String?): PluginAIProvider {
        val parts = reference.split(':', limit = 2)
        require(parts.size == 2) { "Invalid plugin provider reference" }
        val (pluginId, providerId) = parts
        val registration = pluginManager.hostProviders.value.singleOrNull {
            it.pluginId == pluginId && it.id == providerId
        } ?: error("所选插件 provider 已不可用，请重新启用该插件或选择其他供应商")
        val session = sessionId?.let { sessionUseCase.getSessionById(it) }
        return PluginAIProvider(reference, PluginModelCapabilities(
            contextTokens = registration.contextTokens,
            maxOutputTokens = registration.maxOutputTokens,
            supportsTools = registration.supportsTools,
            supportsVision = registration.supportsVision,
            supportsReasoning = registration.supportsReasoning,
            supportsCustomTemperature = registration.supportsCustomTemperature,
        ), streamRequest = { ref, requestJson, contextJson ->
            val (owner, id) = ref.split(':', limit = 2)
            pluginManager.streamHostProvider(owner, id, requestJson, contextJson)
        }).also {
            it.providerId = reference
            it.workspacePath = session?.workspacePath.orEmpty()
            it.sessionMode = session?.mode ?: com.aharou.feature.agent.domain.model.AgentMode.AUTO.name
        }
    }
}
