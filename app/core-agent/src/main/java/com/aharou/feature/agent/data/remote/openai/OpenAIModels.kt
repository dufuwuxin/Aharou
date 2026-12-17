package com.aharou.feature.agent.data.remote.openai

import com.google.gson.annotations.SerializedName
import kotlin.jvm.JvmName

data class ChatCompletionRequest(
    val model: String,
    val messages: List<OpenAIChatMessage>,
    /** null 时 Gson 跳过该字段：服务端固定温度的模型（kimi-k3、gpt-5 系等）带上任何值都会 400。 */
    val temperature: Float? = null,
    @field:SerializedName("top_p")
    @get:JvmName("getTop_p")
    val topP: Float? = null,
    @field:SerializedName("reasoning_effort")
    @get:JvmName("getReasoning_effort")
    val reasoningEffort: String? = null,
    /**
     * 「不思考」的厂商私有开关：DeepSeek / Kimi / 智谱 / MiniMax 的 OpenAI 兼容端点用
     * `thinking: {"type": "disabled"}`。null 时 Gson 跳过（OpenAI 官方不认该字段）。
     */
    val thinking: ThinkingConfig? = null,
    /** 阿里 Qwen / DashScope 兼容模式的布尔关闭开关；null 时不发。 */
    @field:SerializedName("enable_thinking")
    @get:JvmName("getEnable_thinking")
    val enableThinking: Boolean? = null,
    val tools: List<OpenAIToolDefinition>? = null,
    @field:SerializedName("tool_choice")
    @get:JvmName("getTool_choice")
    val toolChoice: String? = null,
    val stream: Boolean = false,
    @field:SerializedName("stream_options")
    @get:JvmName("getStream_options")
    val streamOptions: StreamOptions? = null,
    /** 缓存 shard 路由键（同会话请求路由到同一缓存分片）。仅第三方兼容服务支持，OpenAI 官方不接受该字段。 */
    @field:SerializedName("prompt_cache_key")
    @get:JvmName("getPrompt_cache_key")
    val promptCacheKey: String? = null,
    /** Explicit speed/billing tier, independent of reasoning_effort; absent by default. */
    @field:SerializedName("service_tier")
    @get:JvmName("getService_tier")
    val serviceTier: String? = null,
    /** Explicit request limit only; null preserves the server default. */
    @field:SerializedName("max_tokens")
    @get:JvmName("getMax_tokens")
    val maxTokens: Int? = null,
    @field:SerializedName("parallel_tool_calls")
    @get:JvmName("getParallel_tool_calls")
    val parallelToolCalls: Boolean? = null
)

data class OpenAIChatMessage(
    val role: String,
    val content: Any?,
    val name: String? = null,
    @field:SerializedName("tool_calls")
    @get:JvmName("getTool_calls")
    val toolCalls: List<OpenAIToolCall>? = null,
    @field:SerializedName("tool_call_id")
    @get:JvmName("getTool_call_id")
    val toolCallId: String? = null,
    /** DeepSeek 思考模式要求将上轮 assistant 消息的 reasoning_content 原样回传，否则 400。 */
    @field:SerializedName("reasoning_content")
    @get:JvmName("getReasoning_content")
    val reasoningContent: String? = null,
    /** 部分第三方兼容服务（如 mimo）用顶层 reasoning 而非 reasoning_content 传思考内容。 */
    val reasoning: String? = null,
    /** 生图模型的响应扩展：部分兼容服务在 assistant message 里返回 `images` 数组（本项目用户中转站即此格式）。 */
    val images: List<OpenAIImagePart>? = null
)

/** Chat Completions 生图扩展里的单个图片项（流式 `delta.images` 与非流式 `message.images` 同形）。 */
data class OpenAIImagePart(
    val type: String? = null,
    @field:SerializedName("image_url")
    @get:JvmName("getImage_url")
    val imageUrl: OpenAIImageUrl? = null,
    val index: Int? = null
)

data class OpenAIImageUrl(val url: String? = null)

data class OpenAIToolDefinition(
    val type: String = "function",
    val function: OpenAIFunctionDefinition
)

data class OpenAIFunctionDefinition(
    val name: String,
    val description: String,
    val parameters: Map<String, Any>
)

data class OpenAIToolCall(
    val id: String,
    val type: String = "function",
    val function: OpenAIFunctionCall
)

data class OpenAIFunctionCall(
    val name: String,
    val arguments: String
)

data class StreamOptions(
    @field:SerializedName("include_usage")
    @get:JvmName("getInclude_usage")
    val includeUsage: Boolean = true
)

