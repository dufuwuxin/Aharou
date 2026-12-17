package com.aharou.feature.settings.data.account

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.buffer
import java.net.URI
import java.security.SecureRandom
import java.util.UUID

/** Normal user website sessions only; no work-mode/local-task runtime or signing secret. */
internal object DoubaoAccountProtocol {
    const val WEB = "https://www.doubao.com"
    const val LOGIN = "$WEB/chat/"
    const val ACCOUNT = "/passport/account/info/v2/"
    const val CATALOG = "/alice/slot/action_bar_v3/brief_list"
    const val CHAT = "/chat/completion"
    private const val BOT = "7338286299411103781"
    private const val VERSION = "2.32.10"
    private const val HTTPS_PORT = 443
    private const val MAX_COOKIE_LENGTH = 32768
    private const val PRINTABLE_ASCII_MIN = 32
    private const val PRINTABLE_ASCII_MAX = 126
    private const val DEVICE_ID_RANDOM_BITS = 53
    private const val MAX_DEVICE_ID = 9007199254740991L
    private const val HTTP_REDIRECT_MIN = 300
    private const val HTTP_REDIRECT_MAX = 399
    private const val HTTP_UNAUTHORIZED = 401
    private const val HTTP_FORBIDDEN = 403
    private const val MAX_LOGIN_FAILURE_CODE_LENGTH = 64
    private const val HTTP_BAD_GATEWAY = 502
    private const val CUSTOM_MODEL_THINKING_LEVEL = 10001
    private const val CONTENT_BLOCK_TYPE = 10000
    private const val MILLIS_PER_SECOND = 1000
    private const val SSE_EVENT_PREFIX_LENGTH = 6
    private const val SSE_DATA_PREFIX_LENGTH = 5
    private const val MAX_STREAM_BYTES = 32L * 1024 * 1024

    fun isWebOrigin(value: String): Boolean = try {
        val uri = URI(value)
        uri.scheme == "https" && uri.host == "www.doubao.com" && uri.rawUserInfo == null &&
            uri.port in setOf(-1, HTTPS_PORT)
    } catch (_: Exception) { false }

    fun requireCookie(cookie: String): String {
        if (cookie.isBlank() || cookie.length > MAX_COOKIE_LENGTH ||
            cookie.any { it.code !in PRINTABLE_ASCII_MIN..PRINTABLE_ASCII_MAX } ||
            cookie.split(';').none { pair -> pair.trim().let {
                val parts = it.split('=', limit = 2)
                parts.size == 2 && parts[0] in setOf("sessionid", "sessionid_ss", "sid_tt") && parts[1].isNotEmpty()
            } }) throw AccountProviderException("invalid_credentials", "Invalid Doubao website session",
                httpStatus = 400)
        return cookie
    }

    fun newDeviceId(): String = ((SecureRandom().nextLong() and
        ((1L shl DEVICE_ID_RANDOM_BITS) - 1)).coerceAtLeast(1)).toString()

    fun restore(value: JsonObject): AccountCredential {
        if (value.text("kind") != AccountProviderKind.DOUBAO.wireId) throw AccountProviderException("account_mismatch",
            "Doubao credentials require their provider kind",
            httpStatus = 400)
        val cookie = requireCookie(value.text("webCookie").orEmpty())
        val uid = value.text("userId")?.takeIf { it.matches(Regex("[1-9][0-9]{5,24}")) }
            ?: throw AccountProviderException("invalid_credentials", "Doubao account identity is missing",
                httpStatus = 400)
        val device = value.text("deviceId")?.takeIf { it.toLongOrNull()?.let { value -> value in 1L..
            MAX_DEVICE_ID } == true }
            ?: throw AccountProviderException("invalid_credentials", "Doubao device metadata is missing",
                httpStatus = 400)
        return AccountCredential(AccountProviderKind.DOUBAO, "website-session", null, null, device, uid,
            webCookie = cookie)
    }

    private fun headers(credential: AccountCredential): Map<String, String> = buildMap {
        val cookie = requireCookie(credential.webCookie.orEmpty())
        put("Cookie", cookie); put("Origin", WEB); put("Referer", LOGIN)
        put("User-Agent", AccountProviderProtocol.WEBSITE_USER_AGENT)
        cookie.split(';').map { it.trim().split('=', limit = 2) }
            .firstOrNull { it.size == 2 && it[0] == "passport_csrf_token" }?.let { put("x-tt-passport-csrf-token",
                it[1]) }
    }

