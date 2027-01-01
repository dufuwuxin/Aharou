package com.aharou.feature.agent.domain.workflow

import com.aharou.core.translation.LanguageRoutingProvider
import com.aharou.feature.agent.data.remote.anthropic.AnthropicApi
import com.aharou.feature.agent.data.remote.gemini.GeminiApi
import com.aharou.feature.agent.data.remote.openai.OpenAIApi
import com.aharou.feature.agent.domain.middleware.applyProviderMiddleware
import com.aharou.feature.agent.domain.middleware.applyProviderParamOverrides
import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.provider.AllKeysFailedException
import com.aharou.feature.agent.domain.provider.AnthropicAdapter
import com.aharou.feature.agent.domain.provider.GeminiAdapter
import com.aharou.feature.agent.domain.provider.KeySwitchOutcome
import com.aharou.feature.agent.domain.provider.OpenAIAdapter
import com.aharou.feature.agent.domain.provider.PluginAIProvider
import com.aharou.feature.agent.domain.provider.ProviderFailoverCoordinator
import com.aharou.feature.agent.domain.provider.ProviderRequestLimiter
import com.aharou.feature.agent.domain.provider.enrichWithHttpErrorBody
import com.aharou.feature.agent.domain.provider.fixedTemperature
import com.aharou.feature.agent.domain.provider.isKeySwitchFailure
import com.aharou.feature.agent.domain.provider.isQuotaExhausted
import com.aharou.feature.localmodel.runtime.LocalLlmEngine
import com.aharou.feature.localmodel.runtime.LocalProvider
import com.aharou.feature.settings.data.remote.ModelMetadataService
import com.aharou.feature.settings.data.repository.GeneralSettingsRepository
import com.aharou.feature.settings.data.repository.ProviderKeyRotator
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderType
import javax.inject.Inject

class WorkflowProviderFactory @Inject constructor(
    private val pluginProviderFactory: PluginProviderFactory,
    private val openAIApi: OpenAIApi,
    private val anthropicApi: AnthropicApi,
    private val geminiApi: GeminiApi,
    private val localLlmEngine: LocalLlmEngine,
    private val keyRotator: ProviderKeyRotator,
    private val modelMetadataService: ModelMetadataService,
    private val generalSettingsRepository: GeneralSettingsRepository,
    private val providerRequestLimiter: ProviderRequestLimiter,
    private val failoverCoordinator: ProviderFailoverCoordinator,
    private val languageRoutingFactory: LanguageRoutingProvider.Factory? = null,
) {
    /** 根据 [config] 为旁路请求创建独立 provider，并应用提供商级缓存设置。 */
    suspend fun create(config: AIProviderConfig, sessionId: String?): AIProvider {
        val pluginProviderRef = config.pluginProviderRef
        val provider: AIProvider = if (pluginProviderRef != null) {
            pluginProviderFactory.create(pluginProviderRef, sessionId)
        } else when (config.type) {
            // 端侧模型：不起 HTTP，直接驱动本机 GGUF；工具调用不支持，由 LocalProvider 自己忽略。
            ProviderType.LOCAL -> LocalProvider(localLlmEngine)
            ProviderType.ANTHROPIC -> AnthropicAdapter(anthropicApi).also {
                it.cacheBreakpointsEnabled = config.anthropicCacheBreakpoints
            }
            ProviderType.GEMINI -> GeminiAdapter(geminiApi)
            else -> OpenAIAdapter(openAIApi).also {
                it.chatCacheKeyEnabled = config.openaiChatCacheKey
            }
        }
        // 多 Key 由轮换器决定本次用哪个（会话粘住）；无 Key 供应商（免鉴权，如本地网关）置空照发。
        val activeKeys = config.effectiveApiKeys
        provider.apiKey = keyRotator.activeKey(config, sessionId)
            ?: if (activeKeys.isEmpty()) "" else error("「${config.name}」的 Key 均在冷却中，请稍后重试")
        // 只有真正的多 Key 才需要自动切换：单 Key 冷却后没有可切换目标，只会把用户锁死一段时间。
        val keySwitcher: (suspend (Throwable, String, Set<String>) -> KeySwitchOutcome?)? =
            if (activeKeys.size > 1) {
                { error, failedKey, triedKeys ->
                    if (!error.isKeySwitchFailure(config.effectiveKeySwitchStatusCodes)) {
                        null
                    } else {
                        val switched = keyRotator.reportFailure(
                            config.id, sessionId, failedKey, triedKeys,
                            // 额度耗尽用长冷却：这类 Key 不会几分钟就恢复，否则会被周期性反复重试。
                            quotaExhausted = error.isQuotaExhausted()
                        )
                        if (switched == null) {
                            // 原始异常此处确定被丢弃，读走 errorBody 无副作用；enrich 后 message 才带上游响应体 detail
                            val e = error.enrichWithHttpErrorBody()
                            throw AllKeysFailedException("「${config.name}」的 ${activeKeys.size} 个 Key 均失败：" +
                                    "${e.message ?: e.javaClass.simpleName}", e)
                        }
                        KeySwitchOutcome(switched.newKey, switched.newIndex, switched.total)
                    }
                }
            } else {
                null
            }
        provider.keySwitcher = keySwitcher
        provider.baseUrl = config.baseUrl
        // 声明式中间件：模型映射只改真正发出去的模型名，UI/会话仍显示用户选的原名
        provider.model = applyProviderMiddleware(
            config.requestMiddleware, config.id, config.type.name, config.effectiveModel, ""
        ).actualModel
        provider.useFullUrl = config.useFullUrl
        provider.useResponseApi = config.useResponseApi
        provider.providerId = config.id
        provider.logSessionId = sessionId
        provider.customHeaders = config.customHeaders
        val metadata = modelMetadataService.resolve(config.id, config.type, config.effectiveModel)
        // 模型元数据的输出上限（models.dev limit.output）：不传时 Anthropic 会把输出卡在 adapter 兜底值上。
        provider.maxOutputTokens =
            (provider as? PluginAIProvider)?.capabilities?.maxOutputTokens ?: metadata.outputTokens
        // 元数据说不接受自定义温度就不发该字段（kimi-k3、gpt-5 系带了直接 400）；允许的只发官方固定值。
        val pluginSupportsTemperature = (provider as? PluginAIProvider)?.capabilities?.supportsCustomTemperature == true
        val supportsTemperature = pluginSupportsTemperature || metadata.supportsCustomTemperature
        provider.temperature = if (supportsTemperature) metadata.temperature?.toFloat() ?:
            fixedTemperature(config.effectiveModel) else null
        provider.topP = metadata.topP?.toFloat()?.takeIf { metadata.supportsCustomTopP &&
            config.type != ProviderType.LOCAL }
        applyProviderParamOverrides(config.requestMiddleware, config.id, config.type.name, provider.model, provider)
        provider.firstByteTimeoutMs = generalSettingsRepository.firstByteTimeoutMs()
        provider.streamIdleTimeoutMs = generalSettingsRepository.streamIdleTimeoutMs()
        provider.maxNetworkRetries = generalSettingsRepository.maxNetworkRetries()
        val transport = com.aharou.feature.settings.data.account.WebsiteTextProvider.wrap(provider)
        val routed =
            if (provider is PluginAIProvider) provider else languageRoutingFactory?.wrap(transport) ?: transport
        val limited = providerRequestLimiter.wrap(config.id, config.maxConcurrentRequests, routed)
        return failoverCoordinator.bindOrigin(limited, config)
    }
}
