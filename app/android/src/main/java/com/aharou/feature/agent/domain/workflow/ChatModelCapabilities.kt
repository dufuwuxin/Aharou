package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.provider.AnthropicAdapter
import com.aharou.feature.agent.domain.provider.GeminiAdapter
import com.aharou.feature.agent.domain.provider.PluginAIProvider
import com.aharou.feature.settings.data.remote.ModelMetadataService
import com.aharou.feature.settings.domain.model.ModelContextPolicy
import com.aharou.feature.settings.domain.model.ModelMetadata
import com.aharou.feature.settings.domain.model.ProviderType

internal suspend fun ModelMetadataService.configureChatModel(
    provider: AIProvider,
    configuredType: ProviderType? = null,
): ModelMetadata {
    val type = configuredType ?: when (provider) {
        is AnthropicAdapter -> ProviderType.ANTHROPIC
        is GeminiAdapter -> ProviderType.GEMINI
        else -> ProviderType.OPENAI
    }
    val metadata = resolve(provider.providerId, type, provider.model)
    val configured = if (provider is PluginAIProvider) metadata.copy(
        contextTokens = provider.capabilities.contextTokens.takeIf { it > 0 } ?: metadata.contextTokens,
        supportsTools = provider.capabilities.supportsTools,
        supportsVision = provider.capabilities.supportsVision,
        supportsReasoning = provider.capabilities.supportsReasoning,
        supportsCustomTemperature = provider.capabilities.supportsCustomTemperature,
    ) else metadata
    if (provider is AnthropicAdapter) provider.maxOutputTokens = ModelContextPolicy.outputReserveTokens(configured)
    return configured
}