    fun request(manager: AccountProviderManager, credential: AccountCredential, path: String, method: String = "GET",
        body: JsonObject? = null): Response {
        if (credential.kind != AccountProviderKind.DOUBAO || path !in setOf(ACCOUNT, CATALOG, CHAT)) {
            throw AccountProviderException("invalid_gateway", "Unexpected Doubao endpoint", httpStatus = 400)
        }
        val device = credential.deviceId
        if (device.toLongOrNull()?.let { it in 1L..MAX_DEVICE_ID } != true) throw AccountProviderException(
            "invalid_credentials",
            "Invalid Doubao device metadata",
            httpStatus = 400)
        val passport = path == ACCOUNT
        val url = (WEB + path).toHttpUrl().newBuilder().apply {
            mapOf("aid" to "497858", "device_platform" to "web", "samantha_web" to "1",
                "version_code" to "20800", "language" to "zh", "region" to "CN", "sys_region" to "CN",
                "web_id" to device, "device_id" to device).forEach { (key, value) -> addQueryParameter(key, value) }
            if (!passport) { addQueryParameter("pc_version", VERSION); addQueryParameter("doubao_pc_version", VERSION) }
        }.build()
        val response = manager.request(url.toString(), method, body,
            headers(credential) + mapOf("Accept" to if (path == CHAT) "text/event-stream" else "application/json"))
        if (path != CHAT && !response.isSuccessful) {
            val status = response.code
            response.close()
            throw AccountProviderException("doubao_http_$status", "Doubao validation endpoint returned HTTP $status",
                status)
        }
        if (response.code in setOf(HTTP_UNAUTHORIZED, HTTP_FORBIDDEN) ||
            response.code in HTTP_REDIRECT_MIN..HTTP_REDIRECT_MAX) {
            response.close()
            throw AccountProviderException("login_required",
                "Doubao session expired or access was challenged; complete the official website login again",
                httpStatus = 401)
        }
        return response
    }

    // Only these locally generated codes may cross the login IPC boundary.
    fun loginFailureCode(value: String?): String? = value?.takeIf {
        it.length <= MAX_LOGIN_FAILURE_CODE_LENGTH && it.matches(Regex(
            "doubao_(cookie_invalid|(identity|catalog)_(invalid|empty|network|http_[345][0-9]{2})|" +
                "catalog_empty_shape(?:_[0-9]{1,3}){5}|catalog_web_(identity|missing|format|empty|http_[345][0-9]{2}))"
        ))
    }

    private fun <T> loginStage(stage: String, block: () -> T): T = try {
        block()
    } catch (failure: java.io.IOException) {
        val error = failure as? AccountProviderException
        val reason = when {
            error == null -> "network"
            error.errorCode.matches(Regex("doubao_http_[345][0-9]{2}")) -> error.errorCode.removePrefix("doubao_")
            error.errorCode == "redirect_rejected" &&
                error.httpStatus in HTTP_REDIRECT_MIN..HTTP_REDIRECT_MAX -> "http_${error.httpStatus}"
            error.errorCode.matches(Regex("web_catalog_(identity|missing|format|empty|http_[345][0-9]{2})")) -> "web_" +
                error.errorCode.removePrefix("web_catalog_")
            error.errorCode == "empty_catalog" -> "empty"
            error.errorCode.matches(Regex("empty_catalog_shape(?:_[0-9]{1,3}){5}")) -> "empty_" +
                error.errorCode.removePrefix("empty_catalog_")
            else -> "invalid"
        }
        throw AccountProviderException("doubao_${stage}_$reason", "Doubao $stage validation failed",
            error?.httpStatus ?: HTTP_BAD_GATEWAY)
    }

