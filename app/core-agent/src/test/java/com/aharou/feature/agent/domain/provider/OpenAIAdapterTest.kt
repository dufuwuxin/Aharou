package com.aharou.feature.agent.domain.provider

import com.aharou.feature.agent.data.remote.openai.ChatCompletionRequest
import com.aharou.feature.agent.data.remote.openai.ChatCompletionResponse
import com.aharou.feature.agent.data.remote.openai.Choice
import com.aharou.feature.agent.data.remote.openai.OpenAIApi
import com.aharou.feature.agent.data.remote.openai.OpenAIChatMessage
import com.aharou.feature.agent.data.remote.openai.OpenAIFunctionCall
import com.aharou.feature.agent.data.remote.openai.OpenAIImagePart
import com.aharou.feature.agent.data.remote.openai.OpenAIImageUrl
import com.aharou.feature.agent.data.remote.openai.OpenAIToolCall
import com.aharou.feature.agent.data.remote.openai.PromptTokensDetails
import com.aharou.feature.agent.data.remote.openai.Usage
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ToolCall
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response

/**
 * OpenAI 适配器（[OpenAIAdapter]）：Chat Completions 请求构造 / 响应映射、Responses API 载荷与
 * 解析、SSE 流式聚合。底层 payload/accumulator 纯函数由 ResponsesPayloadTest /
 * ResponsesStreamAccumulatorTest 覆盖，这里侧重 adapter 的组装与分发逻辑。
 */
class OpenAIAdapterTest {

    private fun api(): OpenAIApi = mockk()

    private fun adapter(api: OpenAIApi): OpenAIAdapter =
        OpenAIAdapter(api).apply {
            apiKey = "k"
            model = "gpt-4-turbo"
        }

    private fun response(
        content: Any? = "ok",
        toolCalls: List<OpenAIToolCall>? = null,
        finishReason: String? = "stop",
        reasoningContent: String? = null,
        images: List<OpenAIImagePart>? = null,
        usage: Usage = Usage(10, 5, 15, PromptTokensDetails(cachedTokens = 3))
    ): ChatCompletionResponse = ChatCompletionResponse(
        id = "id1",
        `object` = "chat.completion",
        created = 0L,
        model = "gpt-4-turbo",
        choices = listOf(
            Choice(
                index = 0,
                message = OpenAIChatMessage(
                    role = "assistant",
                    content = content,
                    toolCalls = toolCalls,
                    reasoningContent = reasoningContent,
                    images = images
                ),
                delta = null,
                finishReason = finishReason
            )
        ),
        usage = usage
    )

    private fun toolCall(id: String, name: String, arguments: String): OpenAIToolCall =
        OpenAIToolCall(id = id, function = OpenAIFunctionCall(name = name, arguments = arguments))

    @Test
    fun serviceTier_chatComplete_andStream_matchHeaderAndBody() = runTest {
        for (tier in listOf(null, "fast", "priority", " FaSt ", "vendor-custom")) {
            for (stream in listOf(false, true)) {
                val api = api()
                val request = slot<ChatCompletionRequest>()
                val headers = slot<Map<String, String>>()
                if (stream) {
                    every { api.streamChatCompletion(any(), any(), capture(headers), capture(request)) } returns
                        sseCall("data: [DONE]")
                } else {
                    coEvery {
                        api.createChatCompletion(any(), any(), capture(headers), capture(request))
                    } returns response()
                }
                val adapter = adapter(api).apply {
                    baseUrl = "https://relay.example/"
                    customHeaders = tier?.let { mapOf("openai-service-tier" to it) }.orEmpty()
                }
                if (stream) adapter.completeStream("", emptyList(), reasoningEffort = "high").toList()
                else adapter.complete("", emptyList(), reasoningEffort = "high")
                val expected = when (tier) {
                    null -> null
                    "vendor-custom" -> "vendor-custom"
                    else -> "fast"
                }
                assertEquals(if (tier == null) 0 else 1, headers.captured.keys.count { it.equals("OpenAI-Service-Tier",
                    true) })
                assertEquals(expected, request.captured.serviceTier)
                assertEquals(expected, headers.captured["OpenAI-Service-Tier"])
                assertEquals("high", request.captured.reasoningEffort)
                assertNull(request.captured.topP)
                assertEquals(
                    tier != null,
                    com.google.gson.Gson().toJsonTree(
                        request.captured
                    ).asJsonObject.has("service_tier")
                )
            }
        }
    }

