package com.aharou.feature.agent.domain.provider

import com.aharou.feature.agent.data.remote.anthropic.AnthropicApi
import com.aharou.feature.agent.data.remote.anthropic.AnthropicContentBlock
import com.aharou.feature.agent.data.remote.anthropic.AnthropicMessage
import com.aharou.feature.agent.data.remote.anthropic.AnthropicMessageRequest
import com.aharou.feature.agent.data.remote.anthropic.AnthropicMessageResponse
import com.aharou.feature.agent.data.remote.anthropic.AnthropicStopDetails
import com.aharou.feature.agent.data.remote.anthropic.AnthropicUsage
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.tool.ToolCall
import kotlinx.coroutines.test.runTest
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.Runs
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonObject
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response

class AnthropicAdapterTest {

    /** 捕获实际上送的请求体，并返回可配置的响应。 */
    private class FakeApi(var response: AnthropicMessageResponse) : AnthropicApi {
        var lastRequest: AnthropicMessageRequest? = null
        var streamCall: Call<ResponseBody>? = null

        override suspend fun createMessage(
            url: String,
            apiKey: String?,
            version: String,
            extraHeaders: Map<String, String>,
            request: AnthropicMessageRequest
        ): AnthropicMessageResponse {
            lastRequest = request
            return response
        }

        override fun streamMessage(
            url: String,
            apiKey: String?,
            version: String,
            extraHeaders: Map<String, String>,
            request: AnthropicMessageRequest
        ): Call<ResponseBody> = streamCall ?: throw UnsupportedOperationException("streamCall is not configured")
    }

    private fun response(
        content: List<AnthropicContentBlock> = listOf(AnthropicContentBlock(type = "text", text = "ok")),
        stopReason: String? = "end_turn",
        stopDetails: AnthropicStopDetails? = null,
        usage: AnthropicUsage = AnthropicUsage(inputTokens = 10, outputTokens = 5)
    ) = AnthropicMessageResponse(
        id = "msg_1",
        type = "message",
        role = "assistant",
        content = content,
        model = "claude-3-5-sonnet-20241022",
        stopReason = stopReason,
        stopSequence = null,
        stopDetails = stopDetails,
        usage = usage
    )

    private fun adapter(api: FakeApi, maxOutput: Int? = null): AnthropicAdapter =
        AnthropicAdapter(api).apply {
            apiKey = "k"
            providerId = "test-provider"
            maxOutputTokens = maxOutput
        }

    private fun sseCall(vararg lines: String): Call<ResponseBody> {
        val body = (lines.joinToString("\n") + "\n").toResponseBody(null)
        val call = mockk<Call<ResponseBody>>()
        every { call.enqueue(any()) } answers {
            firstArg<Callback<ResponseBody>>().onResponse(call, Response.success(body))
        }
        every { call.cancel() } just Runs
        every { call.isCanceled } returns false
        return call
    }

    private fun blocksOf(request: AnthropicMessageRequest?, role: String): List<AnthropicContentBlock> {
        val message = request?.messages?.first { it.role == role } ?: return emptyList()
        @Suppress("UNCHECKED_CAST")
        return message.content as? List<AnthropicContentBlock> ?: emptyList()
    }

    private fun toolCall(id: String) = ToolCall(id = id, name = "readFile", arguments = JsonObject(emptyMap()))

    @Test
    fun streamMessage_stopReasonBeforeEofIsACompleteResponse() = runTest {
        val api = FakeApi(response())
        api.streamCall = sseCall(
            """data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hello"}}""",
            """data: {"type":"message_delta","delta":{"stop_reason":"end_turn"}}"""
        )

        val chunks = adapter(api).apply { maxNetworkRetries = 0 }
            .completeStream("sys", listOf(AgentMessage.UserMessage(content = "hi"))).toList()

        val final = chunks.filterIsInstance<AIStreamChunk.Final>().single()
        assertEquals("hello", final.response.content)
        assertEquals("end_turn", final.response.stopReason)
    }