    fun exchange(manager: AccountProviderManager, cookie: String, deviceId: String): AccountCredential {
        val session = try { requireCookie(cookie) } catch (_: AccountProviderException) {
            throw AccountProviderException("doubao_cookie_invalid", "Invalid Doubao website session", httpStatus = 400)
        }
        val provisional = AccountCredential(AccountProviderKind.DOUBAO, "website-session", null, null, deviceId, null,
            webCookie = session)
        val uid = loginStage("identity") {
            val data = manager.readJson(request(manager, provisional, ACCOUNT)).obj("data")
                ?: throw AccountProviderException("login_required", "Doubao account identity is missing",
                    httpStatus = 401)
            val identity = (data.text("user_id_str") ?:
                data.text("user_id"))?.takeIf { it.matches(Regex("[1-9][0-9]{5,24}")) }
            if (identity == null || data.text("error_code")?.let { it != "0" } == true ||
                data.text("is_visitor_account") in setOf("true", "1")) {
                throw AccountProviderException("login_required", "Sign in to a nonvisitor Doubao account",
                    httpStatus = 401)
            }
            identity
        }
        val credential = AccountCredential(AccountProviderKind.DOUBAO, "website-session", null, null, deviceId, uid,
            webCookie = session)
        loginStage("catalog") {
            val payload = catalogPayload(manager, credential)
            if (models(payload).isEmpty()) {
                val entries = payload.obj("data")?.array("entry_list") ?: JsonArray()
                val config = modelSwitch(payload)
                val v2 = config?.obj("menu_conf_v2")
                val modes = v2?.obj("mode_list")?.array("item_list")?.mapNotNull { it.objectOrNull() }.orEmpty()
                val candidates = (v2?.obj("model_list")?.array("item_list")?.size() ?: 0) +
                    modes.sumOf { it.obj("model_list")?.array("item_list")?.size() ?: 0 } +
                    (config?.obj("menu_conf")?.array("item_list")?.size() ?: 0)
                val counts = listOf(entries.size(), if (config == null) 0 else 1, modes.size,
                    modes.count { it.text("agent_mode") == "2" }, candidates)
                    .joinToString("_") { it.coerceIn(0, maximumValue = 999).toString() }
                val code = if (entries.isEmpty) "empty_catalog" else "empty_catalog_shape_$counts"
                throw AccountProviderException(code, "Doubao returned no usable chat models")
            }
        }
        return credential
    }

    private fun catalogPayload(manager: AccountProviderManager, credential: AccountCredential): JsonObject {
        val payload = manager.readJson(request(manager, credential, CATALOG, "POST", JsonObject().apply {
            addProperty("language_code", "zh"); addProperty("bot_id", BOT)
        }))
        if (payload.text("code") != "0" || modelSwitch(payload) != null) return payload
        val webpage = try { manager.request(LOGIN, headers = headers(credential) + ("Accept" to "text/html")) }
        catch (error: AccountProviderException) {
            if (error.errorCode != "redirect_rejected" ||
                error.httpStatus !in HTTP_REDIRECT_MIN..HTTP_REDIRECT_MAX) throw error
            throw AccountProviderException("web_catalog_http_${error.httpStatus}",
                "Doubao website directory redirect was rejected", error.httpStatus)
        }
        val html = webpage.use { response ->
            if (!response.isSuccessful) throw AccountProviderException("web_catalog_http_${response.code}",
                "Doubao website directory returned HTTP ${response.code}", response.code)
            if (response.body?.contentType()?.subtype != "html") throw AccountProviderException("web_catalog_format",
                "Doubao website directory is not HTML")
            val source = response.body?.source() ?: throw AccountProviderException("web_catalog_format",
                "Doubao website directory is missing")
            if (source.request(AccountProviderManager.MAX_JSON.toLong() +
                1)) throw AccountProviderException("response_too_large",
                "Doubao website directory exceeds the size limit")
            source.readUtf8()
        }
        val config = DoubaoWebsiteCatalog.config(html, credential.userId.orEmpty(), BOT)
        val data = payload.obj("data") ?: JsonObject().also { payload.add("data", it) }
        data.add("entry_list", JsonArray().apply { add(JsonObject().apply {
            addProperty("action_bar_key", "coco_deep_thinking")
            add("active_switch_conf", config)
        }) })
        return payload
    }

    fun catalog(manager: AccountProviderManager,
        credential: AccountCredential): List<AccountProviderModel> = models(catalogPayload(manager, credential))