    @Test
    fun topP_isSentForChatCompleteAndStreamOnlyWhenConfigured() = runTest {
        for (stream in listOf(false, true)) {
            val api = api()
            val request = slot<ChatCompletionRequest>()
            if (stream) {
                every {
                    api.streamChatCompletion(any(), any(), any(), capture(request))
                } returns sseCall("data: [DONE]")
            } else {
                coEvery { api.createChatCompletion(any(), any(), any(), capture(request)) } returns response()
            }
            val adapter = adapter(api).apply { topP = 0.42f }
            if (stream) adapter.completeStream("", emptyList()).toList() else adapter.complete("", emptyList())
            assertEquals(0.42f, request.captured.topP)
        }
    }

    @Test
    fun explicitOutputLimit_isSeparateFromMetadataForChatAndResponses() = runTest {
        for (responses in listOf(false, true)) {
            for (stream in listOf(false, true)) {
                for (limit in listOf<Int?>(null, 17)) {
                    val api = api()
                    val chatRequest = slot<ChatCompletionRequest>()
                    val responsesRequest = slot<Map<String, Any?>>()
                    if (responses) {
                        if (stream) {
                            every { api.streamResponses(any(), any(), any(), capture(responsesRequest)) } returns
                                sseCall("data: [DONE]")
                        } else {
                            coEvery { api.createResponses(any(), any(), any(), capture(responsesRequest)) } returns
                                com.google.gson.JsonObject().apply { addProperty("status", "completed") }
                        }
                    } else {
                        if (stream) {
                            every { api.streamChatCompletion(any(), any(), any(), capture(chatRequest)) } returns
                                sseCall("data: [DONE]")
                        } else {
                            coEvery { api.createChatCompletion(any(), any(), any(),
                                capture(chatRequest)) } returns response()
                        }
                    }
                    val adapter = adapter(api).apply {
                        useResponseApi = responses
                        maxOutputTokens = 8192
                        maxOutputTokensOverride = limit
                    }
                    if (stream) adapter.completeStream("", emptyList()).toList() else adapter.complete("", emptyList())
                    val body = com.google.gson.Gson().toJsonTree(
                        if (responses) responsesRequest.captured else chatRequest.captured
                    ).asJsonObject
                    val field = if (responses) "max_output_tokens" else "max_tokens"
                    assertEquals(limit != null, body.has(field))
                    assertEquals(limit, body.get(field)?.asInt)
                    assertTrue(!body.has(if (responses) "max_tokens" else "max_output_tokens"))
                    assertEquals(8192, adapter.maxOutputTokens!!)
                }
            }
        }
    }

    @Test
    fun parallelToolCalls_chatAndResponses_completeAndStream_preserveFalseAndOmitWithoutTools() = runTest {
        val tool = mockk<AgentTool>()
        every { tool.name } returns "test_tool"
        every { tool.description } returns "Test tool"
        every { tool.toJsonSchema() } returns mapOf("type" to "object")
        for (responses in listOf(false, true)) {
            for (stream in listOf(false, true)) {
                for ((hasTools, parallel) in listOf(
                    true to null,
                    true to true,
                    true to false,
                    false to true,
                    false to false
                )) {
                    val api = api()
                    val chatRequest = slot<ChatCompletionRequest>()
                    val responsesRequest = slot<Map<String, Any?>>()
                    if (responses) {
                        if (stream) {
                            every { api.streamResponses(any(), any(), any(), capture(responsesRequest)) } returns
                                sseCall("data: [DONE]")
                        } else {
                            coEvery { api.createResponses(any(), any(), any(), capture(responsesRequest)) } returns
                                com.google.gson.JsonObject().apply { addProperty("status", "completed") }
                        }
                    } else {
                        if (stream) {
                            every { api.streamChatCompletion(any(), any(), any(), capture(chatRequest)) } returns
                                sseCall("data: [DONE]")
                        } else {
                            coEvery { api.createChatCompletion(any(), any(), any(),
                                capture(chatRequest)) } returns response()
                        }
                    }
                    val adapter = adapter(api).apply {
                        useResponseApi = responses
                        parallelToolCalls = parallel
                    }
                    val tools = if (hasTools) listOf(tool) else emptyList()
                    if (stream) adapter.completeStream("", emptyList(), tools).toList()
                    else adapter.complete("", emptyList(), tools)
                    val body = com.google.gson.Gson().toJsonTree(
                        if (responses) responsesRequest.captured else chatRequest.captured
                    ).asJsonObject
                    assertEquals(hasTools && parallel != null, body.has("parallel_tool_calls"))
                    assertEquals(parallel.takeIf { hasTools }, body.get("parallel_tool_calls")?.asBoolean)
                }
            }
        }
    }

