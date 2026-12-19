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
private data class PluginProviderContext(
    val sessionId: String?,
    val turnId: String,
    val projectRoot: String,
    val mode: String,
)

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

@Serializable
private data class PluginProviderEvent(
    val type: String,
    val text: String? = null,
    val name: String? = null,
    val response: kotlinx.serialization.json.JsonElement? = null,
    val message: String? = null,
)

/** Native adapter for an explicitly selected plugin-owned provider; lifecycle and revocation remain with its owner. */
data class PluginModelCapabilities(
    val contextTokens: Int,
    val maxOutputTokens: Int?,
    val supportsTools: Boolean,
    val supportsVision: Boolean,
    val supportsReasoning: Boolean,
    val supportsCustomTemperature: Boolean,
)

class PluginAIProvider(
    private val providerRef: String,
    val capabilities: PluginModelCapabilities,
    private val streamRequest: (providerRef: String, requestJson: String, contextJson: String) -> Flow<String>,
) : AIProvider {
    var workspacePath: String = ""
    var sessionMode: String = "AUTO"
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
    override var topP: Float? = null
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
        var response: AIResponse? = null
        completeStream(systemPrompt, messages, tools, reasoningEffort).collect { event ->
            if (event is AIStreamChunk.Final) response = event.response
        }
        return response ?: error("Plugin provider stream ended without final response")
    }

    override fun completeStream(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
    ): Flow<AIStreamChunk> = flow {
        currentCoroutineContext().ensureActive()
        val requestModel = model
        val origin = privateStateOrigin(providerRef, pluginEndpoint(), requestModel, "plugin")
        val request = buildRequest(systemPrompt, messages.forPrivateStateOrigin(origin), tools, reasoningEffort,
            requestModel)
        val contextJson = Json.encodeToString(request.context)
        var sawFinal = false
        streamRequest(providerRef, Json.encodeToString(request), contextJson).collect { raw ->
            currentCoroutineContext().ensureActive()
            val event = Json.decodeFromString<PluginProviderEvent>(raw)
            check(!sawFinal) { "Plugin provider emitted events after final response" }
            when (event.type) {
                "text" -> emit(AIStreamChunk.TextDelta(requireNotNull(event.text).also { require(it.isNotEmpty()) }))
                "reasoning" -> emit(
                    AIStreamChunk.ReasoningDelta(
                        requireNotNull(event.text).also {
                            require(it.isNotEmpty())
                        }
                    )
                )
                "tool_call_declared" -> emit(
                    AIStreamChunk.ToolCallDeclared(
                        requireNotNull(
                            event.name
                        ).also {
                            require(it.isNotBlank())
                        }
                    )
                )
                "final" -> {
                    val payload = requireNotNull(event.response) { "Provider final event is missing response" }
                    emit(AIStreamChunk.Final(decodeResponse(Json.encodeToString(payload), tools, origin)))
                    sawFinal = true
                }
                "error" -> throw IllegalStateException(event.message ?: "Plugin provider failed")
                else -> error("Unknown plugin provider event type: ${event.type}")
            }
        }
        check(sawFinal) { "Plugin provider stream ended without final response" }
    }

    private fun buildRequest(systemPrompt: String, messages: List<AgentMessage>, tools: List<AgentTool>,
        reasoningEffort: String?, requestModel: String) =
        PluginProviderRequest(
            providerId = providerRef,
            model = requestModel,
            systemPrompt = systemPrompt,
            messages = messages.map(::toPluginMessage),
            tools = tools.map { tool -> PluginProviderTool(tool.name, tool.description,
                Json.parseToJsonElement(gson.toJson(tool.toJsonSchema()))) },
            reasoningEffort = reasoningEffort?.takeIf { capabilities.supportsReasoning },
            maxOutputTokens = maxOutputTokens,
            temperature = temperature?.takeIf { capabilities.supportsCustomTemperature },
            context = PluginProviderContext(logSessionId, java.util.UUID.randomUUID().toString(), workspacePath,
                sessionMode),
        )

    private fun decodeResponse(json: String, tools: List<AgentTool>, origin: String?): AIResponse {
        val wire = Json.decodeFromString<PluginProviderWireResponse>(json)
        require(wire.inputTokens >= 0 && wire.outputTokens >= 0 && wire.cacheCreationTokens >= 0 &&
            (wire.cachedInputTokens == -1 || wire.cachedInputTokens >= 0)) { "Invalid plugin provider token usage" }
        require(
            wire.toolCalls.map {
                it.id
            }.distinct().size == wire.toolCalls.size
        ) { "Duplicate plugin provider tool-call id" }
        require(
            wire.toolCalls.all { call ->
                tools.any {
                    it.name == call.name
                }
            }
        ) { "Plugin provider returned an undeclared tool call" }
        return AIResponse(wire.content, wire.toolCalls, wire.stopReason, wire.stopDetail, wire.reasoning,
            wire.signature, wire.thinkingBlocksJson, wire.inputTokens, wire.outputTokens,
            wire.cachedInputTokens, wire.cacheCreationTokens, images = wire.images,
            privateStateOrigin = origin)
    }

    private fun pluginEndpoint(): String = baseUrl.ifBlank { "plugin://aharou" }

    private fun toPluginMessage(message: AgentMessage): PluginProviderMessage = when (message) {
        is UserMessage -> PluginProviderMessage(message.id, "user", message.content, images = message.images)
        is AssistantMessage -> PluginProviderMessage(message.id, "assistant", message.content, message.toolCalls,
            reasoning = message.reasoning,
            signature = message.signature,
            thinkingBlocksJson = message.thinkingBlocksJson
        )
        is ToolResultMessage -> PluginProviderMessage(message.messageId, "tool", message.modelResult ?: message.result,
            toolCallId = message.id, images = message.images)
    }
}