    @Test
    fun max_tokens_uses_model_metadata_output_limit() = runTest {
        val api = FakeApi(response())
        adapter(api, maxOutput = 64000).complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))

        assertEquals(64000, api.lastRequest?.maxTokens)
    }

    @Test
    fun topP_isSentWithoutThinkingAndOmittedWithThinking() = runTest {
        val api = FakeApi(response())
        adapter(api).apply { topP = 0.6f }.complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))
        assertEquals(0.6f, api.lastRequest?.topP)

        adapter(api).apply { topP = 0.6f }.complete(
            "sys", listOf(AgentMessage.UserMessage(content = "hi")), reasoningEffort = "high"
        )
        assertEquals(null, api.lastRequest?.topP)
    }

    @Test
    fun max_tokens_falls_back_when_metadata_missing() = runTest {
        val api = FakeApi(response())
        adapter(api, maxOutput = null).complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))

        assertEquals(16384, api.lastRequest?.maxTokens)
    }

    @Test
    fun max_tokens_leaves_room_for_content_above_thinking_budget() = runTest {
        val api = FakeApi(response())
        // 元数据上限比思考预算还小时不能直接用：max_tokens 必须大于 budget_tokens，否则服务端 400。
        adapter(api, maxOutput = 2048).complete(
            "sys",
            listOf(AgentMessage.UserMessage(content = "hi")),
            reasoningEffort = "high"
        )

        assertEquals(8192, api.lastRequest?.thinking?.budgetTokens)
        assertEquals(8192 + 4096, api.lastRequest?.maxTokens)
    }

    @Test
    fun thinking_and_redacted_blocks_are_snapshotted_in_order() = runTest {
        val api = FakeApi(
            response(
                content = listOf(
                    AnthropicContentBlock(type = "thinking", thinking = "先想想", signature = "sig-a"),
                    AnthropicContentBlock(type = "redacted_thinking", data = "opaque-blob"),
                    AnthropicContentBlock(type = "thinking", thinking = "再想想", signature = "sig-b"),
                    AnthropicContentBlock(type = "text", text = "答案")
                )
            )
        )
        val result = adapter(api).complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))

        assertEquals("答案", result.content)
        // 思考文本仍拼接给 UI 展示，但回传用的快照必须保留三个原始块及其顺序。
        assertEquals("先想想再想想", result.reasoning)
        val snapshot = result.thinkingBlocksJson
        assertTrue(snapshot != null && snapshot.contains("opaque-blob"))
        assertEquals(
            listOf("thinking", "redacted_thinking", "thinking"),
            Regex("\"type\":\"(\\w+)\"").findAll(snapshot!!).map { it.groupValues[1] }.toList()
        )
    }

    @Test fun missingCacheUsageIsUnknownAndNeverReducesTotalInput() = runTest {
        val api = FakeApi(response(usage = AnthropicUsage(inputTokens = 100, outputTokens = 5)))
        val missing = adapter(api).complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))
        assertEquals(100, missing.inputTokens)
        assertEquals(-1, missing.cachedInputTokens)
        api.response = response(usage = AnthropicUsage(inputTokens = 100, outputTokens = 5,
            cacheReadInputTokens = 0))
        assertEquals(
            0,
            adapter(
                api
            ).complete("sys", listOf(AgentMessage.UserMessage(content = "hi"))).cachedInputTokens
        )
    }

    @Test
    fun stop_details_and_cache_creation_are_surfaced() = runTest {
        val api = FakeApi(
            response(
                content = emptyList(),
                stopReason = "refusal",
                stopDetails = AnthropicStopDetails(type = "refusal", explanation = "违反使用政策"),
                usage = AnthropicUsage(
                    inputTokens = 10,
                    outputTokens = 0,
                    cacheReadInputTokens = 7,
                    cacheCreationInputTokens = 3
                )
            )
        )
        val result = adapter(api).complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))

        // 拒答时正文为空，只有 stop_details 里有可展示的理由。
        assertEquals("违反使用政策", result.stopDetail)
        assertTrue(result.isAborted)
        assertEquals(7, result.cachedInputTokens)
        assertEquals(3, result.cacheCreationTokens)
    }

    @Test
    fun assistant_history_replays_thinking_snapshot_verbatim() = runTest {
        val api = FakeApi(response())
        val snapshot = """[{"type":"thinking","thinking":"上轮思考","signature":"sig-a"},""" +
            """{"type":"redacted_thinking","data":"opaque-blob"}]"""
        adapter(api).complete(
            "sys",
            listOf(
                AgentMessage.UserMessage(content = "hi"),
                AgentMessage.AssistantMessage(
                    content = "上轮回答",
                    reasoning = "上轮思考",
                    signature = "sig-a",
                    thinkingBlocksJson = snapshot,
                    privateStateOrigin = privateStateOrigin(
                        "test-provider", "https://api.anthropic.com/v1/messages",
                        "claude-3-5-sonnet-20241022", "anthropic.messages"
                    )
                )
            )
        )

        val blocks = blocksOf(api.lastRequest, "assistant")
        assertEquals(listOf("thinking", "redacted_thinking", "text"), blocks.map { it.type })
        assertEquals("opaque-blob", blocks[1].data)
        assertEquals("sig-a", blocks[0].signature)
    }

    @Test
    fun assistant_history_from_another_model_does_not_replay_private_snapshot() = runTest {
        val sourceApi = FakeApi(
            response(
                content = listOf(
                    AnthropicContentBlock(type = "thinking", thinking = "模型 A 私有推理", signature = "sig-a"),
                    AnthropicContentBlock(type = "redacted_thinking", data = "opaque-a"),
                    AnthropicContentBlock(type = "text", text = "模型 A 正文"),
                    AnthropicContentBlock(
                        type = "tool_use",
                        id = "call-a",
                        name = "readFile",
                        input = mapOf("path" to "a.txt")
                    )
                ),
                stopReason = "tool_use"
            )
        )
        val source = adapter(sourceApi).apply { model = "model-a" }
            .complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))
        assertEquals("model-a", sourceApi.lastRequest?.model)
        val assistant = AgentMessage.AssistantMessage(
            content = source.content,
            toolCalls = source.toolCalls,
            reasoning = source.reasoning.orEmpty(),
            signature = source.signature.orEmpty(),
            thinkingBlocksJson = source.thinkingBlocksJson.orEmpty(),
            privateStateOrigin = source.privateStateOrigin
        )
        val history = listOf(
            AgentMessage.UserMessage(content = "hi"),
            assistant,
            AgentMessage.ToolResultMessage(id = "call-a", toolName = "readFile", result = "工具结果")
        )

        val sameModelApi = FakeApi(response())
        adapter(sameModelApi).apply { model = "model-a" }.complete("sys", history)
        val sameModelBlocks = blocksOf(sameModelApi.lastRequest, "assistant")
        assertEquals(listOf("thinking", "redacted_thinking", "text", "tool_use"), sameModelBlocks.map { it.type })
        assertEquals("模型 A 正文", sameModelBlocks[2].text)
        assertEquals("call-a", sameModelBlocks[3].id)
        assertEquals("sig-a", sameModelBlocks[0].signature)
        assertEquals("opaque-a", sameModelBlocks[1].data)

        val targetApi = FakeApi(response())
        adapter(targetApi).apply { model = "model-b" }.complete("sys", history)
        assertEquals("model-b", targetApi.lastRequest?.model)
        val targetBlocks = blocksOf(targetApi.lastRequest, "assistant")
        assertEquals("模型 A 正文", targetBlocks.first { it.type == "text" }.text)
        assertEquals("call-a", targetBlocks.single { it.type == "tool_use" }.id)
        @Suppress("UNCHECKED_CAST")
        val resultBlocks = targetApi.lastRequest!!.messages.last().content as List<AnthropicContentBlock>
        assertEquals("call-a", resultBlocks.single { it.type == "tool_result" }.toolUseId)
        assertEquals("工具结果", resultBlocks.single { it.type == "tool_result" }.content)
        assertEquals("模型 A 正文", assistant.content)
        assertEquals("call-a", assistant.toolCalls.single().id)
        assertEquals(source.thinkingBlocksJson, assistant.thinkingBlocksJson)
        assertFalse(targetBlocks.any { it.type == "thinking" || it.type == "redacted_thinking" })
    }

    @Test
    fun private_state_origin_binds_leaf_identity_but_not_credentials() {
        val endpointA = "https://user-a:pass-a@gateway.example/v1/messages?" +
            "key=secret-a&Authorization=bearer-a&X-Api-Key=x-api-a&client_secret=client-a&tenant=blue&signature=sig-a"
        val endpointB = "https://user-b:pass-b@gateway.example/v1/messages?" +
            "key=secret-b&Authorization=bearer-b&X-Api-Key=x-api-b&client_secret=client-b&tenant=blue&signature=sig-b"
        val origin = requireNotNull(
            privateStateOrigin("profile-a", endpointA, "model-a", "anthropic.messages")
        )
        assertEquals(
            origin,
            privateStateOrigin("profile-a", endpointB, "model-a", "anthropic.messages")
        )
        assertFalse(origin.contains("gateway.example") || origin.contains("secret"))
        assertFalse(origin == privateStateOrigin("profile-b", "https://gateway.example/v1/messages?tenant=blue", "model-a", "anthropic.messages"))
        assertFalse(origin == privateStateOrigin("profile-a", "https://gateway.example/v2/messages?tenant=blue", "model-a", "anthropic.messages"))
        assertFalse(origin == privateStateOrigin("profile-a", "https://gateway.example/v1/messages?tenant=blue", "model-b", "anthropic.messages"))
        assertFalse(origin == privateStateOrigin("profile-a", "https://gateway.example/v1/messages?tenant=blue", "model-a", "anthropic.responses"))

        val history = listOf(
            AgentMessage.AssistantMessage(
                id = "assistant-1",
                content = "public answer",
                toolCalls = listOf(toolCall("call-1")),
                reasoning = "private reasoning",
                signature = "private signature",
                thinkingBlocksJson = "private snapshot",
                images = listOf(AgentImage("image/png", "aGVsbG8=", "image.png")),
                privateStateOrigin = origin
            )
        )
        assertEquals(history, history.forPrivateStateOrigin(origin))
        val projected = (history.forPrivateStateOrigin("pso:v1:other").single() as AgentMessage.AssistantMessage)
        assertEquals("assistant-1", projected.id)
        assertEquals("public answer", projected.content)
        assertEquals("call-1", projected.toolCalls.single().id)
        assertEquals(history.single().images, projected.images)
        assertEquals("", projected.reasoning)
        assertEquals("", projected.signature)
        assertEquals("", projected.thinkingBlocksJson)
        assertNull(projected.privateStateOrigin)
        assertEquals("private snapshot", (history.single() as AgentMessage.AssistantMessage).thinkingBlocksJson)
    }

    @Test
    fun assistant_history_falls_back_to_signature_block_without_snapshot() = runTest {
        val api = FakeApi(response())
        adapter(api).complete(
            "sys",
            listOf(
                AgentMessage.UserMessage(content = "hi"),
                // 旧数据/备份恢复只有 signature，没有原生快照。
                AgentMessage.AssistantMessage(
                    content = "上轮回答",
                    reasoning = "上轮思考",
                    signature = "sig-a",
                    privateStateOrigin = privateStateOrigin(
                        "test-provider", "https://api.anthropic.com/v1/messages",
                        "claude-3-5-sonnet-20241022", "anthropic.messages"
                    )
                )
            )
        )

        val blocks = blocksOf(api.lastRequest, "assistant")
        assertEquals(listOf("thinking", "text"), blocks.map { it.type })
        assertEquals("上轮思考", blocks[0].thinking)
        assertNull(blocks[0].data)
    }

    @Test
    fun assistant_history_sends_no_thinking_block_when_nothing_stored() = runTest {
        val api = FakeApi(response())
        adapter(api).complete(
            "sys",
            listOf(
                AgentMessage.UserMessage(content = "hi"),
                AgentMessage.AssistantMessage(content = "上轮回答")
            )
        )

        val blocks = blocksOf(api.lastRequest, "assistant")
        assertEquals(listOf("text"), blocks.map { it.type })
    }

    @Test
    fun parallel_tool_results_go_into_one_user_message() = runTest {
        val api = FakeApi(response())
        adapter(api).complete(
            "sys",
            listOf(
                AgentMessage.UserMessage(content = "hi"),
                AgentMessage.AssistantMessage(
                    content = "并行读两个文件",
                    toolCalls = listOf(toolCall("c1"), toolCall("c2"))
                ),
                AgentMessage.ToolResultMessage(id = "c1", toolName = "readFile", result = "a"),
                AgentMessage.ToolResultMessage(id = "c2", toolName = "readFile", result = "b")
            )
        )

        // 两个 tool_result 拆成两条 user 消息时，不合并连续 user 轮的网关会报
        // "tool_use ids were found without tool_result blocks immediately after"。
        val messages = api.lastRequest!!.messages
        assertEquals(listOf("user", "assistant", "user"), messages.map { it.role })
        @Suppress("UNCHECKED_CAST")
        val resultBlocks = messages.last().content as List<AnthropicContentBlock>
        assertEquals(listOf("tool_result", "tool_result"), resultBlocks.map { it.type })
        assertEquals(listOf("c1", "c2"), resultBlocks.map { it.toolUseId })
    }

    @Test
    fun user_message_keeps_cache_breakpoint_on_last_text_block() = runTest {
        val api = FakeApi(response())
        adapter(api).complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))

        val user: AnthropicMessage = api.lastRequest!!.messages.last { it.role == "user" }
        @Suppress("UNCHECKED_CAST")
        val blocks = user.content as List<AnthropicContentBlock>
        assertEquals("ephemeral", blocks.last().cacheControl?.get("type"))
    }

    @Test
    fun gson_tool_result_round_trip_preserves_wire_keys() {
        val gson = com.google.gson.Gson()
        val input = """{"type":"tool_result","tool_use_id":"call_123","content":"done","is_error":true}"""
        val decoded = gson.fromJson(input, AnthropicContentBlock::class.java)
        val output = gson.toJsonTree(decoded).asJsonObject

        assertTrue(output.has("tool_use_id"))
        assertEquals("call_123", output.get("tool_use_id").asString)
        assertTrue(output.has("is_error"))
        assertEquals(true, output.get("is_error").asBoolean)
    }
}