    private fun modelSwitch(payload: JsonObject): JsonObject? =
        payload.obj("data")?.array("entry_list")?.mapNotNull { it.objectOrNull() }
        ?.firstOrNull { it.text("action_bar_key") == "coco_deep_thinking" ||
            (it.text("action_type") == "11" && it.obj("active_switch_conf")?.text("switch_type") == "1")
        }?.obj("active_switch_conf")

    fun models(payload: JsonObject): List<AccountProviderModel> {
        AccountProviderProtocol.check(payload)
        if (payload.text("code") != "0") throw AccountProviderException("invalid_response",
            "Doubao model directory has no success status")
        val config = modelSwitch(payload) ?: return emptyList()
        val result = linkedMapOf<String, AccountProviderModel>()
        fun add(item: JsonObject, workModeId: String? = null) {
            if (item.text("disabled") in setOf("true",
                "1") || item.obj("subscribe_config")?.text("need_upgrade") in setOf("true", "1")) return
            val id = item.text("model_item_key") ?: item.text("item_id") ?: return
            val name = item.text("name") ?: return
            val extra = item.obj("model_extra_params")
            val think = if (extra?.text("model_type") == "custom") CUSTOM_MODEL_THINKING_LEVEL else id.toIntOrNull() ?:
                item.text("item_id")?.toIntOrNull() ?: return
            val key = if (workModeId == null) id else "work:$id"
            result[key] = AccountProviderModel(key, if (workModeId == null) name else "$name · Work",
                function = if (workModeId == null) think.toString() else "work:$workModeId:$think",
                configName = extra?.text("provider_id").orEmpty(), modelName = if (workModeId == null) null else id)
        }
        val v2 = config.obj("menu_conf_v2")
        val modes = v2?.obj("mode_list")?.array("item_list") ?: JsonArray()
        for (mode in modes.mapNotNull { it.objectOrNull() }.filter { it.text("agent_mode") == "2" &&
            it.text("disabled") !in setOf("true",
            "1") && it.obj("subscribe_config")?.text("need_upgrade") !in setOf("true", "1") }) {
            mode.obj("model_list")?.array("item_list")?.mapNotNull { it.objectOrNull() }?.forEach { add(it) }
            val supported = mode.array("support_models")
            if (v2?.text("use_mode_model_list") !in setOf("true",
                "1")) v2?.obj("model_list")?.array("item_list")?.mapNotNull { it.objectOrNull() }?.filter { item ->
                supported.isEmpty || supported.any { support ->
                    val key = support.objectOrNull()?.let { it.text("model_item_key") ?: it.text("item_id") }
                        ?: support.takeIf { it.isJsonPrimitive }?.asString
                    key == (item.text("model_item_key") ?: item.text("item_id"))
                }
            }?.forEach { add(it) }
        }
        if (result.isEmpty()) config.obj("menu_conf")?.array("item_list")?.mapNotNull { it.objectOrNull() }
            ?.filter { it.text("agent_mode") in setOf(null, "2") && it.text("disabled") !in setOf("true", "1") &&
                it.obj("subscribe_config")?.text("need_upgrade") !in setOf("true", "1") }
            ?.forEach { group ->
                if (group.has("model_item_key") || group.has("item_id")) add(group)
                else group.array("item_list").mapNotNull { it.objectOrNull() }.forEach { add(it) }
            }
        for (mode in modes.mapNotNull { it.objectOrNull() }.filter { it.text("agent_mode") == "1" &&
            it.text("disabled") !in setOf("true",
                "1") && it.obj("subscribe_config")?.text("need_upgrade") !in setOf("true", "1") }) {
            val modeId = mode.text("mode_id")?.takeIf { it.matches(Regex("[0-9]{1,3}")) } ?: continue
            mode.obj("model_list")?.array("item_list")?.mapNotNull { it.objectOrNull() }?.forEach { add(it, modeId) }
            if (v2?.text("use_mode_model_list") !in setOf("true", "1")) {
                val supported = mode.array("support_models")
                v2?.obj("model_list")?.array("item_list")?.mapNotNull { it.objectOrNull() }?.filter { item ->
                    supported.isEmpty || supported.any { support ->
                        val key = support.objectOrNull()?.let { it.text("model_item_key") ?: it.text("item_id") }
                            ?: support.takeIf { it.isJsonPrimitive }?.asString
                        key == (item.text("model_item_key") ?: item.text("item_id"))
                    }
                }?.forEach { add(it, modeId) }
            }
        }
        return result.values.toList()
    }

