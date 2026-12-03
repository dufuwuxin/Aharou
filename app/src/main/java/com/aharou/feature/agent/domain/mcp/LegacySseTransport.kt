package com.aharou.feature.agent.domain.mcp

import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import com.aharou.core.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** MCP Legacy SSE transport. The GET event stream carries responses for POSTed JSON-RPC messages. */
class LegacySseTransport(
    endpoint: String,
    client: OkHttpClient,
    private val extraHeaders: Map<String, String> = emptyMap(),
    private val authProvider: McpBearerProvider? = null,
    private val json: Json = DEFAULT_JSON
) : McpTransport {

    private companion object {
        const val TAG = "McpLegacySse"
        const val MAX_ENDPOINT_EVENTS = 100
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
    private val requestIds = AtomicLong(0)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonRpcResponse>>()
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()
    private val connectionMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()

    @Volatile
    private var closed = false

    private var streamResponse: Response? = null
    private var readerJob: Job? = null
    private var messageEndpoint: HttpUrl? = null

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
        if (status !in 200..299) FileLogger.w(TAG, "通知 $method 返回 HTTP $status")
    }

    override fun close() {
        val calls: List<Call>
        val response: Response?
        val job: Job?
        val waiting: List<CompletableDeferred<JsonRpcResponse>>
        synchronized(stateLock) {
            if (closed) return
            closed = true
            calls = activeCalls.toList()
            activeCalls.clear()
            response = streamResponse
            streamResponse = null
            messageEndpoint = null
            job = readerJob
            readerJob = null
            waiting = pending.values.toList()
            pending.clear()
        }
        calls.forEach(Call::cancel)
        job?.cancel()
        response?.close()
        scope.cancel()
        waiting.forEach { it.completeExceptionally(McpException(message = "Legacy SSE transport 已关闭")) }
    }

    override val isOpen: Boolean get() = !closed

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
        val status = postWithAuth(target, payload, method)
        if (status !in 200..299) throw McpException(message = "HTTP $status 调用 $method 失败")
        return response.await()
    }

    private suspend fun sendNotification(method: String, params: JsonObject?): Int {
        val target = ensureConnected()
        val payload = json.encodeToString(JsonRpcNotification.serializer(), JsonRpcNotification(method, params))
        FileLogger.d(TAG, "→ notify [$method]")
        return postWithAuth(target, payload, method)
    }

    private suspend fun ensureConnected(): HttpUrl = connectionMutex.withLock {
        ensureOpen()
        synchronized(stateLock) {
            messageEndpoint?.let { return@withLock it }
        }

        val (response, reader) = openEventStream()
        try {
            val endpointEvent = awaitEndpointEvent(reader, response)
            val target = resolveMessageEndpoint(endpointEvent.data)
            synchronized(stateLock) {
                if (closed || streamResponse !== response) {
                    throw McpException(message = "Legacy SSE transport 已关闭")
                }
                messageEndpoint = target
                readerJob = scope.launch { readResponses(response, reader) }
            }
            target
        } catch (error: Throwable) {
            clearStream(response)
            response.close()
            throw error
        }
    }

    private suspend fun openEventStream(): Pair<Response, BufferedReader> {
        var bearer = authProvider?.accessToken()
        var refreshed = false
        while (true) {
            ensureOpen()
            val call = httpClient.newCall(buildGetRequest(bearer))
            val response = executeCall(call, longLived = true)
            if (response.code == 401 && authProvider != null && !refreshed) {
                response.close()
                refreshed = true
                bearer = authProvider.refreshAfterUnauthorized()
                continue
            }
            if (!response.isSuccessful) {
                val code = response.code
                response.close()
                throw McpException(message = "HTTP $code 建立 Legacy SSE 连接失败")
            }
            if (!response.header("Content-Type").orEmpty().contains("text/event-stream", ignoreCase = true)) {
                response.close()
                throw McpException(message = "Legacy SSE 服务器未返回 text/event-stream")
            }
            val reader = response.body?.charStream()?.buffered()
            if (reader == null) {
                response.close()
                throw McpException(message = "Legacy SSE 服务器响应体为空")
            }
            synchronized(stateLock) {
                if (closed) {
                    response.close()
                    throw McpException(message = "Legacy SSE transport 已关闭")
                }
                streamResponse = response
            }
            return response to reader
        }
    }

    private suspend fun executeCall(call: Call, longLived: Boolean = false): Response {
        if (longLived) call.timeout().timeout(0, TimeUnit.MILLISECONDS)
        synchronized(stateLock) {
            if (closed) throw McpException(message = "Legacy SSE transport 已关闭")
            activeCalls += call
        }
        return try {
            awaitCall(call)
        } finally {
            synchronized(stateLock) { activeCalls.remove(call) }
        }
    }

    private suspend fun awaitEndpointEvent(reader: BufferedReader, response: Response): SseEvent =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { response.close() }
            scope.launch(Dispatchers.IO) {
                try {
                    var events = 0
                    while (events < MAX_ENDPOINT_EVENTS) {
                        val event = readEvent(reader) ?: break
                        events++
                        if (event.name == "endpoint" && event.data.isNotBlank()) {
                            if (!continuation.isCancelled) continuation.resume(event)
                            return@launch
                        }
                    }
                    if (!continuation.isCancelled) {
                        continuation.resumeWithException(McpException(message = "Legacy SSE 流中未找到 endpoint 事件"))
                    }
                } catch (error: Exception) {
                    if (!continuation.isCancelled) continuation.resumeWithException(error)
                }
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

    private suspend fun postWithAuth(target: HttpUrl, body: String, method: String): Int {
        var bearer = authProvider?.accessToken()
        var refreshed = false
        while (true) {
            val response = executeCall(httpClient.newCall(buildPostRequest(target, body, bearer)))
            val status = response.use {
                if (it.code == 401 && authProvider != null && !refreshed) null else it.code
            }
            if (status != null) return status
            refreshed = true
            bearer = authProvider.refreshAfterUnauthorized()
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

    private fun buildHeaders(accept: String, bearer: String?, includeContentType: Boolean): Headers = Headers.Builder().apply {
        add("Accept", accept)
        if (includeContentType) add("Content-Type", "application/json")
        bearer?.let { if (it.isNotBlank()) add("Authorization", "Bearer $it") }
        extraHeaders.forEach { (name, value) ->
            val oauthAuthorization = authProvider != null && name.equals("Authorization", ignoreCase = true)
            if (name.isNotBlank() && !oauthAuthorization) add(name, value)
        }
    }.build()

    private suspend fun readResponses(response: Response, reader: BufferedReader) {
        var failure: Throwable? = null
        try {
            while (currentCoroutineContext().isActive) {
                val event = withContext(Dispatchers.IO) { readEvent(reader) } ?: break
                if (event.name.isEmpty() || event.name == "message") dispatchResponse(event)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            failure = error
        } finally {
            response.close()
            streamEnded(response, failure)
        }
    }

    private fun dispatchResponse(event: SseEvent) {
        val response = runCatching {
            json.decodeFromString(JsonRpcResponse.serializer(), event.data)
        }.getOrNull() ?: return
        val id = response.id ?: return
        pending.remove(id)?.complete(response)
    }

    private fun streamEnded(response: Response, failure: Throwable?) {
        val waiting: List<CompletableDeferred<JsonRpcResponse>>
        synchronized(stateLock) {
            if (streamResponse !== response) return
            streamResponse = null
            messageEndpoint = null
            readerJob = null
            waiting = if (closed) emptyList() else pending.values.toList()
        }
        val error = McpException(message = "Legacy SSE 连接已断开", cause = failure)
        waiting.forEach { it.completeExceptionally(error) }
    }

    private fun clearStream(response: Response) {
        synchronized(stateLock) {
            if (streamResponse === response) {
                streamResponse = null
                messageEndpoint = null
                readerJob = null
            }
        }
    }

    private fun readEvent(reader: BufferedReader): SseEvent? {
        var name = ""
        val data = StringBuilder()
        while (true) {
            val line = reader.readLine() ?: return if (data.isEmpty()) null else SseEvent(name, data.toString().trimEnd('\n'))
            if (line.isEmpty()) {
                if (data.isNotEmpty() || name.isNotEmpty()) return SseEvent(name, data.toString().trimEnd('\n'))
                continue
            }
            if (line.startsWith(':')) continue
            when {
                line.startsWith("event:") -> name = line.substring(6).removePrefix(" ")
                line.startsWith("data:") -> data.append(line.substring(5).removePrefix(" ")).append('\n')
            }
        }
    }

    private suspend fun awaitCall(call: Call): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (!continuation.isCancelled) continuation.resumeWithException(error)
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