    @Test
    fun serviceTier_responsesComplete_andStream_matchHeaderBodyAndEndpoint() = runTest {
        for (tier in listOf(null, "fast", "ultrafast")) {
            for (stream in listOf(false, true)) {
                val api = api()
                val request = slot<Map<String, Any?>>()
                val headers = slot<Map<String, String>>()
                val url = slot<String>()
                if (stream) {
                    every { api.streamResponses(capture(url), any(), capture(headers), capture(request)) } returns
                        sseCall((
                            "data: {\"type\":\"response.completed\"," +
                            "\"response\":{\"status\":\"completed\",\"output\":[]}}"
                        ),
                            "data: [DONE]")
                } else {
                    coEvery { api.createResponses(capture(url), any(), capture(headers), capture(request)) } returns
                        com.google.gson.JsonObject().apply { addProperty("status", "completed") }
                }
                val adapter = adapter(api).apply {
                    model = "gpt-6-astra"
                    baseUrl = "https://relay.example/"
                    // Ultrafast must select Responses even for old/config-created providers.
                    useResponseApi = tier != "ultrafast"
                    customHeaders = tier?.let { mapOf("OPENAI-SERVICE-TIER" to it) }.orEmpty()
                }
                if (stream) adapter.completeStream("", emptyList(), reasoningEffort = "high").toList()
                else adapter.complete("", emptyList(), reasoningEffort = "high")
                assertEquals("https://relay.example/v1/responses", url.captured)
                assertEquals(tier, request.captured["service_tier"])
                assertEquals(tier, headers.captured["OpenAI-Service-Tier"])
                assertEquals(if (tier == null) 0 else 1, headers.captured.keys.count { it.equals("OpenAI-Service-Tier",
                    true) })
                assertEquals(tier != null, request.captured.containsKey("service_tier"))
                assertEquals("high", (request.captured["reasoning"] as Map<*, *>)["effort"])
            }
        }
    }

    // ── Chat Completions 非流式：请求构造 ──────────────────────────────

    @Test
    fun complete_buildsRequestWithSystemPromptToolsAndDefaults() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        lateinit var configuredAdapter: OpenAIAdapter
        coEvery {
            api.createChatCompletion(any(), any(), any(), capture(reqSlot))
        } coAnswers {
            configuredAdapter.model = "changed-model"
            configuredAdapter.baseUrl = "https://changed.example/"
            configuredAdapter.providerId = "changed-profile"
            response()
        }

        val tool = mockk<AgentTool>(relaxed = true)
        every { tool.name } returns "readFile"
        every { tool.description } returns "读取文件"
        every { tool.toJsonSchema() } returns mapOf("type" to "object", "properties" to emptyMap<String, Any>())

        configuredAdapter = adapter(api).apply { providerId = "test-profile" }
        configuredAdapter.temperature = null
        val result = configuredAdapter.complete(
            "你是助手",
            listOf(AgentMessage.UserMessage(content = "你好")),
            tools = listOf(tool)
        )

