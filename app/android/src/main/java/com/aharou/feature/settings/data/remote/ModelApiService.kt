package com.aharou.feature.settings.data.remote

import android.content.Context
import com.aharou.R
import com.aharou.feature.agent.domain.provider.ProviderRequestLimiter
import com.aharou.feature.agent.domain.provider.joinUrl
import com.aharou.feature.localmodel.domain.LocalModelManager
import com.aharou.feature.localmodel.domain.LocalModels
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderType
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

/** 调试详情回显的请求体上限：够看清端点与参数形态，又不至于把整份上下文塞进界面。 */
private const val MAX_REQUEST_BODY_CHARS = 800

/** 网络错误重试前的退避时长（毫秒）。 */
private const val NETWORK_RETRY_DELAY_MS = 3_000L
private val QUERY_SECRET =
    Regex(
        """([?&][^=&#]*(?:key|token|secret|password|auth|cookie)[^=&#]*=)[^&#]*""",
        RegexOption.IGNORE_CASE
    )

/** 拉取模型列表的结果，包含解析出的模型列表及完整的调试信息。 */
data class FetchModelsResult(
    val models: List<String>,
    val debugInfo: ModelTestResult
)

/** 拉取模型异常，附带调试信息。 */
class FetchModelsException(
    override val message: String,
    val debugInfo: ModelTestResult?
) : RuntimeException(message)

/** 测试模型连通性的结果，包含完整的请求/响应调试信息。 */
data class ModelTestResult(
    val success: Boolean,
    val latencyMs: Long,
    val message: String,
    val requestUrl: String = "",
    val requestHeaders: Map<String, String> = emptyMap(),
    val requestBody: String = "",
    val responseCode: Int = 0,
    val responseHeaders: Map<String, String> = emptyMap(),
    val responseBody: String = "",
    val errorDetail: String = ""
)

/**
 * 直接通过 OkHttp 调用提供商的 REST 接口来拉取模型列表与测试连通性，
 * 复用全局 OkHttpClient，独立于聊天用的 Retrofit 适配器。
 */