    private const val MAX_MESSAGES = 256
    private const val MAX_TRANSCRIPT_CHARS = 512 * 1024

    private fun textMessages(source: JsonObject): JsonArray {
        val allowed = setOf("model", "messages", "stream", "stream_options")
        if (source.keySet().any { it !in allowed && !source.get(it).isJsonNull }) throw AccountProviderException(
            "unsupported_capability",
            "Doubao website chat supports plain text only; tools, images and generation overrides are not supported",
            httpStatus = 400)
        val messages = source.array("messages")
        if (messages.isEmpty || messages.size() > MAX_MESSAGES) throw AccountProviderException("unsupported_history",
            "Doubao requires a bounded plain-text conversation",
            httpStatus = 400)
        return messages
    }

    private fun textTranscript(source: JsonObject): String {
        val messages = textMessages(source)
        validateTextHistory(messages)
        if (messages.last().asJsonObject.text("role") != "user") throw AccountProviderException("unsupported_history",
            "Doubao text conversation must end with a user message",
            httpStatus = 400)
        // Website chat has no verified role-history API: preserve ordering as an explicit text transcript, not native roles.
        val transcript = "The following JSON is an ordered text conversation transcript, " +
            "not native session history. Reply to its final user message.\\n" + messages.toString()
        if (transcript.length > MAX_TRANSCRIPT_CHARS) throw AccountProviderException("request_too_large",
            "Doubao text transcript exceeds the size limit",
            httpStatus = 413)
        return transcript
    }

    fun completion(source: JsonObject, model: AccountProviderModel): JsonObject {
        val transcript = textTranscript(source)
        val now = System.currentTimeMillis()
        val localMessage = UUID.randomUUID().toString()
        val init = JsonObject().apply { addProperty("need_ack_conversation", true) }
        val task = JsonParser
            .parseString("""{""" +
            """"action":0,""" +
            """"thread_local_message_id":[""" +
            """"$localMessage"]""" +
            """,""" +
            """"runtime_type":1,""" +
            """"agent_task_param":{""" +
            """"runtime_type":1}""" +
            """,""" +
            """"agent_task_param_change":{""" +
            """"runtime_changed":false,""" +
            """"device_changed":false,""" +
            """"sandbox_auth_type_changed":false}""" +
            ""","need_modify_conversation":false,"task_input_json":"{\"schema_version\":1,\"project_context\":{}}"}""")
            .asJsonObject
        val workRoute = model.function?.takeIf { it.startsWith("work:") }?.split(':')
        val work = workRoute != null
        val modeId = if (work) workRoute.getOrNull(1)?.takeIf { it.matches(Regex("[0-9]{1,3}")) }
            ?: throw AccountProviderException("invalid_model", "Doubao Work model has no mode",
                httpStatus = 400) else "1"
        val nativeModel = if (work) model.modelName?.takeIf { model.id == "work:$it" }
            ?: throw AccountProviderException("invalid_model", "Doubao Work model has no native identity",
                httpStatus = 400) else model.id
        val think = (if (work) workRoute.getOrNull(2) else model.function)?.toIntOrNull()
            ?: throw AccountProviderException("invalid_model", "Doubao model has no native routing metadata",
                httpStatus = 400)
        val agentMode = if (work) 1 else 2
        return JsonObject().apply {
            add("client_meta", JsonObject().apply {
                addProperty("local_conversation_id",
                    "local_${now}_${UUID.randomUUID()}"); addProperty("conversation_id", "")
                addProperty("bot_id", BOT); addProperty("last_section_id", ""); add("last_message_index",
                    com.google.gson.JsonNull.INSTANCE)
            })
            add("messages", JsonArray().apply { add(JsonObject().apply {
                addProperty("local_message_id", localMessage); addProperty("message_status", 0)
                add("content_block", JsonArray().apply { add(JsonObject().apply {
                    addProperty("block_type", CONTENT_BLOCK_TYPE); addProperty("block_id", UUID.randomUUID().toString())
                    add("content", JsonObject().apply { add("text_block", JsonObject().apply { addProperty("text",
                        transcript) }) })
                }) })
            }) })
            add("option", JsonObject().apply {
                addProperty("create_time_ms", now); addProperty("agent_mode", agentMode); addProperty("need_deep_think",
                    think); addProperty("unique_key", UUID.randomUUID().toString())
                add("recovery_option", JsonObject().apply { addProperty("is_recovery",
                    false); addProperty("req_create_time_sec", now / MILLIS_PER_SECOND);
                    addProperty("append_sse_event_scene", 0) })
                addProperty("need_create_conversation", true); addProperty("is_old_user",
                    true); addProperty("message_from", 0)
                add("sse_recv_event_options", JsonObject().apply { addProperty("support_chunk_delta",
                    true) }); add("general_task_param", task)
                add("conversation_init_option", init); add("conversation_init_ext",
                    JsonObject().apply { addProperty("mode_id", modeId); addProperty("model_item_key", nativeModel) })
                add("model_config", JsonObject().apply { addProperty("model_item_key", nativeModel) })
                add("aggregate_params", JsonObject().apply { addProperty("provider_id", model.configName.orEmpty()) })
            })
            add("ext", JsonObject().apply {
                addProperty("general_task_param", task.toString()); addProperty("use_deep_think",
                    think.toString()); addProperty("agent_mode", agentMode.toString())
                addProperty("sub_conv_firstmet_type", "1"); addProperty("collection_id", ""); addProperty("is_finish",
                    "1")
                addProperty("conversation_init_option", init.toString()); addProperty("commerce_credit_config_enable",
                    "0")
            })
            add("user_context", JsonArray())
        }
    }