        val req = reqSlot.captured
        assertEquals("gpt-4-turbo", req.model)
        assertNull(req.temperature) // null 不带 temperature
        assertEquals(2, req.messages.size)
        assertEquals("system", req.messages[0].role)
        assertEquals("你是助手", req.messages[0].content)
        assertEquals("user", req.messages[1].role)
        assertEquals(1, req.tools?.size)
        assertEquals("readFile", req.tools?.get(0)?.function?.name)
        assertEquals("auto", req.toolChoice)
        assertEquals(false, req.stream)
        assertNull(req.promptCacheKey) // 默认关闭
        assertEquals("ok", result.content)
        assertEquals(
            privateStateOrigin(
                "test-profile",
                "https://api.openai.com/v1/chat/completions",
                "gpt-4-turbo",
                "openai.chat"
            ),
            result.privateStateOrigin
        )
        assertEquals("stop", result.stopReason)
        assertEquals(10, result.inputTokens)
        assertEquals(5, result.outputTokens)
        assertEquals(3, result.cachedInputTokens)
    }

    @Test
    fun complete_systemRole_usesDeveloperForReasoningModels() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        adapter(api).apply { model = "o3-mini" }
            .complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))
        assertEquals("developer", reqSlot.captured.messages[0].role)

        adapter(api).apply { model = "gpt-5.2" }
            .complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))
        assertEquals("developer", reqSlot.captured.messages[0].role)

        adapter(api).apply { model = "gpt-4-turbo" }
            .complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))
        assertEquals("system", reqSlot.captured.messages[0].role)
    }

    @Test
    fun complete_reasoningEffort_normalizesNoneAndMax() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        adapter(api).complete("", emptyList(), reasoningEffort = "none")
        assertNull(reqSlot.captured.reasoningEffort)

        adapter(api).complete("", emptyList(), reasoningEffort = "xhigh")
        assertEquals("high", reqSlot.captured.reasoningEffort)

        adapter(api).complete("", emptyList(), reasoningEffort = "medium")
        assertEquals("medium", reqSlot.captured.reasoningEffort)
    }

    @Test
    fun complete_temperature_passedThroughWhenSet() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        adapter(api).apply { temperature = 0.7f }.complete("", emptyList())
        assertEquals(0.7f, reqSlot.captured.temperature!!, 0.001f)
    }

    @Test
    fun complete_readsNativeDeepSeekCacheUsageWithoutDoubleCounting() = runTest {
        val api = api()
        coEvery { api.createChatCompletion(any(), any(), any(), any()) } returns
            response(usage = Usage(100, 5, 105, promptCacheHitTokens = 80))
        val result = adapter(api).complete("", emptyList())
        assertEquals(100, result.inputTokens)
        assertEquals(80, result.cachedInputTokens)
        coEvery { api.createChatCompletion(any(), any(), any(), any()) } returns
            response(usage = Usage(100, 5, 105, PromptTokensDetails(cachedTokens = 0), promptCacheHitTokens = 80))
        assertEquals(0, adapter(api).complete("", emptyList()).cachedInputTokens)
    }

    @Test
    fun stream_readsNativeDeepSeekCacheUsage() = runTest {
        val api = api()
        every { api.streamChatCompletion(any(), any(), any(), any()) } returns
            sseCall((
                "data: {\"usage\":{\"prompt_tokens\":100," +
                "\"completion_tokens\":5,\"prompt_cache_hit_tokens\":80}}" +
                "\n\ndata: [DONE]\n\n"
            ))
        val response = adapter(
            api
        ).completeStream(
            "",
            emptyList()
        ).toList().filterIsInstance<com.aharou.feature.agent.domain.provider.AIStreamChunk.Final>().single().response
        assertEquals(100, response.inputTokens)
        assertEquals(80, response.cachedInputTokens)
    }

    @Test
    fun complete_chatCacheKey_sentWhenEnabled() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        adapter(api).apply {
            chatCacheKeyEnabled = true
            logSessionId = "session-42"
        }.complete("", emptyList())
        assertTrue(reqSlot.captured.promptCacheKey!!.matches(Regex("[0-9a-f]{64}")))

        adapter(api).apply {
            baseUrl = "https://gateway.example/v1"
            chatCacheKeyEnabled = false
            logSessionId = "session-42"
        }.complete("", emptyList())
        assertNull(reqSlot.captured.promptCacheKey)
    }

    @Test
    fun officialChatEndpointUsesStableSessionCacheKeyByDefault() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        adapter(api).apply { logSessionId = "session-42" }.complete("", emptyList())
        assertTrue(reqSlot.captured.promptCacheKey!!.matches(Regex("[0-9a-f]{64}")))

        for (url in listOf("https://gateway.example/v1", "https://api.openai.com.attacker.example/v1",
                "http://api.openai.com/v1")) {
            adapter(api).apply {
                baseUrl = url
                chatCacheKeyEnabled = false
                logSessionId = "session-42"
            }.complete("", emptyList())
            assertNull("custom endpoint must retain explicit opt-in: $url", reqSlot.captured.promptCacheKey)
        }
        adapter(api).apply {
            baseUrl = "https://gateway.example/v1"
            chatCacheKeyEnabled = true
            logSessionId = "session-42"
        }.complete("", emptyList())
        assertTrue(reqSlot.captured.promptCacheKey!!.matches(Regex("[0-9a-f]{64}")))
    }

    @Test
    fun complete_useFullUrl_usesBaseUrlDirectly() = runTest {
        val api = api()
        val urlSlot = slot<String>()
        coEvery { api.createChatCompletion(capture(urlSlot), any(), any(), any()) } returns response()

        adapter(api).apply {
            baseUrl = "https://custom.example/v1/chat/completions"
            useFullUrl = true
        }.complete("", emptyList())
        assertEquals("https://custom.example/v1/chat/completions", urlSlot.captured)
    }

    // ── Chat Completions：响应映射 ─────────────────────────────────────

    @Test
    fun complete_mapsToolCallsAndReasoning() = runTest {
        val api = api()
        coEvery { api.createChatCompletion(any(), any(), any(), any()) } returns response(
            content = null,
            toolCalls = listOf(toolCall("call_1", "readFile", "{\"path\":\"a.txt\"}")),
            finishReason = "tool_calls",
            reasoningContent = "think step"
        )

        val result = adapter(api).complete("", emptyList())

        assertEquals(1, result.toolCalls.size)
        assertEquals("call_1", result.toolCalls[0].id)
        assertEquals("readFile", result.toolCalls[0].name)
        assertEquals(JsonPrimitive("a.txt"), result.toolCalls[0].arguments["path"])
        assertEquals("tool_calls", result.stopReason)
        assertEquals("think step", result.reasoning)
    }

    @Test
    fun complete_invalidToolArguments_fallsBackToEmptyObject() = runTest {
        val api = api()
        coEvery { api.createChatCompletion(any(), any(), any(), any()) } returns response(
            content = null,
            toolCalls = listOf(toolCall("call_1", "writeFile", "not-json")),
            finishReason = "tool_calls"
        )

        val result = adapter(api).complete("", emptyList())

        assertEquals(JsonObject(emptyMap()), result.toolCalls[0].arguments)
    }

    @Test
    fun complete_listContent_extractsTextAndOmitsInlineBase64() = runTest {
        val api = api()
        coEvery { api.createChatCompletion(any(), any(), any(), any()) } returns response(
            content = listOf(
                mapOf("type" to "text", "text" to "正文"),
                mapOf("type" to "image_url", "image_url" to "data:image/png;base64,iVBORw0KGgoAAA")
            )
        )

        val result = adapter(api).complete("", emptyList())

        assertTrue(result.content.contains("正文"))
        assertTrue(result.content.contains("图片已省略"))
        assertTrue(!result.content.contains("iVBORw0KGgo"))
    }

    @Test
    fun complete_mapsImagesFromMessage() = runTest {
        val api = api()
        coEvery { api.createChatCompletion(any(), any(), any(), any()) } returns response(
            content = null,
            images = listOf(
                OpenAIImagePart(
                    type = "image_url",
                    imageUrl = OpenAIImageUrl(url = "data:image/jpeg;base64,QUJD")
                )
            )
        )

        val result = adapter(api).complete("", emptyList())

        assertEquals(1, result.images.size)
        assertEquals("image/jpeg", result.images.single().mimeType)
        assertEquals("QUJD", result.images.single().base64Data)
    }

    // ── Chat Completions：历史消息清洗 ─────────────────────────────────

    @Test
    fun complete_replaysAssistantToolCallsWithReasoning() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()
        val origin = privateStateOrigin(
            "test-profile",
            "https://api.openai.com/v1/chat/completions",
            "deepseek-chat",
            "openai.chat"
        )

        adapter(api).apply {
            model = "deepseek-chat"
            providerId = "test-profile"
        }.complete(
            "",
            listOf(
                AgentMessage.AssistantMessage(
                    content = "准备调用",
                    toolCalls = listOf(ToolCall("call_1", "readFile", JsonObject(emptyMap()))),
                    reasoning = "上一轮思考",
                    privateStateOrigin = origin
                ),
                AgentMessage.ToolResultMessage(id = "call_1", toolName = "readFile", result = "内容")
            )
        )

        val msgs = reqSlot.captured.messages
        val assistant = msgs.first { it.role == "assistant" }
        assertEquals("准备调用", assistant.content)
        assertEquals("上一轮思考", assistant.reasoningContent) // DeepSeek 必须回传
        assertEquals(1, assistant.toolCalls?.size)
        val toolMsg = msgs.first { it.role == "tool" }
        assertEquals("call_1", toolMsg.toolCallId)
        assertEquals("内容", toolMsg.content)
    }

    @Test
    fun complete_orphanToolMessage_dropped() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        adapter(api).complete(
            "",
            listOf(
                AgentMessage.UserMessage(content = "你好"),
                AgentMessage.ToolResultMessage(id = "orphan", toolName = "readFile", result = "无前驱")
            )
        )

        // 孤立 tool 消息被跳过，不会带 role=tool 的消息
        assertTrue(reqSlot.captured.messages.none { it.role == "tool" })
    }

    @Test
    fun complete_unresolvedToolCall_droppedWithItsResponse() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        adapter(api).complete(
            "",
            listOf(
                AgentMessage.AssistantMessage(
                    content = "",
                    toolCalls = listOf(
                        ToolCall("c1", "readFile", JsonObject(emptyMap())),
                        ToolCall("c2", "writeFile", JsonObject(emptyMap()))
                    )
                ),
                AgentMessage.ToolResultMessage(id = "c1", toolName = "readFile", result = "r1")
            )
        )

        val assistant = reqSlot.captured.messages.first { it.role == "assistant" }
        // 未执行的 c2 被裁剪，c1 保留
        assertEquals(listOf("c1"), assistant.toolCalls?.map { it.id })
        assertEquals(1, reqSlot.captured.messages.count { it.role == "tool" })
    }

    @Test
    fun complete_outOfOrderToolResult_reattachedToCaller() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        adapter(api).complete(
            "",
            listOf(
                AgentMessage.AssistantMessage(
                    content = "调用",
                    toolCalls = listOf(ToolCall("c1", "list", JsonObject(emptyMap())))
                ),
                AgentMessage.UserMessage(content = "插队消息"),
                AgentMessage.ToolResultMessage(id = "c1", toolName = "list", result = "结果")
            )
        )

        val msgs = reqSlot.captured.messages
        val assistantIdx = msgs.indexOfFirst { it.role == "assistant" }
        // 结果被吸附回 assistant 之后、插队消息之前
        assertEquals("tool", msgs[assistantIdx + 1].role)
        assertEquals("c1", msgs[assistantIdx + 1].toolCallId)
    }

    // ── Responses API ─────────────────────────────────────────────────

    @Test
    fun responsesComplete_buildsInputAndMapsOutput() = runTest {
        val api = api()
        val reqSlot = slot<Map<String, Any?>>()
        coEvery {
            api.createResponses(any(), any(), any(), capture(reqSlot))
        } returns com.google.gson.JsonObject().apply {
            addProperty("status", "completed")
            add("output", com.google.gson.JsonArray().apply {
                add(com.google.gson.JsonObject().apply {
                    addProperty("type", "message")
                    add("content", com.google.gson.JsonArray().apply {
                        add(com.google.gson.JsonObject().apply {
                            addProperty("type", "output_text")
                            addProperty("text", "回复内容")
                        })
                    })
                })
                add(com.google.gson.JsonObject().apply {
                    addProperty("type", "function_call")
                    addProperty("call_id", "fc_1")
                    addProperty("name", "readFile")
                    addProperty("arguments", "{\"path\":\"/a\"}")
                })
            })
            add("usage", com.google.gson.JsonObject().apply {
                addProperty("input_tokens", 100)
                addProperty("output_tokens", 50)
                add("input_tokens_details", com.google.gson.JsonObject().apply {
                    addProperty("cached_tokens", 40)
                })
            })
        }

        val adapter = adapter(api).apply {
            useResponseApi = true
            providerId = "test-profile"
        }
        val result = adapter.complete(
            "系统提示",
            listOf(AgentMessage.UserMessage(content = "hi")),
            reasoningEffort = "high"
        )

        val req = reqSlot.captured
        assertEquals("gpt-4-turbo", req["model"])
        assertTrue((req["input"] as List<*>).isNotEmpty())
        assertEquals(listOf("reasoning.encrypted_content"), req["include"])
        val reasoning = req["reasoning"] as Map<*, *>
        assertEquals("high", reasoning["effort"])
        assertEquals("auto", reasoning["summary"])

        assertEquals("回复内容", result.content)
        assertEquals(
            privateStateOrigin(
                "test-profile",
                "https://api.openai.com/v1/responses",
                "gpt-4-turbo",
                "openai.responses"
            ),
            result.privateStateOrigin
        )
        assertEquals(1, result.toolCalls.size)
        assertEquals("fc_1", result.toolCalls[0].id)
        assertEquals("readFile", result.toolCalls[0].name)
        assertEquals(JsonPrimitive("/a"), result.toolCalls[0].arguments["path"])
        assertEquals("tool_calls", result.stopReason) // 响应含 function_call，优先按工具调用结束
        assertEquals(100, result.inputTokens)
        assertEquals(50, result.outputTokens)
        assertEquals(40, result.cachedInputTokens)
    }

    @Test
    fun responsesComplete_truncated_mapsToLength() = runTest {
        val api = api()
        coEvery { api.createResponses(any(), any(), any(), any()) } returns com.google.gson.JsonObject().apply {
            addProperty("status", "incomplete")
            add("incomplete_details", com.google.gson.JsonObject().apply {
                addProperty("reason", "max_output_tokens")
            })
            add("output", com.google.gson.JsonArray())
        }

        val result = adapter(api).apply { useResponseApi = true }.complete("", emptyList())

        assertEquals("length", result.stopReason)
    }

    // ── Chat Completions 流式 ─────────────────────────────────────────

    private fun sseCall(vararg lines: String): Call<ResponseBody> {
        val body = (lines.joinToString("\n") + "\n").toResponseBody(null)
        val call = mockk<Call<ResponseBody>>()
        var canceled = false
        every { call.enqueue(any()) } answers {
            firstArg<Callback<ResponseBody>>().onResponse(call, Response.success(body))
        }
        every { call.cancel() } answers { canceled = true }
        every { call.isCanceled } answers { canceled }
        return call
    }

    @Test
    fun streamChat_collectsTextAndFinal() = runTest {
        val api = api()
        every { api.streamChatCompletion(any(), any(), any(), any()) } returns sseCall(
            "data: {\"choices\":[{\"delta\":{\"content\":\"你\"},\"finish_reason\":null}]}",
            "data: {\"choices\":[{\"delta\":{\"content\":\"好\"},\"finish_reason\":null}]}",
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}",
            (
                "data: {\"usage\":{\"prompt_tokens\":12," +
                "\"completion_tokens\":6," +
                "\"prompt_tokens_details\":{\"cached_tokens\":4}}}"
            ),
            "data: [DONE]"
        )

        val chunks = adapter(api).completeStream("", emptyList()).toList()

        val text = chunks.filterIsInstance<AIStreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("你好", text)
        val final = chunks.filterIsInstance<AIStreamChunk.Final>().single()
        assertEquals("你好", final.response.content)
        assertEquals("stop", final.response.stopReason)
        assertEquals(12, final.response.inputTokens)
        assertEquals(6, final.response.outputTokens)
        assertEquals(4, final.response.cachedInputTokens)
    }

    @Test
    fun streamChat_finishReasonWithoutDoneIsACompleteResponse() = runTest {
        val api = api()
        every { api.streamChatCompletion(any(), any(), any(), any()) } returns sseCall(
            "data: {\"choices\":[{\"finish_reason\":\"stop\"}]}"
        )

        val chunks = adapter(api).apply { maxNetworkRetries = 0 }
            .completeStream("", emptyList()).toList()

        val final = chunks.filterIsInstance<AIStreamChunk.Final>().single()
        assertEquals("stop", final.response.stopReason)
    }

    @Test
    fun streamChat_assemblesStreamedToolCallFragments() = runTest {
        val api = api()
        every { api.streamChatCompletion(any(), any(), any(), any()) } returns sseCall(
            (
                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0," +
                "\"id\":\"call_1\",\"function\":{\"name\":\"readFile\"," +
                "\"arguments\":\"{\\\"pat\"}}]},\"finish_reason\":null}]}"
            ),
            (
                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0," +
                "\"function\":{\"arguments\":\"h\\\":\\\"/a\\\"}\"}}]}," +
                "\"finish_reason\":null}]}"
            ),
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}",
            "data: [DONE]"
        )

        val chunks = adapter(api).completeStream("", emptyList()).toList()

        val final = chunks.filterIsInstance<AIStreamChunk.Final>().single()
        assertEquals(1, final.response.toolCalls.size)
        assertEquals("call_1", final.response.toolCalls[0].id)
        assertEquals("readFile", final.response.toolCalls[0].name)
        val args = final.response.toolCalls[0].arguments
        assertTrue(args.containsKey("path"))
        assertEquals(JsonPrimitive("/a"), args["path"])
        assertEquals("tool_calls", final.response.stopReason)
    }

    @Test
    fun streamChat_accumulatesImagesFromDelta() = runTest {
        val api = api()
        every { api.streamChatCompletion(any(), any(), any(), any()) } returns sseCall(
            (
                (
                (
                (
                (
                (
                (
                (
                (
                (
                (
                (
                "data: {\"choices\":[{\"delta\":{\"images\":[{\"type\":\"image_url\"," +
                ""
            ) +
                ""
            ) +
                ""
            ) +
                ""
            ) +
                ""
            ) +
                ""
            ) +
                ""
            ) +
                ""
            ) +
                ""
            ) +
                ""
            ) +
                ""
            ) +
                "\"image_url\":{\"url\":\"data:image/png;base64,iVBORw0KGgo=\"}" +
                ",\"index\":0}],\"role\":\"assistant\"},\"finish_reason\":null}" +
                "]}"
            ),
            "data: [DONE]"
        )

        val chunks = adapter(api).completeStream("", emptyList()).toList()

        val final = chunks.filterIsInstance<AIStreamChunk.Final>().single()
        assertEquals(1, final.response.images.size)
        assertEquals("image/png", final.response.images.single().mimeType)
        assertEquals("iVBORw0KGgo=", final.response.images.single().base64Data)
    }

    @Test
    fun streamChat_budgetExceeded_abortsWithoutFinal() = runTest {
        val api = api()
        val content = "x".repeat(MAX_STREAM_CHARS / 2 + 1)
        every { api.streamChatCompletion(any(), any(), any(), any()) } returns sseCall(
            "data: {\"choices\":[{\"delta\":{\"content\":\"$content\"}}]}",
            "data: {\"choices\":[{\"delta\":{\"content\":\"$content\"}}]}",
            "data: [DONE]"
        )
        val chunks = mutableListOf<AIStreamChunk>()
        try {
            adapter(api).apply { maxNetworkRetries = 0 }
                .completeStream("", emptyList()).toList(chunks)
            org.junit.Assert.fail("Expected response_too_large")
        } catch (e: StreamApiException) {
            assertEquals("response_too_large", e.code)
            assertTrue(chunks.none { it is AIStreamChunk.Final })
        }
    }

    @Test
    fun streamChat_midStreamError_doesNotAbortWholeStream() = runTest {
        val api = api()
        every { api.streamChatCompletion(any(), any(), any(), any()) } returns sseCall(
            "data: {\"choices\":[{\"delta\":{\"content\":\"前\"},\"finish_reason\":null}]}",
            "data: {\"bogus\": true}", // 无 choices → 跳过
            "data: {\"choices\":[{\"delta\":{\"content\":\"后\"},\"finish_reason\":\"stop\"}]}",
            "data: [DONE]"
        )

        val chunks = adapter(api).completeStream("", emptyList()).toList()

        val text = chunks.filterIsInstance<AIStreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("前后", text)
    }

    @Test
    fun gsonRequestRoundTripKeepsMaxTokensWireKey() {
        val gson = com.google.gson.Gson()
        val input = """{"model":"test","messages":[{"role":"user","content":"hi"}],"max_tokens":17}"""
        val decoded = gson.fromJson(input, ChatCompletionRequest::class.java)
        val output = gson.toJsonTree(decoded).asJsonObject

        assertTrue(output.has("max_tokens"))
        assertEquals(17, output.get("max_tokens").asInt)
        org.junit.Assert.assertFalse(output.has("maxTokens"))
    }

    @Test
    fun gsonResponseRoundTripPreservesWireKeys() {
        val gson = com.google.gson.Gson()
        val input = """
            {
              "id": "resp_1",
              "object": "chat.completion",
              "created": 1,
              "model": "test",
              "choices": [{
                "index": 0,
                "message": {"role": "assistant", "content": "ok"},
                "delta": null,
                "finish_reason": "stop"
              }],
              "usage": {
                "prompt_tokens": 17,
                "completion_tokens": 4,
                "total_tokens": 21
              }
            }
        """.trimIndent()
        val decoded = gson.fromJson(input, ChatCompletionResponse::class.java)
        val output = gson.toJsonTree(decoded).asJsonObject
        val choice = output.getAsJsonArray("choices").get(0).asJsonObject
        val usage = output.getAsJsonObject("usage")

        assertTrue(choice.has("finish_reason"))
        assertEquals("stop", choice.get("finish_reason").asString)
        assertTrue(usage.has("prompt_tokens"))
        assertEquals(17, usage.get("prompt_tokens").asInt)
    }
}