@Singleton
class ModelApiService @Inject constructor(
    private val client: OkHttpClient,
    private val localModelManager: LocalModelManager,
    private val requestLimiter: ProviderRequestLimiter,
    @param:ApplicationContext private val context: Context
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** 拉取提供商可用模型列表（OpenAI 兼容 / Anthropic 均为 GET /v1/models，Gemini 为 GET /v1beta/models）。 */
    suspend fun fetchModels(provider: AIProviderConfig): Result<FetchModelsResult> = withContext(Dispatchers.IO) {
        // 端侧模型的「模型列表」就是本地已下载的那几份 GGUF，不请求任何接口。
        if (provider.type == ProviderType.LOCAL) return@withContext fetchLocalModels()
        requestLimiter.initializeLimit(provider.id, provider.maxConcurrentRequests)
        requestLimiter.withPermit(provider.id) { fetchRemoteModels(provider) }
    }

    private fun fetchRemoteModels(provider: AIProviderConfig): Result<FetchModelsResult> {
        val type = provider.type
        val start = System.nanoTime()
        // recoverCatching 在外层作用域，看不到块内的 url 与请求头；
        // 排错时最需要的恰好是「请求发到哪了」，所以先带出来再兜底。
        val secrets = diagnosticSecrets(provider.firstUsableApiKey, provider.customHeaders)
        var failedUrl = ""
        var failedHeaders: Map<String, String> = emptyMap()
        return runCatching {
            // 空 Key 也放行（免鉴权供应商）；真正需要 Key 的平台会由上游返回鉴权错误。

            val modelsPath = if (type == ProviderType.GEMINI) "v1beta/models" else "v1/models"
            val url = if (provider.useFullUrl) provider.baseUrl else joinUrl(provider.baseUrl, modelsPath)
            failedUrl = redactDiagnostic(url, secrets)
            val request = Request.Builder()
                .url(url)
                .applyAuth(provider.firstUsableApiKey, type)
                .applyCustomHeaders(provider.customHeaders)
                .get()
                .build()

            val reqHeadersMap = maskedHeaders(request, secrets)
            failedHeaders = reqHeadersMap

            client.newCall(request).execute().use { response ->
                val latency = (System.nanoTime() - start) / 1_000_000
                val body = response.body?.string().orEmpty()
                val responseSecrets = secrets + responseHeaderSecrets(response.headers)
                val safeBody = redactDiagnostic(body, responseSecrets)
                val respHeadersMap = maskedHeaders(response.headers, responseSecrets)

                if (!response.isSuccessful) {
                    val debug = ModelTestResult(
                        success = false,
                        latencyMs = latency,
                        message = redactDiagnostic("HTTP ${response.code}: ${safeBody.take(n = 160)}", secrets),
                        requestUrl = failedUrl,
                        requestHeaders = reqHeadersMap,
                        requestBody = "",
                        responseCode = response.code,
                        responseHeaders = respHeadersMap,
                        responseBody = safeBody,
                        errorDetail = safeBody
                    )
                    throw FetchModelsException(
                        redactDiagnostic("HTTP ${response.code}: ${safeBody.take(n = 200)}", secrets),
                        debug
                    )
                }

                // 有的网关用 HTTP 200 + 业务错误码回鉴权失败（如讯飞系返回 `data: {}`），
                // 直接 jsonArray 会抛序列化异常把真实原因盖掉，故先判定类型再取。
                val jsonObj = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject
                val data = jsonObj?.let { obj ->
                    if (type == ProviderType.GEMINI) obj["models"] as? JsonArray else obj["data"] as? JsonArray
                } ?: run {
                    val serverError = jsonObj?.let { serverErrorMessage(it) }
                    val message = if (serverError != null) {
                        redactDiagnostic(context.getString(R.string.provider_fetch_server_error, serverError), secrets)
                    } else {
                        context.getString(R.string.provider_fetch_missing_fields)
                    }
                    val errorDetail = if (serverError != null) {
                        redactDiagnostic(context.getString(R.string.provider_fetch_server_error_detail, serverError,
                            safeBody), secrets)
                    } else {
                        context.getString(R.string.provider_fetch_missing_fields_detail, safeBody)
                    }
                    val debug = ModelTestResult(
                        success = false,
                        latencyMs = latency,
                        message = message,
                        requestUrl = failedUrl,
                        requestHeaders = reqHeadersMap,
                        requestBody = "",
                        responseCode = response.code,
                        responseHeaders = respHeadersMap,
                        responseBody = safeBody,
                        errorDetail = errorDetail
                    )
                    throw FetchModelsException(message, debug)
                }

                val modelList = data.mapNotNull { 
                        it.jsonObject[if (type == ProviderType.GEMINI) "name" else "id"]?.jsonPrimitive?.contentOrNull 
                    }
                    .map { if (type == ProviderType.GEMINI) it.removePrefix("models/") else it }
                    .filter { it.isNotBlank() }
                    .sorted()

                val debug = ModelTestResult(
                    success = true,
                    latencyMs = latency,
                    message = context.getString(R.string.provider_fetch_success, modelList.size, latency),
                    requestUrl = url,
                    requestHeaders = reqHeadersMap,
                    requestBody = "",
                    responseCode = response.code,
                    responseHeaders = respHeadersMap,
                    responseBody = safeBody
                )
                FetchModelsResult(modelList, debug)
            }
        }.recoverCatching { e ->
            if (e is FetchModelsException) {
                throw e
            }
            val latency = (System.nanoTime() - start) / 1_000_000
            val fallback = context.getString(R.string.settings_models_fetch_failed)
            val debug = ModelTestResult(
                success = false,
                latencyMs = latency,
                message = redactDiagnostic(e.message ?: fallback, secrets),
                requestUrl = failedUrl,
                requestHeaders = failedHeaders,
                errorDetail = redactDiagnostic(e.stackTraceToString(), secrets)
            )
            throw FetchModelsException(debug.message, debug)
        }
    }

    /** 发送一条极短请求验证 Key + 模型 + 端点是否可用，返回耗时。 */
    suspend fun testModel(provider: AIProviderConfig, model: String): ModelTestResult = withContext(Dispatchers.IO) {
        // 端侧模型不经过网络，连通性测试就变成「权重在不在、能不能加载」。
        if (provider.type == ProviderType.LOCAL) return@withContext testLocalModel(model)
        requestLimiter.initializeLimit(provider.id, provider.maxConcurrentRequests)
        val start = System.nanoTime()
        fun attempt() = testModelOnce(
            start, provider.baseUrl, provider.firstUsableApiKey, provider.type,
            provider.useFullUrl, provider.useResponseApi, model, provider.customHeaders,
        )
        val first = requestLimiter.withPermit(provider.id) { attempt() }
        if (!first.retryable) return@withContext first.result
        // DNS 解析失败会被 libcore 缓存，紧接着重试必然重复失败；退避 3 秒不占并发名额。
        delay(NETWORK_RETRY_DELAY_MS)
        requestLimiter.withPermit(provider.id) { attempt() }.result
    }

    /** 一次尝试；「是否值得重试」随结果带出，因为网络异常类型只在 catch 里看得到。 */
    private fun testModelOnce(
        start: Long,
        baseUrl: String,
        apiKey: String,
        type: ProviderType,
        useFullUrl: Boolean,
        useResponseApi: Boolean,
        model: String,
        customHeaders: Map<String, String>
    ): TestAttempt {
        // 空 Key 也放行（免鉴权供应商）；真正需要 Key 的平台会由上游返回鉴权错误。
        val (url, payload) = when (type) {
            ProviderType.ANTHROPIC -> {
                val u = if (useFullUrl) baseUrl else joinUrl(baseUrl, "v1/messages")
                u to """{"model":${model.jsonStr()},"max_tokens":1,"messages":[{"role":"user","content":"hi"}]}"""
            }
            ProviderType.GEMINI -> {
                // Interactions 的请求体是 `input`（step 序列或纯字符串），必须同时切到
                // v1beta/interactions 端点；仍打到 generateContent 会被以缺 `contents` 拒绝。
                // 图像模型（Nano Banana 系）只支持 Interactions，无论开关是否开启都强制切。
                if (useResponseApi || model.endsWith("-image", ignoreCase = true)) {
                    val u = if (useFullUrl) baseUrl else joinUrl(baseUrl, "v1beta/interactions")
                    u to """{"model":${model.jsonStr()},"input":"hi","store":false}"""
                } else {
                    val u = if (useFullUrl) {
                        baseUrl
                    } else {
                        val path = if (baseUrl.trimEnd('/').endsWith(model)) {
                            baseUrl.trimEnd('/') + ":generateContent"
                        } else {
                            joinUrl(baseUrl, "v1beta/models/$model:generateContent")
                        }
                        path
                    }
                    u to """{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}"""
                }
            }
            else -> {
                // Responses API 的请求体是 `input` 格式，必须同时切到 v1/responses 端点；
                // 仍打到 chat/completions 会被服务端以「missing field `messages`」拒绝。
                val path = if (useResponseApi) "v1/responses" else "v1/chat/completions"
                val u = if (useFullUrl) baseUrl else joinUrl(baseUrl, path)
                if (useResponseApi) {
                    u to """{"model":${model.jsonStr()},"input":[{"role":"user","content":"hi"}]}"""
                } else {
                    u to """{"model":${model.jsonStr()},"max_completion_tokens":1,"messages":""" +
                        """[{"role":"user","content":"hi"}]}"""
                }
            }
        }

        val request = runCatching {
            Request.Builder()
                .url(url)
                .applyAuth(apiKey, type)
                .applyCustomHeaders(customHeaders)
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
        }.getOrElse { e ->
            // 地址本身就非法（如少写协议头）：没有可发的请求，直接回失败结果。
            return TestAttempt(
                failure(
                    e,
                    url,
                    emptyMap(),
                    payload.take(MAX_REQUEST_BODY_CHARS),
                    start,
                    diagnosticSecrets(apiKey, customHeaders)
                )
            )
        }

        // 失败时用户要能看清「发到哪、带了什么头、发了什么体」：不回填这三项就分不清
        // 是地址错、鉴权错还是网络错，故在请求构造完就固定下来。
        val secrets = diagnosticSecrets(apiKey, customHeaders)
        val requestUrl = redactDiagnostic(request.url.toString(), secrets)
        val requestHeaders = maskedHeaders(request, secrets)
        val requestBody = redactDiagnostic(payload.take(MAX_REQUEST_BODY_CHARS), secrets)

        return try {
            client.newCall(request).execute().use { response ->
                val latency = elapsedMs(start)
                val body = response.body?.string().orEmpty()
                val responseSecrets = secrets + responseHeaderSecrets(response.headers)
                val safeBody = redactDiagnostic(body, responseSecrets)
                val respHeadersMap = maskedHeaders(response.headers, responseSecrets)
                TestAttempt(
                    ModelTestResult(
                        success = response.isSuccessful,
                        latencyMs = latency,
                        message = if (response.isSuccessful) {
                            context.getString(R.string.provider_test_success, latency)
                        } else {
                            redactDiagnostic("HTTP ${response.code}: ${safeBody.take(n = 160)}", secrets)
                        },
                        requestUrl = requestUrl,
                        requestHeaders = requestHeaders,
                        requestBody = requestBody,
                        responseCode = response.code,
                        responseHeaders = respHeadersMap,
                        responseBody = safeBody,
                        errorDetail = if (response.isSuccessful) "" else safeBody
                    )
                )
            }
        } catch (e: Exception) {
            TestAttempt(
                failure(e, requestUrl, requestHeaders, requestBody, start, secrets),
                retryable = e.isRetryableNetworkError()
            )
        }
    }

    /** 失败结果：URL、打码后的请求头、截断的请求体必须带上，否则分不清错在哪一层。 */
    private fun failure(
        e: Throwable,
        requestUrl: String,
        requestHeaders: Map<String, String>,
        requestBody: String,
        start: Long,
        secrets: List<String> = emptyList()
    ): ModelTestResult = ModelTestResult(
        success = false,
        latencyMs = elapsedMs(start),
        message = redactDiagnostic(e.message ?: context.getString(R.string.chat_error_title), secrets),
        requestUrl = redactDiagnostic(requestUrl, secrets),
        requestHeaders = requestHeaders.mapValues { redactDiagnostic(it.value, secrets) },
        requestBody = redactDiagnostic(requestBody, secrets),
        errorDetail = redactDiagnostic(e.stackTraceToString(), secrets)
    )

    /** 单次尝试的结果，附带是否值得退避重试。 */
    private data class TestAttempt(val result: ModelTestResult, val retryable: Boolean = false)

    private fun elapsedMs(start: Long): Long = (System.nanoTime() - start) / 1_000_000

    /** DNS 解析失败 / 连接被拒 / 超时 才值得重试：换个解析结果或网络状态就可能成功。 */
    private fun Throwable.isRetryableNetworkError(): Boolean {
        var current: Throwable? = this
        var depth = 0
        while (current != null && depth < 4) {
            when (current) {
                is UnknownHostException, is ConnectException, is SocketTimeoutException,
                is InterruptedIOException -> return true
            }
            current = current.cause
            depth++
        }
        return false
    }

    /** 带凭据的请求头一律打码（保留前 7 位与后 4 位，便于核对是哪把 Key）：调试详情会展示给用户。 */
    private fun maskedHeaders(request: Request, secrets: List<String> = emptyList()): Map<String, String> =
        request.headers.names().associateWith { name ->
            val raw = request.header(name).orEmpty()
            val header = name.lowercase()
            val sensitive = header == "authorization" || header.contains("key") ||
                header.contains("token") || header.contains("secret") || header.contains("cookie") ||
                header.contains("password")
            redactDiagnostic(raw, secrets, maskSensitive = sensitive)
        }

    private fun maskedHeaders(headers: okhttp3.Headers, secrets: List<String>): Map<String, String> =
        headers.names().associateWith { name ->
            val raw = headers[name].orEmpty()
            val header = name.lowercase()
            val sensitive = header == "authorization" || header.contains("key") ||
                header.contains("token") || header.contains("secret") || header.contains("cookie") ||
                header.contains("password")
            redactDiagnostic(raw, secrets, maskSensitive = sensitive)
        }

    private fun redactDiagnostic(value: String, secrets: List<String>, maskSensitive: Boolean = false): String {
        var result = value
        secrets.filter(String::isNotBlank).distinct().sortedByDescending(String::length).forEach { secret ->
            result = result.replace(secret, maskSecret(secret))
        }
        result = QUERY_SECRET.replace(result) { match -> "${match.groupValues[1]}***" }
        return if (maskSensitive && result == value) maskSecret(result) else result
    }

    private fun responseHeaderSecrets(headers: okhttp3.Headers): List<String> = headers.names().flatMap { name ->
        val key = name.lowercase()
        if (key != "set-cookie" && !key.contains("token") && !key.contains("secret") && !key.contains("password")) {
            emptyList()
        } else {
            headers.values(name).flatMap { value ->
                listOf(value) + value.split(';', ',').mapNotNull { part ->
                    part.substringAfter('=', "").trim().trim('"').takeIf(String::isNotBlank)
                }
            }
        }
    }

    private fun diagnosticSecrets(apiKey: String, customHeaders: Map<String, String>): List<String> =
        listOf(apiKey) + customHeaders.values + customHeaders.filterKeys { name ->
            val key = name.lowercase()
            key.contains("key") || key.contains("token") || key.contains("secret") || key.contains("cookie") ||
                key.contains("password")
        }.values

    private fun maskSecret(raw: String): String =
        if (raw.length > 12) raw.take(n = 7) + "..." + raw.takeLast(n = 4) else "***"

    /** 从错误响应里取出可读描述（如 `code` + `desc` / `message` / `error.message`）；取不到返回 null。 */
    private fun serverErrorMessage(obj: JsonObject): String? {
        fun text(element: JsonElement?): String? = (element as? JsonPrimitive)?.contentOrNull
        val error = obj["error"] as? JsonObject
        val desc = text(obj["desc"])
            ?: text(obj["message"])
            ?: text(obj["msg"])
            ?: text(error?.get("message"))
        val code = text(obj["code"]) ?: text(error?.get("code"))
        if (desc.isNullOrBlank() && code.isNullOrBlank()) return null
        return when {
            desc.isNullOrBlank() -> "code=$code"
            code.isNullOrBlank() -> desc
            else -> "$desc (code=$code)"
        }
    }

    /**
     * 端侧模型的「可用模型列表」：只列已完整下载并校验过的。
     * 没下载的列出来只会让人点一次就报错，不如让用户先去「默认模型 → 本地模型」里下。
     */
    private fun fetchLocalModels(): Result<FetchModelsResult> {
        val models = LocalModels.ALL.filter { localModelManager.isReady(it.id) }.map { it.id }
        if (models.isEmpty()) {
            val message = context.getString(R.string.settings_local_model_not_downloaded)
            return Result.failure(
                FetchModelsException(message, ModelTestResult(success = false, latencyMs = 0, message = message))
            )
        }
        return Result.success(
            FetchModelsResult(
                models = models,
                debugInfo = ModelTestResult(success = true, latencyMs = 0, message = "端侧模型就绪 ${models.size} 个，无需联网")
            )
        )
    }

    /** 端侧模型的「连通性测试」：不碰网络，只看架构支不支持、权重在不在。 */
    private fun testLocalModel(model: String): ModelTestResult = when {
        !localModelManager.isSupportedOnThisDevice() -> {
            val message = context.getString(R.string.settings_local_model_not_supported)
            ModelTestResult(success = false, latencyMs = 0, message = message)
        }
        model.isBlank() || !localModelManager.isReady(model) -> {
            val message = context.getString(R.string.settings_local_model_not_downloaded)
            ModelTestResult(success = false, latencyMs = 0, message = message)
        }
        else -> ModelTestResult(success = true, latencyMs = 0, message = "端侧模型已就绪，无需联网")
    }

    private fun Request.Builder.applyAuth(apiKey: String, type: ProviderType): Request.Builder =
        if (apiKey.isBlank()) {
            // 免鉴权供应商（空 Key）：不带任何鉴权头，请求照常发出。
            this
        } else when (type) {
            ProviderType.ANTHROPIC -> this
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
            ProviderType.GEMINI -> this
                .header("x-goog-api-key", apiKey)
            else -> this.header("Authorization", "Bearer $apiKey")
        }

    private fun Request.Builder.applyCustomHeaders(customHeaders: Map<String, String>): Request.Builder =
        this.apply { customHeaders.forEach { (name, value) -> if (name.isNotBlank()) header(name, value) } }

    /** 转成安全的 JSON 字符串字面量（含引号、正确转义）。 */
    private fun String.jsonStr(): String = JsonPrimitive(this).toString()
}