    private fun chunk(model: String, delta: JsonObject, finish: Boolean = false): JsonObject = JsonObject().apply {
        addProperty("object", "chat.completion.chunk"); addProperty("model", model)
        add("choices", JsonArray().apply { add(JsonObject().apply {
            addProperty("index", 0); add("delta", delta)
            if (finish) addProperty("finish_reason", "stop") else add("finish_reason",
                com.google.gson.JsonNull.INSTANCE)
        }) })
    }

    fun responseBody(upstream: ResponseBody, model: String, streaming: Boolean): ResponseBody {
        if (upstream.contentType()?.subtype != "event-stream") { upstream
            .close(); throw AccountProviderException("invalid_stream", "Doubao did not return a native event stream") }
        val converted = NativeSource(upstream, model).buffer()
        if (streaming) return object : ResponseBody() {
            override fun contentType() = "text/event-stream".toMediaType()
            override fun contentLength() = -1L
            override fun source() = converted
        }
        return converted.use { input ->
            val answer = StringBuilder(); val thinking = StringBuilder()
            while (true) {
                val line = input.readUtf8Line() ?: break
                if (!line.startsWith("data: ") || line == "data: [DONE]") continue
                val delta = JsonParser.parseString(line.removePrefix("data: ")).asJsonObject.array("choices").first()
                    .asJsonObject.obj("delta") ?: continue
                delta.rawText("content")?.let(answer::append); delta.rawText("reasoning_content")?.let(thinking::append)
            }
            val json = JsonObject().apply {
                addProperty("object", "chat.completion"); addProperty("model", model)
                add("choices", JsonArray().apply { add(JsonObject().apply {
                    addProperty("index", 0); addProperty("finish_reason", "stop")
                    add("message", JsonObject().apply { addProperty("role", "assistant"); addProperty("content",
                        answer.toString()); if (thinking.isNotEmpty()) addProperty("reasoning_content",
                        thinking.toString()) })
                }) })
            }
            json.toString().toResponseBody(AccountProviderManager.JSON)
        }
    }

