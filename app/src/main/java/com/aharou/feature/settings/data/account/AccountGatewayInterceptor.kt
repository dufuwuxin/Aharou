package com.aharou.feature.settings.data.account

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.ForwardingSink
import okio.ForwardingSource
import okio.buffer
import java.io.IOException

class AccountGatewayInterceptor internal constructor(
    private val manager: AccountProviderManager,
    private val cooldown: AccountCooldown = AccountCooldown(),
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host != AccountProviderManager.SENTINEL) return chain.proceed(request)
        return try {
            manager.withParentCall(chain.call()) {
                dispatch(request)
            }
        } catch (error: AccountProviderException) {
            error(request, error.httpStatus, error.errorCode, error.message ?: "Account provider request failed")
        } catch (_: IOException) {
            if (chain.call().isCanceled()) throw IOException("Account request cancelled")
            error(request, 502, "network_error", "Unable to reach the account provider")
        } catch (_: RuntimeException) {
            error(request, 400, "invalid_request", "Invalid account provider request")
        }
    }

    private fun dispatch(request: Request): Response {
        val url = request.url
        val segments = url.pathSegments
        if (url.scheme != "https" || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null || segments.size !in 4..5 || segments.getOrNull(2) != "v1") {
            throw AccountProviderException("invalid_gateway", "Invalid account gateway URL", 400)
        }
        val kind = AccountProviderKind.fromWireId(segments[0]) ?: throw AccountProviderException("invalid_provider", "Unknown account provider", 400)
        val id = segments[1]
        val endpoint = segments.drop(3).joinToString("/")
        if (endpoint == "models" && request.method == "GET") {
            val directory = manager.poolCatalog(id, kind)
            val models = directory.models
            val result = JsonObject().apply {
                addProperty("object", "list")
                addProperty("partial", directory.issues.isNotEmpty())
                add("account_errors", JsonArray().apply { directory.issues.forEach { issue -> add(JsonObject().apply {
                    addProperty("account_id", issue.accountId); addProperty("code", issue.errorCode)
                }) } })
                add("data", JsonArray().apply { models.forEach { model -> add(JsonObject().apply { addProperty("id", model.id); addProperty("object", "model"); addProperty("owned_by", kind.wireId) }) } })
            }
            return response(request, ResponseBody.create(AccountProviderManager.JSON, result.toString()))
        }
        if (endpoint != "chat/completions" || request.method != "POST") throw AccountProviderException("unsupported_endpoint", "Account gateway only supports models and chat/completions", 404)
        val body = readRequest(request)
        val modelId = body.text("model") ?: throw AccountProviderException("invalid_model", "A model ID is required", 400)
        val streaming = body.get("stream")?.asBoolean == true
        val slots = manager.accounts(id, kind)
        if (slots.isEmpty()) throw AccountProviderException("login_required", "Sign in to the account provider", 401)
        // 冷却中的账号排到队尾，减少反复撞已配额耗尽/限流的账号；全部冷却时仍全试（fail-open）。
        val ordered = cooldown.deferCooling(id, kind.wireId, slots, accountId = { it.accountId })
        var failure: IOException? = null
        for (slot in ordered) {
            try {
                val completed = manager.withPoolAccount(id, kind, slot.accountId) {
                    val model = manager.catalogForAccount(id, kind).firstOrNull { it.id == modelId } ?: return@withPoolAccount null
                    complete(request, id, kind, body, model, streaming, onStreamDone = { if (streaming) cooldown.clear(id, kind.wireId, slot.accountId) })
                }
                if (completed != null) {
                    val raw = completed.body
                    if (streaming && raw?.contentType()?.subtype?.contains("event-stream") == true) {
                        val source = object : ForwardingSource(raw.source()) {
                            private var settled = false
                            override fun read(sink: Buffer, byteCount: Long): Long = try {
                                super.read(sink, byteCount).also { count ->
                                    if (count == -1L && !settled) {
                                        settled = true
                                        cooldown.clear(id, kind.wireId, slot.accountId)
                                    }
                                }
                            } catch (error: IOException) {
                                if (!settled && error is AccountProviderException &&
                                    kind != AccountProviderKind.OUR_FREE_MODEL &&
                                    !(kind in setOf(AccountProviderKind.DEEPSEEK, AccountProviderKind.CODEARTS) && error.httpStatus == 403)
                                ) {
                                    cooldown.mark(id, kind.wireId, slot.accountId, error.httpStatus)
                                }
                                settled = true
                                try {
                                    super.close()
                                } catch (closeError: IOException) {
                                    if (closeError !== error) error.addSuppressed(closeError)
                                }
                                throw error
                            }
                        }.buffer()
                        return completed.newBuilder().body(object : ResponseBody() {
                            override fun contentType() = raw.contentType()
                            override fun contentLength() = raw.contentLength()
                            override fun source() = source
                        }).build()
                    }
                    cooldown.clear(id, kind.wireId, slot.accountId)
                    return completed
                }
            } catch (error: AccountProviderException) {
                if (kind == AccountProviderKind.OUR_FREE_MODEL) throw error
                // A website WAF refusal must not trigger account cycling to evade the block.
                if (kind in setOf(AccountProviderKind.DEEPSEEK, AccountProviderKind.CODEARTS) && error.httpStatus == 403) throw error
                if (error.httpStatus !in setOf(401, 402, 403, 429)) throw error
                cooldown.mark(id, kind.wireId, slot.accountId, error.httpStatus, retryAfterMs = error.retryAfterMs)
                failure = error
            } catch (error: IOException) {
                // Retrying after a write/read timeout can duplicate a billable completion.
                if (error !is java.net.ConnectException && error !is java.net.UnknownHostException &&
                    error !is java.net.NoRouteToHostException && error !is javax.net.ssl.SSLHandshakeException) throw error
                failure = error
            }
        }
        throw failure ?: AccountProviderException("unknown_model", "Model is absent from the account pool catalogs", 400)
    }

    private fun complete(request: Request, id: String, kind: AccountProviderKind, body: JsonObject, model: AccountProviderModel, streaming: Boolean, onStreamDone: () -> Unit): Response {
        val modelId = model.id
        if (kind == AccountProviderKind.OFFICEACE) {
            val upstream = OfficeAceAccountProtocol.complete(manager, id, body, model, streaming)
            return upstream.newBuilder().request(request).build()
        }
        if (kind == AccountProviderKind.DEEPSEEK) {
            val upstream = DeepSeekAccountProtocol.complete(manager, id, body, model.id)
            try {
                val raw = upstream.body ?: throw AccountProviderException("empty_response", "DeepSeek returned no response")
                val converted = DeepSeekAccountSse.body(raw, model.id)
                return response(request, if (streaming) converted else aggregate(converted, model.id))
            } catch (error: Exception) { upstream.close(); throw error }
        }
        if (kind == AccountProviderKind.CODEARTS) {
            val upstream = CodeArtsAccountProtocol.complete(manager, id, body, model.id)
            try {
                val raw = upstream.body ?: throw AccountProviderException("empty_response", "CodeArts returned no response")
                val converted = CodeArtsAccountProtocol.sseBody(raw, model.id)
                return response(request, if (streaming) converted else aggregate(converted, model.id))
            } catch (error: Exception) { upstream.close(); throw error }
        }
        val upstreamBody = when (kind) {
            AccountProviderKind.OUR_FREE_MODEL -> body.deepCopy()
            AccountProviderKind.DOUBAO -> DoubaoAccountProtocol.completion(body, model)
            AccountProviderKind.DUMATE -> body.deepCopy()
            AccountProviderKind.LOOMY -> LoomyAccountProtocol.request(body)
            AccountProviderKind.TRAE, AccountProviderKind.TRAE_GLOBAL -> TraeAccountProtocol.request(body, model)
            AccountProviderKind.WORKBUDDY, AccountProviderKind.WORKBUDDY_GLOBAL -> body.deepCopy().apply { addProperty("stream", true); remove("stream_options") }
            else -> body.deepCopy().apply { remove("reasoning_effort") }
        }
        val upstreamUrl = when (kind) {
            AccountProviderKind.OUR_FREE_MODEL -> OurFreeModelProtocol.BASE + "/chat/completions"
            AccountProviderKind.CODEARTS -> throw AccountProviderException("invalid_gateway", "Use CodeArts native completion", 400)
            AccountProviderKind.OFFICEACE -> throw AccountProviderException("invalid_gateway", "Use OfficeAce native completion", 400)
            AccountProviderKind.DEEPSEEK -> throw AccountProviderException("invalid_gateway", "Use DeepSeek native completion", 400)
            AccountProviderKind.DOUBAO -> DoubaoAccountProtocol.WEB + DoubaoAccountProtocol.CHAT
            AccountProviderKind.DUMATE -> DumateAccountProtocol.GATEWAY + "/chat/completions"
            AccountProviderKind.LOOMY -> manager.endpoints.loomy + "/api/v1/chat/completions"
            AccountProviderKind.RACCOON -> manager.endpoints.raccoon + "/api/web/llm/v2/chat/completions"
            AccountProviderKind.WORKBUDDY, AccountProviderKind.WORKBUDDY_GLOBAL -> manager.endpoints.workbuddy(kind) + "/v2/chat/completions"
            AccountProviderKind.TRAE, AccountProviderKind.TRAE_GLOBAL -> manager.endpoints.trae(kind) + "/api/agent/v3/llm_utils_chat"
        }
        val upstream = manager.authorized(id, kind, upstreamUrl, "POST", upstreamBody)
        if (!upstream.isSuccessful) {
            val status = upstream.code
            val retryAfterMs = if (status == 429) AccountCooldown.retryAfterMillis(upstream.headers) else null
            upstream.close()
            throw AccountProviderException("upstream_http", "Account provider returned HTTP $status", if (status in 400..499) status else 502, retryAfterMs)
        }
        val rawBody = upstream.body ?: run { upstream.close(); throw AccountProviderException("empty_response", "Account provider returned no body") }
        try {
            if (kind == AccountProviderKind.DOUBAO) return response(request, DoubaoAccountProtocol.responseBody(rawBody, modelId, streaming))
            if (kind.isTrae) {
                if (rawBody.contentType()?.subtype?.contains("json") == true) {
                    manager.readJson(upstream)
                    throw AccountProviderException("invalid_stream", "Trae returned JSON instead of its native event stream")
                }
                return response(request, TraeAccountProtocol.responseBody(rawBody, modelId, streaming))
            }
            if (rawBody.contentType()?.subtype?.contains("event-stream") != true) {
                val json = manager.readJson(upstream)
                if (json.array("choices").isEmpty) throw AccountProviderException("empty_response", "Account provider returned no completion")
                return response(request, ResponseBody.create(AccountProviderManager.JSON, json.toString()))
            }
            val checked = CheckedOpenAiBody(rawBody, onStreamDone)
            return response(request, if (streaming) checked else aggregate(checked, modelId))
        } catch (error: Exception) { upstream.close(); throw error }
    }

    private fun aggregate(body: ResponseBody, model: String): ResponseBody = body.use {
        val text = StringBuilder()
        val reasoning = StringBuilder()
        val calls = sortedMapOf<Int, JsonObject>()
        var reason = "stop"
        var usage: JsonObject? = null
        val source = it.source()
        while (!source.exhausted()) {
            val line = source.readUtf8LineStrict(512 * 1024)
            if (!line.startsWith("data: ") || line == "data: [DONE]") continue
            val chunk = JsonParser.parseString(line.substring(6)).asJsonObject
            chunk.obj("usage")?.let { value -> usage = value }
            val choice = chunk.array("choices").firstOrNull()?.objectOrNull() ?: continue
            choice.text("finish_reason")?.let { value -> reason = value }
            val delta = choice.obj("delta") ?: continue
            delta.rawText("content")?.let(text::append)
            delta.rawText("reasoning_content")?.let(reasoning::append)
            delta.array("tool_calls").forEach { element ->
                val incoming = element.asJsonObject
                val index = incoming.get("index")?.asInt ?: throw AccountProviderException("invalid_stream", "Tool fragment has no index")
                val call = calls.getOrPut(index) { JsonObject().apply { addProperty("type", "function"); add("function", JsonObject()) } }
                incoming.text("id")?.let { id -> call.addProperty("id", id) }
                incoming.obj("function")?.let { function ->
                    val target = call.obj("function")!!
                    listOf("name", "arguments").forEach { key -> function.rawText(key)?.let { value -> target.addProperty(key, target.rawText(key).orEmpty() + value) } }
                }
            }
        }
        val message = JsonObject().apply {
            addProperty("role", "assistant"); addProperty("content", text.toString())
            if (reasoning.isNotEmpty()) addProperty("reasoning_content", reasoning.toString())
            if (calls.isNotEmpty()) add("tool_calls", JsonArray().apply { calls.values.forEach { value -> add(value) } })
        }
        val result = JsonObject().apply {
            addProperty("id", "chatcmpl-account"); addProperty("object", "chat.completion"); addProperty("model", model)
            add("choices", JsonArray().apply { add(JsonObject().apply { addProperty("index", 0); add("message", message); addProperty("finish_reason", if (calls.isNotEmpty() && reason == "stop") "tool_calls" else reason) }) })
            usage?.let { value -> add("usage", value) }
        }
        ResponseBody.create(AccountProviderManager.JSON, result.toString())
    }

    private fun readRequest(request: Request): JsonObject {
        val body = request.body ?: throw AccountProviderException("invalid_request", "A request body is required", 400)
        if (body.contentLength() > AccountProviderManager.MAX_JSON) throw AccountProviderException("request_too_large", "Account request exceeds the size limit", 413)
        val buffer = Buffer()
        var count = 0L
        val sink = object : ForwardingSink(buffer) {
            override fun write(source: Buffer, byteCount: Long) {
                count += byteCount
                if (count > AccountProviderManager.MAX_JSON) throw AccountProviderException("request_too_large", "Account request exceeds the size limit", 413)
                super.write(source, byteCount)
            }
        }.buffer()
        body.writeTo(sink)
        sink.flush()
        return try { JsonParser.parseString(buffer.readUtf8()).asJsonObject } catch (_: RuntimeException) { throw AccountProviderException("invalid_request", "Request body must be a JSON object", 400) }
    }

    private fun response(request: Request, body: ResponseBody): Response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .header("Content-Type", body.contentType()?.toString() ?: "application/json").body(body).build()

    private fun error(request: Request, status: Int, code: String, message: String): Response {
        val json = JsonObject().apply { add("error", JsonObject().apply { addProperty("type", "account_provider_error"); addProperty("code", code); addProperty("message", message) }) }
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Account provider error")
            .body(ResponseBody.create("application/json".toMediaType(), json.toString())).build()
    }

    private class CheckedOpenAiBody(private val upstream: ResponseBody, private val onStreamDone: () -> Unit) : ResponseBody() {
        private val converted = object : okio.Source {
            val source = upstream.source()
            val pending = Buffer()
            var done = false
            var sawAnswer = false
            var total = 0L
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (byteCount == 0L) return 0
                while (pending.size == 0L && !done) {
                    val line = try { source.readUtf8LineStrict(512 * 1024) } catch (_: java.io.EOFException) { throw AccountProviderException("truncated_stream", "Account provider stream ended before completion") }
                    total += line.length
                    if (total > 32 * 1024 * 1024) throw AccountProviderException("response_too_large", "Account provider stream exceeds the size limit")
                    if (line.startsWith("data:")) {
                        val data = line.substring(5).trim()
                        if (data == "[DONE]") {
                            if (!sawAnswer) throw AccountProviderException("empty_response", "Account provider completed without an answer")
                            done = true
                        onStreamDone()
                        } else if (data.isNotEmpty()) {
                            val json = try { JsonParser.parseString(data).asJsonObject } catch (_: RuntimeException) { throw AccountProviderException("invalid_stream", "Account provider returned an invalid stream") }
                            AccountProviderProtocol.check(json)
                            if (json.array("choices").any { value ->
                                    val delta = value.objectOrNull()?.obj("delta")
                                    delta?.rawText("content")?.isNotEmpty() == true || delta?.rawText("reasoning_content")?.isNotEmpty() == true || delta?.array("tool_calls")?.isEmpty == false
                                }) sawAnswer = true
                        }
                    }
                    pending.writeUtf8(line + "\n")
                    if (done) pending.writeUtf8("\n")
                }
                return if (pending.size == 0L) -1 else pending.read(sink, byteCount)
            }
            override fun timeout() = source.timeout()
            override fun close() = upstream.close()
        }.buffer()
        override fun contentType() = "text/event-stream".toMediaType()
        override fun contentLength() = -1L
        override fun source() = converted
    }
}
