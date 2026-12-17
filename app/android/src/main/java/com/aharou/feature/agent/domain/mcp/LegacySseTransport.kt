package com.aharou.feature.agent.domain.mcp

import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import com.aharou.core.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.BufferedReader
import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val HTTP_SUCCESS_MIN = 200
private const val HTTP_SUCCESS_MAX = 299

/** MCP Legacy SSE transport. The GET event stream carries responses for POSTed JSON-RPC messages. */
class LegacySseTransport(
    endpoint: String,
    client: OkHttpClient,
    private val extraHeaders: Map<String, String> = emptyMap(),
    private val authProvider: McpBearerProvider? = null,
    private val onClosed: (() -> Unit)? = null,
    private val json: Json = DEFAULT_JSON
) : McpTransport {

    private companion object {
        const val TAG = "McpLegacySse"
        const val MAX_ENDPOINT_EVENTS = 100
        const val MAX_SSE_LINE_CHARS = 64 * 1024
        const val MAX_SSE_EVENT_CHARS = 256 * 1024
        val JSON_MEDIA = "application/json".toMediaType()
        val DEFAULT_JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }

    private val serverUrl = endpoint.toHttpUrlOrNull()
        ?: throw IllegalArgumentException("MCP 服务器地址不是有效的 HTTP URL")
    private val httpClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val streamClient = httpClient.newBuilder()
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val requestIds = AtomicLong(0)
    private val closedNotified = AtomicBoolean(false)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonRpcResponse>>()
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()
    private val connectionMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()

    @Volatile
    private var closed = false

    private var streamCall: Call? = null
    private var messageEndpoint: HttpUrl? = null
    private var connectionReady: CompletableDeferred<HttpUrl>? = null

    init {
        require(serverUrl.scheme == "http" || serverUrl.scheme == "https") {
            "MCP 服务器地址必须使用 HTTP 或 HTTPS"
        }
        require(serverUrl.username.isEmpty() && serverUrl.password.isEmpty()) {
            "MCP 服务器地址不能包含用户名或密码"
        }
    }

    override suspend fun request(method: String, params: JsonObject?): JsonRpcResponse {
        ensureOpen()
        val id = requestIds.incrementAndGet()
        val response = CompletableDeferred<JsonRpcResponse>()
        pending[id] = response
        try {
            val timeoutMs = httpClient.callTimeoutMillis.toLong()
            val result = if (timeoutMs > 0) {
                withTimeoutOrNull(timeoutMs) { sendRequest(method, params, id, response) }
                    ?: throw McpException(message = "Legacy SSE 等待 $method 响应超时")
            } else {
                sendRequest(method, params, id, response)
            }
            if (result.id != id) throw McpException(message = "$method 响应 id 不匹配")
            result.error?.let {
                throw McpException(rpcCode = it.code, message = "$method 返回错误 [${it.code}] ${it.message}")
            }
            return result
        } finally {
            pending.remove(id, response)
        }
    }

    override suspend fun notify(method: String, params: JsonObject?) {
        ensureOpen()
        val timeoutMs = httpClient.callTimeoutMillis.toLong()
        val status = if (timeoutMs > 0) {
            withTimeoutOrNull(timeoutMs) { sendNotification(method, params) }
                ?: throw McpException(message = "Legacy SSE 发送 $method 通知超时")
        } else {
            sendNotification(method, params)
        }
        if (status !in HTTP_SUCCESS_MIN..HTTP_SUCCESS_MAX) FileLogger.w(TAG, "通知 $method 返回 HTTP $status")
    }

    override fun close() = closeSession(McpException(message = "Legacy SSE transport 已关闭"))

    private fun closeSession(error: McpException, notifyClosed: Boolean = false) {
        val calls: List<Call>
        val waiting: List<CompletableDeferred<JsonRpcResponse>>
        val connecting: CompletableDeferred<HttpUrl>?
        synchronized(stateLock) {
            if (closed) return
            closed = true
            calls = activeCalls.toList() + listOfNotNull(streamCall)
            streamCall = null
            activeCalls.clear()
            connecting = connectionReady
            connectionReady = null
            messageEndpoint = null
            waiting = pending.values.toList()
            pending.clear()
        }
        calls.forEach(Call::cancel)
        scope.cancel()
        connecting?.completeExceptionally(error)
        waiting.forEach { it.completeExceptionally(error) }
        if (notifyClosed && closedNotified.compareAndSet(false, true)) {
            runCatching { onClosed?.invoke() }
                .onFailure { FileLogger.w(TAG, "断线回调失败: ${it.message}") }
        }
    }

    override val isOpen: Boolean get() = !closed
    override val isAlive: Boolean get() = isOpen

    private fun ensureOpen() {
        if (closed) throw McpException(message = "Legacy SSE transport 已关闭")
    }

    private suspend fun sendRequest(
        method: String,
        params: JsonObject?,
        id: Long,
        response: CompletableDeferred<JsonRpcResponse>
    ): JsonRpcResponse {
        val target = ensureConnected()
        val payload = json.encodeToString(
            JsonRpcRequest.serializer(),
            JsonRpcRequest(id = id, method = method, params = params)
        )
        FileLogger.d(TAG, "→ [$method] id=$id")
        val status = postWithAuth(target, payload)
        if (status !in HTTP_SUCCESS_MIN..HTTP_SUCCESS_MAX) throw McpException(message = "HTTP $status 调用 $method 失败")
        return response.await()
    }

    private suspend fun sendNotification(method: String, params: JsonObject?): Int {
        val target = ensureConnected()
        val payload = json.encodeToString(JsonRpcNotification.serializer(), JsonRpcNotification(method, params))
        FileLogger.d(TAG, "→ notify [$method]")
        return postWithAuth(target, payload)
    }

    private suspend fun ensureConnected(): HttpUrl = connectionMutex.withLock {
        ensureOpen()
        synchronized(stateLock) { messageEndpoint }?.let { return@withLock it }
        synchronized(stateLock) { connectionReady }?.let { return@withLock it.await() }

        val (call, response) = openEventStream()
        val endpointReady = CompletableDeferred<HttpUrl>()
        synchronized(stateLock) {
            if (closed) {
                response.close()
                ensureOpen()
            }
            connectionReady = endpointReady
            streamCall = call
            scope.launch { readStream(response, endpointReady) }.invokeOnCompletion { response.close() }
        }
        endpointReady.await()
    }

    private suspend fun openEventStream(): Pair<Call, Response> {
        val auth = authProvider
        var bearer = auth?.accessToken()
        var refreshed = false
        while (true) {
            val call = streamClient.newCall(buildGetRequest(bearer))
            val response = executeCall(call)
            if (response.code == java.net.HttpURLConnection.HTTP_UNAUTHORIZED && auth != null && !refreshed) {
                response.close()
                refreshed = true
                bearer = auth.refreshAfterUnauthorized()
                continue
            }
            if (!response.isSuccessful) {
                val code = response.code
                response.close()
                throw McpException(message = "HTTP $code 建立 Legacy SSE 连接失败")
            }
            val type = response.body?.contentType()
            if (type?.type != "text" || type.subtype != "event-stream") {
                response.close()
                throw McpException(message = "Legacy SSE 服务器未返回 text/event-stream")
            }
            return call to response
        }
    }

    private suspend fun executeCall(call: Call): Response {
        synchronized(stateLock) {
            ensureOpen()
            activeCalls += call
        }
        return try {
            awaitCall(call)
        } finally {
            synchronized(stateLock) { activeCalls.remove(call) }
        }
    }

    private fun resolveMessageEndpoint(value: String): HttpUrl {
        val target = serverUrl.resolve(value.trim())
            ?: throw McpException(message = "Legacy SSE endpoint 不是有效的 URI")
        if (target.scheme != serverUrl.scheme || target.host != serverUrl.host || target.port != serverUrl.port ||
            target.username.isNotEmpty() || target.password.isNotEmpty() || target.encodedFragment != null
        ) {
            throw McpException(message = "Legacy SSE endpoint 必须与 MCP 服务器同源且不能包含凭据")
        }
        return target
    }

    private suspend fun postWithAuth(target: HttpUrl, body: String): Int {
        val auth = authProvider
        var bearer = auth?.accessToken()
        var refreshed = false
        while (true) {
            val status = executeCall(httpClient.newCall(buildPostRequest(target, body, bearer))).use { it.code }
            if (status != HttpURLConnection.HTTP_UNAUTHORIZED || auth == null || refreshed) return status
            refreshed = true
            bearer = auth.refreshAfterUnauthorized()
        }
    }

    private fun buildGetRequest(bearer: String?): Request = Request.Builder()
        .url(serverUrl)
        .headers(buildHeaders("text/event-stream", bearer, includeContentType = false))
        .get()
        .build()

    private fun buildPostRequest(target: HttpUrl, body: String, bearer: String?): Request = Request.Builder()
        .url(target)
        .headers(buildHeaders("application/json, text/event-stream", bearer, includeContentType = true))
        .post(body.toRequestBody(JSON_MEDIA))
        .build()

    private fun buildHeaders(accept: String, bearer: String?,
        includeContentType: Boolean): Headers = Headers.Builder().apply {
        add("Accept", accept)
        if (includeContentType) add("Content-Type", "application/json")
        bearer?.let { if (it.isNotBlank()) add("Authorization", "Bearer $it") }
        extraHeaders.forEach { (name, value) ->
            val oauthAuthorization = authProvider != null && name.equals("Authorization", ignoreCase = true)
            if (name.isNotBlank() && !oauthAuthorization) add(name, value)
        }
    }.build()

    private suspend fun readStream(response: Response, endpointReady: CompletableDeferred<HttpUrl>) {
        try {
            val reader = response.body?.charStream()?.buffered()
                ?: throw McpException(message = "Legacy SSE 服务器响应体为空")
            repeat(MAX_ENDPOINT_EVENTS) {
                val event = readEvent(reader)
                    ?: throw McpException(message = "Legacy SSE 流中未找到 endpoint 事件")
                if (event.name == "endpoint" && event.data.isNotBlank()) {
                    val target = resolveMessageEndpoint(event.data)
                    synchronized(stateLock) {
                        ensureOpen()
                        messageEndpoint = target
                    }
                    endpointReady.complete(target)
                    while (currentCoroutineContext().isActive) {
                        val incoming = readEvent(reader)
                            ?: throw McpException(message = "Legacy SSE 流已结束")
                        if (incoming.name.isEmpty() || incoming.name == "message") dispatchResponse(incoming)
                    }
                    return
                }
            }
            throw McpException(message = "Legacy SSE 流中未找到 endpoint 事件")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val failure = error as? McpException ?: McpException(message = "Legacy SSE 连接已断开", cause = error)
            closeSession(failure, notifyClosed = true)
            endpointReady.completeExceptionally(failure)
        }
    }

    private fun dispatchResponse(event: SseEvent) {
        val envelope = runCatching { json.parseToJsonElement(event.data) }.getOrNull() as? JsonObject ?: return
        if (envelope["jsonrpc"] != JsonPrimitive(JSONRPC_VERSION) || "method" in envelope || "params" in
            envelope) return
        val hasResult = "result" in envelope
        val hasError = "error" in envelope
        if (hasResult == hasError || (hasResult && envelope["result"] !is JsonObject) ||
            (hasError && envelope["error"] !is JsonObject)
        ) return
        val id = (envelope["id"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: return
        val response = runCatching { json.decodeFromJsonElement(JsonRpcResponse.serializer(), envelope) }
            .getOrNull() ?: return
        pending.remove(id)?.complete(response)
    }

    private fun readEvent(reader: BufferedReader): SseEvent? {
        var name = ""
        val data = StringBuilder()
        var size = 0
        while (true) {
            val line = readBoundedLine(reader) ?: return null
            size += line.length
            if (size > MAX_SSE_EVENT_CHARS) throw McpException(message = "Legacy SSE 事件超过大小限制")
            if (line.isEmpty()) {
                if (data.isNotEmpty() || name.isNotEmpty()) return SseEvent(name, data.toString().trimEnd('\n'))
                continue
            }
            if (line.startsWith(':')) continue
            val separator = line.indexOf(':')
            val field = if (separator < 0) line else line.substring(0, separator)
            val value = if (separator < 0) "" else line.substring(separator + 1).removePrefix(" ")
            when (field) {
                "event" -> name = value
                "data" -> data.append(value).append('\n')
            }
        }
    }

    private fun readBoundedLine(reader: BufferedReader): String? {
        val line = StringBuilder()
        while (true) {
            val char = reader.read()
            if (char == -1) return null
            if (char == '\n'.code) return line.toString().removeSuffix("\r")
            if (line.length == MAX_SSE_LINE_CHARS) throw McpException(message = "Legacy SSE 行超过大小限制")
            line.append(char.toChar())
        }
    }

    private suspend fun awaitCall(call: Call): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isCancelled) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (continuation.isCancelled) {
                    response.close()
                } else {
                    continuation.resume(response) { _, cancelledResponse, _ -> cancelledResponse.close() }
                }
            }
        })
    }

    private data class SseEvent(val name: String, val data: String)
}