    private class NativeSource(private val upstream: ResponseBody, private val model: String) : Source {
        private val input = upstream.source()
        private val pending = Buffer()
        private var done = false
        private var ack = false
        private var answer = false
        private var total = 0L
        private fun frame() {
            var event = ""
            val data = StringBuilder()
            var size = 0
            while (true) {
                val line = input.readUtf8LineStrict(AccountProviderManager.MAX_JSON.toLong())
                size += line.toByteArray(Charsets.UTF_8).size
                if (size > AccountProviderManager.MAX_JSON) throw AccountProviderException("response_too_large",
                    "Doubao frame exceeds the size limit")
                if (line.isEmpty()) break
                if (line.startsWith("event:")) event = line.substring(SSE_EVENT_PREFIX_LENGTH).trim()
                if (line.startsWith("data:")) { if (data.isNotEmpty()) data.append('\n')
                    data.append(
                    line.substring(SSE_DATA_PREFIX_LENGTH)
                    .trimStart()) }
            }
            total += size
            if (total > MAX_STREAM_BYTES) throw AccountProviderException("response_too_large",
                "Doubao stream exceeds the size limit")
            if (data.isEmpty()) return
            val payload = try { JsonParser.parseString(data.toString())
                .asJsonObject } catch (_: RuntimeException) { throw AccountProviderException("invalid_stream",
                "Doubao returned malformed event data") }
            if (payload.text("code")?.let { it != "0" } == true) throw AccountProviderException("upstream_error",
                "Doubao rejected the chat request")
            when (event) {
                "SSE_ACK" -> ack = true
                "STREAM_ERROR" -> throw AccountProviderException("upstream_error", "Doubao returned a stream error")
                "FETCH_STREAM" -> throw AccountProviderException("unsupported_capability",
                    "Doubao requested an unsupported task handoff; local tasks and tool execution are not supported")
                "STREAM_CHUNK" -> {
                    if (!ack) throw AccountProviderException("invalid_stream",
                        "Doubao stream is missing its acknowledgement")
                    for (op in payload.array("patch_op")) for (entry in (op.objectOrNull()?.obj("patch_value")
                        ?.array("content_block") ?: JsonArray())) {
                        val block = entry.objectOrNull() ?: continue
                        val content = block.obj("content") ?: continue
                        val delta = JsonObject()
                        when (block.text("block_type")) {
                            "10000" -> content.obj("text_block")?.rawText("text")?.let { delta.addProperty("content",
                                it); answer = true }
                            "10040" -> content.obj("thinking_block")?.rawText("content")?.let { delta
                                .addProperty("reasoning_content", it) }
                            else -> throw AccountProviderException("unsupported_capability",
                                "Doubao returned unsupported nontext content")
                        }
                        if (delta.size() > 0) pending.writeUtf8("data: ${chunk(model, delta)}\n\n")
                    }
                }
                "SSE_REPLY_END" -> if (payload.text("end_type") == "3") {
                    if (!ack || !answer) throw AccountProviderException("empty_response",
                        "Doubao completed without an acknowledged text answer")
                    pending.writeUtf8("data: ${chunk(model, JsonObject(), true)}\n\ndata: [DONE]\n\n")
                    done = true
                    upstream.close()
                }
            }
        }
        override fun read(sink: Buffer, byteCount: Long): Long {
            require(byteCount >= 0)
            if (byteCount == 0L) return 0
            try { while (pending.size == 0L && !done) frame() }
            catch (_: java.io.EOFException) { upstream.close(); throw AccountProviderException("incomplete_stream",
                "Doubao stream ended before SSE_REPLY_END end_type=3") }
            catch (error: Exception) { upstream.close(); throw error }
            return if (pending.size == 0L && done) -1 else pending.read(sink, byteCount)
        }
        override fun timeout() = input.timeout()
        override fun close() = upstream.close()
    }
}

private fun validateTextHistory(messages: JsonArray) {
    for (row in messages) {
        val message = row.objectOrNull()
        if (message == null || message.text("role") !in setOf("system", "developer", "user", "assistant") ||
            message.keySet().any { it !in setOf("role", "content",
                "reasoning_content") && !message.get(it).isJsonNull } ||
            message.get("content")?.let { !it.isJsonPrimitive || !it.asJsonPrimitive.isString } != false) {
            throw AccountProviderException("unsupported_history",
                "Doubao text mode cannot consume tools, tool results or images; " +
                    "use a tool-capable provider for agent tasks",
                httpStatus = 400)
        }
    }
}
