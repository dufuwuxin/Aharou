package com.aharou.feature.agent.domain.provider

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.model.AgentMessage.AssistantMessage
import com.aharou.feature.agent.domain.model.AgentMessage.ToolResultMessage
import com.aharou.feature.agent.domain.model.AgentMessage.UserMessage
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ToolCall
import com.google.gson.Gson
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString

@Serializable
private data class PluginProviderRequest(
    val providerId: String,
    val model: String,
    val systemPrompt: String,
    val messages: List<PluginProviderMessage>,
    val tools: List<PluginProviderTool>,
    val reasoningEffort: String?,
    val maxOutputTokens: Int?,
    val temperature: Float?,
    val context: PluginProviderContext,
)

@Serializable
private data class PluginProviderMessage(
    val id: String,
    val role: String,
    val content: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    val images: List<AgentImage> = emptyList(),
    val reasoning: String? = null,
    val signature: String? = null,
    val thinkingBlocksJson: String? = null,
)

@Serializable
private data class PluginProviderTool(
    val name: String,
    val description: String,
    val parameters: JsonElement,
)

@Serializable
private data class PluginProviderContext(val sessionId: String?, val turnId: String)

@Serializable
private data class PluginProviderWireResponse(
    val content: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val stopReason: String? = null,
    val stopDetail: String? = null,
    val reasoning: String? = null,
    val signature: String? = null,
    val thinkingBlocksJson: String? = null,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val cachedInputTokens: Int = -1,
    val cacheCreationTokens: Int = 0,
    val images: List<AgentImage> = emptyList(),
)

/** Native adapter for an explicitly selected plugin-owned provider; lifecycle and revocation remain with its owner. */
data class PluginModelCapabilities(
    val contextTokens: Int,
    val supportsTools: Boolean,
    val supportsVision: Boolean,
    val supportsReasoning: Boolean,
    val supportsCustomTemperature: Boolean,
)

class PluginAIProvider(
    private val providerRef: String,
    val capabilities: PluginModelCapabilities,
    private val completeRequest: suspend (providerRef: String, requestJson: String, contextJson: String) -> String,
) : AIProvider {
    override var apiKey = ""
    override var baseUrl = ""
    override var useFullUrl = true
    override var useResponseApi = false
    override var model = ""
    override var providerId = ""
    override var logSessionId: String? = null
    override var customHeaders: Map<String, String> = emptyMap()
    override var keySwitcher: (suspend (Throwable, String, Set<String>) -> KeySwitchOutcome?)? = null
    override var maxOutputTokens: Int? = null
    override var temperature: Float? = null
    override var firstByteTimeoutMs: Long = 0L
    override var streamIdleTimeoutMs: Long = 0L
    override var maxNetworkRetries: Int = 0
    private val gson = Gson()

    override suspend fun complete(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
    ): AIResponse {
        currentCoroutineContext().ensureActive()
        val request = PluginProviderRequest(
            providerId = providerRef,
            model = model,
            systemPrompt = systemPrompt,
            messages = messages.map(::toPluginMessage),
            tools = tools.map { tool ->
                val schema = Json.parseToJsonElement(gson.toJson(tool.toJsonSchema()))
                PluginProviderTool(tool.name, tool.description, schema)
            },
            reasoningEffort = reasoningEffort?.takeIf { capabilities.supportsReasoning },
            maxOutputTokens = maxOutputTokens,
            temperature = temperature?.takeIf { capabilities.supportsCustomTemperature },
            context = PluginProviderContext(logSessionId, java.util.UUID.randomUUID().toString()),
        )
        val contextJson = Json.encodeToString(PluginProviderContext(logSessionId, request.context.turnId))
        val responseJson = completeRequest(providerRef, Json.encodeToString(request), contextJson)
        currentCoroutineContext().ensureActive()
        val wire = Json.decodeFromString<PluginProviderWireResponse>(responseJson)
        require(wire.inputTokens >= 0 && wire.outputTokens >= 0 && wire.cacheCreationTokens >= 0 &&
            (wire.cachedInputTokens == -1 || wire.cachedInputTokens >= 0)) { "Invalid plugin provider token usage" }
        require(wire.toolCalls.map { it.id }.distinct().size == wire.toolCalls.size) { "Duplicate plugin provider tool-call id" }
        require(wire.toolCalls.all { call -> tools.any { it.name == call.name } }) { "Plugin provider returned an undeclared tool call" }
        return AIResponse(
            content = wire.content,
            toolCalls = wire.toolCalls,
            stopReason = wire.stopReason,
            stopDetail = wire.stopDetail,
            reasoning = wire.reasoning,
            signature = wire.signature,
            thinkingBlocksJson = wire.thinkingBlocksJson,
            inputTokens = wire.inputTokens,
            outputTokens = wire.outputTokens,
            cachedInputTokens = wire.cachedInputTokens,
            cacheCreationTokens = wire.cacheCreationTokens,
            images = wire.images,
        )
    }

    override fun completeStream(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
    ): Flow<AIStreamChunk> = flow {
        val response = complete(systemPrompt, messages, tools, reasoningEffort)
        if (response.content.isNotEmpty()) emit(AIStreamChunk.TextDelta(response.content))
        if (!response.reasoning.isNullOrEmpty()) emit(AIStreamChunk.ReasoningDelta(response.reasoning))
        response.toolCalls.forEach { emit(AIStreamChunk.ToolCallDeclared(it.name)) }
        emit(AIStreamChunk.Final(response))
    }

    private fun toPluginMessage(message: AgentMessage): PluginProviderMessage = when (message) {
        is UserMessage -> PluginProviderMessage(message.id, "user", message.content, images = message.images)
        is AssistantMessage -> PluginProviderMessage(message.id, "assistant", message.content, message.toolCalls,
            reasoning = message.reasoning, signature = message.signature, thinkingBlocksJson = message.thinkingBlocksJson)
        is ToolResultMessage -> PluginProviderMessage(message.messageId, "tool", message.modelResult ?: message.result,
            toolCallId = message.id, images = message.images)
    }
}