/** `thinking` 开关体（`{"type":"enabled"|"disabled"}`）：部分兼容渠道的「关闭思考」表达。 */
data class ThinkingConfig(val type: String)

data class ChatCompletionResponse(
    val id: String,
    val `object`: String,
    val created: Long,
    val model: String,
    val choices: List<Choice>,
    val usage: Usage?
)

data class Choice(
    val index: Int,
    val message: OpenAIChatMessage?,
    val delta: OpenAIChatMessage?, // Used for streaming
    @field:SerializedName("finish_reason")
    @get:JvmName("getFinish_reason")
    val finishReason: String?
)

data class Usage(
    @field:SerializedName("prompt_tokens")
    @get:JvmName("getPrompt_tokens")
    val promptTokens: Int,
    @field:SerializedName("completion_tokens")
    @get:JvmName("getCompletion_tokens")
    val completionTokens: Int,
    @field:SerializedName("total_tokens")
    @get:JvmName("getTotal_tokens")
    val totalTokens: Int,
    @field:SerializedName("prompt_tokens_details")
    @get:JvmName("getPrompt_tokens_details")
    val promptTokensDetails: PromptTokensDetails? = null,
    @field:SerializedName("prompt_cache_hit_tokens")
    @get:JvmName("getPrompt_cache_hit_tokens")
    val promptCacheHitTokens: Int? = null
)

/**
 * Chat Completions 的输入 token 明细：cached_tokens 为命中缓存的部分，
 * cache_write_tokens 为写入缓存的部分（GPT-5.6 起才有、按高于输入价计费）。
 */
data class PromptTokensDetails(
    @field:SerializedName("cached_tokens")
    @get:JvmName("getCached_tokens")
    val cachedTokens: Int? = null,
    @field:SerializedName("cache_write_tokens")
    @get:JvmName("getCache_write_tokens")
    val cacheWriteTokens: Int? = null
)

/**
 * Images API（POST /images/generations）请求体。Gson 按字段名直序列化，
 * 字段名必须保持 snake_case 与 OpenAI 接口一致。
 *
 * 各参数按模型兼容性由调用方决定是否携带（GPT image 系不支持 [responseFormat]
 * 且总是返回 b64_json；[background]/[moderation]/[outputFormat] 仅 GPT image 系有效；
 * [style] 仅 dall-e-3 有效）；null 时 Gson 跳过该字段。
 */
data class ImageGenerationRequest(
    val model: String,
    val prompt: String,
    val n: Int? = null,
    val size: String? = null,
    val quality: String? = null,
    @field:SerializedName("response_format")
    @get:JvmName("getResponse_format")
    val responseFormat: String? = null,
    @field:SerializedName("output_format")
    @get:JvmName("getOutput_format")
    val outputFormat: String? = null,
    val background: String? = null,
    val moderation: String? = null,
    val style: String? = null
)

/** Images API 单张生成结果。 */
data class ImageGenerationResult(
    @field:SerializedName("b64_json")
    @get:JvmName("getB64_json")
    val b64Json: String? = null,
    val url: String? = null,
    @field:SerializedName("revised_prompt")
    @get:JvmName("getRevised_prompt")
    val revisedPrompt: String? = null
)

/** Images API token 用量（gpt-image 系返回，dall-e 系无此字段）。 */
data class ImageGenerationUsage(
    @field:SerializedName("input_tokens")
    @get:JvmName("getInput_tokens")
    val inputTokens: Int = 0,
    @field:SerializedName("output_tokens")
    @get:JvmName("getOutput_tokens")
    val outputTokens: Int = 0,
    @field:SerializedName("total_tokens")
    @get:JvmName("getTotal_tokens")
    val totalTokens: Int = 0,
    @field:SerializedName("input_tokens_details")
    @get:JvmName("getInput_tokens_details")
    val inputTokensDetails: ImageTokenDetails? = null,
    @field:SerializedName("output_tokens_details")
    @get:JvmName("getOutput_tokens_details")
    val outputTokensDetails: ImageTokenDetails? = null
)

/** Images API token 明细：图片 token 与文本 token 拆分。 */
data class ImageTokenDetails(
    @field:SerializedName("image_tokens")
    @get:JvmName("getImage_tokens")
    val imageTokens: Int = 0,
    @field:SerializedName("text_tokens")
    @get:JvmName("getText_tokens")
    val textTokens: Int = 0
)

/** Images API 响应体（Gson 反序列化，仅取用所需字段）。 */
data class ImageGenerationResponse(
    val created: Long = 0,
    val data: List<ImageGenerationResult> = emptyList(),
    val usage: ImageGenerationUsage? = null
)
