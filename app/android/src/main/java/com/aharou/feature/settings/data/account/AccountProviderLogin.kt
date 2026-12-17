package com.aharou.feature.settings.data.account

import com.google.gson.JsonObject
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

private const val MAX_LOGIN_CALLBACK_VALUE_LENGTH = 16_384
private const val MAX_LOGIN_AUTH_CODE_LENGTH = 8_192
private const val LOGIN_EXPIRY_MILLIS = 600_000L
private const val LOGIN_SERVER_BACKLOG = 1
private const val LOGIN_SERVER_READ_TIMEOUT_MILLIS = 250
private const val LOGIN_BASE64_LINE_LENGTH = 64
private const val WORK_BUDDY_LOGIN_POLL_DELAY_MILLIS = 1_500L
private const val LOGIN_POLL_DELAY_MILLIS = 150L
private const val LOGIN_CALLBACK_READ_TIMEOUT_MILLIS = 1_500
private const val MAX_LOGIN_REQUEST_LINE_LENGTH = 16_384

class AccountLogin internal constructor(
    internal val id: String,
    internal val kind: AccountProviderKind,
    val url: String,
    val callbackPrefix: String?,
    internal val state: String,
    internal val revision: Long,
    internal val expiresAt: Long,
    internal val verifier: String,
    internal val deviceId: String,
    internal val server: ServerSocket? = null,
    internal val devicePublicKey: String? = null,
    internal val cookies: LoginCookies = LoginCookies(),
    internal val officeAceDpop: OfficeAceDpop? = null,
    internal val officeAceClockOffset: Long = 0L,
) {
    private val consumed = AtomicBoolean(false)
    internal val closed = AtomicBoolean(false)
    private val expiryTimer = if (server != null) java.util.Timer("AccountLoginExpiry", true).apply {
        schedule(
            object : java.util.TimerTask() { override fun run() {
                close()
            } },
            (expiresAt - System.currentTimeMillis()).coerceAtLeast(1L)
        )
    } else null
    @Volatile internal var code: String? = null
    @Volatile internal var traeTokens: TraeAccountProtocol.LoginTokens? = null
    private var webCookie: String? = null
    @Volatile internal var validationResult: ((String?) -> Unit)? = null
    internal val saved = AtomicBoolean(false)
    internal val completionNotified = AtomicBoolean(false)

    @Synchronized internal fun retryWebValidation(error: String): Boolean {
        val notify = validationResult ?: return false
        if (closed.get()) return false
        webCookie = null
        consumed.set(false)
        notify(error)
        return true
    }

    @Synchronized internal fun acceptWebCookie(origin: String, loginId: String, loginState: String, cookie: String,
        now: Long): Boolean {
        if (!kind.isWebSession || closed.get() || now >= expiresAt || loginId != id || loginState != state ||
            !(if (kind == AccountProviderKind.DEEPSEEK) DeepSeekAccountProtocol.isWebOrigin(origin) else if (kind ==
                AccountProviderKind.DOUBAO) DoubaoAccountProtocol.isWebOrigin(origin) else if (kind ==
                AccountProviderKind.CODEARTS) CodeArtsAccountProtocol.isWebOrigin(origin) else DumateAccountProtocol
                .isWebOrigin(origin))) return false
        try { if (kind == AccountProviderKind.DEEPSEEK) DeepSeekAccountProtocol.requireToken(cookie) else if (kind ==
            AccountProviderKind.DOUBAO) DoubaoAccountProtocol.requireCookie(cookie) else if (kind ==
            AccountProviderKind.CODEARTS) CodeArtsAccountProtocol.requireCookie(cookie) else DumateAccountProtocol
            .requireCookie(cookie) } catch (_: AccountProviderException) { return false }
        if (!consumed.compareAndSet(false, true)) return false
        webCookie = cookie
        return true
    }

    @Synchronized internal fun takeWebCookie(): String? = webCookie.also { webCookie = null }

    @Synchronized internal fun accept(value: String, now: Long): Boolean {
        if (closed.get() || consumed.get() || now >= expiresAt || value.length >
            MAX_LOGIN_CALLBACK_VALUE_LENGTH) return false
        val expected = callbackPrefix ?: return false
        return try {
            val uri = URI(value)
            val target = URI(expected)
            if (uri.scheme != target.scheme || uri.host != target.host || uri.port != target.port || uri.rawPath !=
                target.rawPath || uri.userInfo != null || uri.fragment != null) return false
            val pairs = (uri.rawQuery ?: return false).split('&').map {
                val parts = it.split('=', limit = 2)
                URLDecoder.decode(parts[0], "UTF-8") to URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
            }
            if (pairs.map { it.first }.distinct().size != pairs.size) return false
            val params = pairs.toMap()
            if (kind.isTrae && params.keys.any { it == "refreshToken" || it == "userJwt" }) {
                val tokens = TraeAccountProtocol.callbackTokens(value.toHttpUrl(), state, now) ?: return false
                if (!consumed.compareAndSet(false, true)) return false
                traeTokens = tokens
                return true
            }
            val authCode = if (kind.isTrae) {
                TraeAccountProtocol.callbackCode(value.toHttpUrl(), state) ?: return false
            } else {
                if (params["state"] != state || params.keys.any { it in setOf("error", "error_code", "refreshToken",
                    "refresh_token", "access_token") }) return false
                params["code"] ?: params["authCode"] ?: params["authorization_code"] ?: return false
            }
            if (authCode.isBlank() || authCode.length > MAX_LOGIN_AUTH_CODE_LENGTH || !consumed.compareAndSet(false,
                true)) return false
            code = authCode
            true
        } catch (_: Exception) { false }
    }

    @Synchronized internal fun close() {
        closed.set(true)
        code = null
        traeTokens = null
        webCookie = null
        validationResult = null
        expiryTimer?.cancel()
        cookies.clear()
        try { server?.close() } catch (_: java.io.IOException) { }
    }
    override fun toString(): String = "AccountLogin(${kind.wireId}, redacted)"
}

internal class LoginCookies {
    private val values = mutableListOf<okhttp3.Cookie>()
    @Synchronized fun absorb(response: okhttp3.Response) {
        val incoming = okhttp3.Cookie.parseAll(response.request.url, response.headers)
        for (cookie in incoming) {
            values.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
            values.add(cookie)
        }
    }
    @Synchronized fun headers(url: String): Map<String, String> {
        val target = url.toHttpUrl()
        val active = values.filter { it.matches(target) && it.expiresAt > System.currentTimeMillis() }
        return if (active.isEmpty()) emptyMap() else mapOf("Cookie" to
            active.joinToString("; ") { "${it.name}=${it.value}" })
    }
    @Synchronized fun clear() = values.clear()
}

internal object AccountProviderLogin {
    private fun nonce(): String = ByteArray(size = 32).also {
        SecureRandom().nextBytes(it)
    }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    suspend fun begin(manager: AccountProviderManager, id: String, kind: AccountProviderKind,
        revision: Long): AccountLogin {
        if (kind == AccountProviderKind.OUR_FREE_MODEL) throw AccountProviderException("anonymous_connection_required",
            "Use the anonymous connection action", httpStatus = 400)
        if (kind == AccountProviderKind.OFFICEACE) return OfficeAceAccountProtocol.begin(manager, id, revision)
        if (kind == AccountProviderKind.LOOMY) throw AccountProviderException("session_import_required",
            "Loomy requires a user-provided session", httpStatus = 400)
        val state = nonce()
        val verifier = nonce()
        val deviceId = UUID.randomUUID().toString()
        val expiresAt = System.currentTimeMillis() + LOGIN_EXPIRY_MILLIS
        if (kind == AccountProviderKind.DEEPSEEK) {
            return AccountLogin(id, kind, DeepSeekAccountProtocol.LOGIN, null, state, revision, expiresAt, verifier,
                deviceId)
        }
        if (kind == AccountProviderKind.DOUBAO) {
            return AccountLogin(id, kind, DoubaoAccountProtocol.LOGIN, null, state, revision, expiresAt, verifier,
                DoubaoAccountProtocol.newDeviceId())
        }
        if (kind == AccountProviderKind.DUMATE) {
            return AccountLogin(id, kind, DumateAccountProtocol.LOGIN, null, state, revision, expiresAt, verifier,
                deviceId)
        }
        if (kind == AccountProviderKind.CODEARTS) {
            return AccountLogin(id, kind, CodeArtsAccountProtocol.LOGIN, null, state, revision, expiresAt, verifier,
                deviceId)
        }
        if (kind.isWorkBuddy) {
            val cookies = LoginCookies()
            val data = manager.network {
                val response = manager.request(
                    manager.endpoints.workbuddy(kind) + "/v2/plugin/auth/state?platform=CLI",
                    "POST",
                    headers = workbuddyLoginHeaders(kind)
                )
                cookies.absorb(response)
                manager.readJson(response).let { it.obj("data") ?: it }
            }
            val remoteState = data.text("state") ?: data.text("authState") ?:
                throw AccountProviderException("invalid_login", "Login service did not return state")
            val url = data.text("authUrl") ?: throw AccountProviderException("invalid_login",
                "Login service did not return an authorization URL")
            val target = url.toHttpUrl()
            val allowed = if (kind ==
                AccountProviderKind.WORKBUDDY_GLOBAL) setOf("www.workbuddy.ai") else setOf("www.workbuddy.cn",
                "copilot.tencent.com", "accounts.tencent.com", "www.codebuddy.cn", "workbuddy.cn")
            if (target.scheme != "https" || target.host !in allowed || target.username.isNotEmpty() || target.password
                .isNotEmpty()) throw AccountProviderException("invalid_login", "Unexpected authorization website")
            return AccountLogin(id, kind, url, null, remoteState, revision, expiresAt, verifier, deviceId,
                cookies = cookies)
        }
        if (kind == AccountProviderKind.RACCOON) {
            val url = (manager.endpoints.raccoon + "/authorize").toHttpUrl().newBuilder()
                .addQueryParameter(
                    "login_source",
                    "desktop"
                ).addQueryParameter("appname", "办公小浣熊客户端").addQueryParameter("state", state).build()
            return AccountLogin(id, kind, url.toString(), "office-raccoon://auth/callback", state, revision, expiresAt,
                verifier, deviceId)
        }
        val server = manager.network {
            ServerSocket(0, LOGIN_SERVER_BACKLOG, InetAddress.getByName("127.0.0.1")).apply {
                soTimeout = LOGIN_SERVER_READ_TIMEOUT_MILLIS
            }
        }
        try {
            val keyPair = java.security.KeyPairGenerator.getInstance("EC").apply {
                initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
            val publicKey = "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(LOGIN_BASE64_LINE_LENGTH,
                byteArrayOf('\n'.code.toByte())).encodeToString(keyPair.public.encoded) + "\n-----END PUBLIC KEY-----\n"
            val prefix = "http://127.0.0.1:${server.localPort}/authorize"
            val callback = prefix
            val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
            )
            val url = (if (kind == AccountProviderKind
                .TRAE_GLOBAL) "https://www.trae.ai/authorization" else "https://www.trae.cn/authorization").toHttpUrl()
                .newBuilder()
                .addQueryParameter(
                    "login_version",
                    "1"
                ).addQueryParameter(
                    "auth_from",
                    "solo"
                ).addQueryParameter("login_channel", "native_ide")
                .addQueryParameter("plugin_version", "2.3.62834")
                .addQueryParameter("x_device_id", deviceId).addQueryParameter("x_machine_id", deviceId)
                .addQueryParameter("x_device_brand", "PC").addQueryParameter("x_device_type", "PC")
                .addQueryParameter(
                    "x_os_version",
                    if (kind == AccountProviderKind.TRAE_GLOBAL) "Windows 11 Pro" else "1.0"
                )
                .addQueryParameter(
                    "x_app_version",
                    "2.3.62834"
                ).addQueryParameter(
                    "x_app_type",
                    if (kind == AccountProviderKind.TRAE_GLOBAL) "trae" else "stable"
                )
                .addQueryParameter(
                    "auth_type",
                    "local"
                ).addQueryParameter("client_id", TraeAccountProtocol.SOLO_CLIENT_ID)
                .addQueryParameter("redirect", "0").addQueryParameter("login_trace_id", state)
                .addQueryParameter(
                    "auth_callback_url",
                    callback
                ).addQueryParameter("machine_id", deviceId).addQueryParameter("device_id", deviceId)
                .addQueryParameter(
                    "code_challenge",
                    challenge
                ).addQueryParameter("code_challenge_method", "S256").build()
            val authorizationUrl = url.toString()
            return AccountLogin(id, kind, authorizationUrl, prefix, state, revision, expiresAt, verifier, deviceId,
                server, publicKey)
        } catch (error: Exception) { server.close(); throw error }
    }

    suspend fun await(manager: AccountProviderManager, login: AccountLogin): AccountCredential {
        if (login.kind == AccountProviderKind.OFFICEACE) return OfficeAceAccountProtocol.await(manager, login)
        while (System.currentTimeMillis() < login.expiresAt && !login.closed.get()) {
            coroutineContext.ensureActive()
            if (login.kind.isWebSession) {
                val cookie = login.takeWebCookie()
                if (cookie != null) {
                    try {
                        return manager.network {
                            manager.requireAccountVersion(login.id, login.revision)
                            val credential = if (login.kind == AccountProviderKind.DEEPSEEK) DeepSeekAccountProtocol
                                .exchange(manager, cookie, login.deviceId)
                                else if (login.kind == AccountProviderKind.DOUBAO) DoubaoAccountProtocol
                                    .exchange(manager, cookie, login.deviceId)
                                else if (login.kind == AccountProviderKind.CODEARTS) CodeArtsAccountProtocol
                                    .exchange(manager, cookie, login.deviceId)
                                else DumateAccountProtocol.exchange(manager, cookie,
                                    login.deviceId).also { DumateAccountProtocol.validateDirectory(manager, it) }
                            manager.requireAccountVersion(login.id, login.revision)
                            credential
                        }
                    } catch (failure: java.io.IOException) {
                        manager.requireAccountVersion(login.id, login.revision)
                        if (!login.retryWebValidation((failure as? AccountProviderException)?.errorCode ?:
                            "network_error")) throw failure
                    }
                }
            } else if (login.kind.isWorkBuddy) {
                val response = manager.network {
                    val url = (manager.endpoints.workbuddy(login.kind) + "/v2/plugin/auth/token").toHttpUrl()
                        .newBuilder().addQueryParameter("state", login.state).build()
                    val response = manager.request(
                        url.toString(),
                        headers = workbuddyLoginHeaders(login.kind) + login.cookies.headers(url.toString())
                    )
                    login.cookies.absorb(response)
                    manager.readJson(response, allowLoginPending = true)
                }
                val data = response.obj("data") ?: response
                if (data.text("accessToken") != null) {
                    return manager.network {
                        val token = data.text("accessToken")!!
                        val accountUrl = (manager.endpoints.workbuddy(login.kind) + "/v2/plugin/login/account")
                            .toHttpUrl().newBuilder().addQueryParameter("state", login.state).build().toString()
                        val accountResponse = manager.request(accountUrl, headers = workbuddyLoginHeaders(login.kind) +
                            login.cookies.headers(accountUrl) + mapOf("Authorization" to "Bearer $token"))
                        login.cookies.absorb(accountResponse)
                        val account = manager.readJson(accountResponse).let { it.obj("data") ?: it }
                        val combined = data.deepCopy().apply {
                            account.text("uid")?.let { addProperty("userId", it) }
                            account.text("enterpriseId")?.let { addProperty("enterpriseId", it) }
                        }
                        manager.parseCredential(login.kind, combined, deviceId = login.deviceId)
                    }
                }
            } else {
                if (login.server != null && login.code == null && login.traeTokens ==
                    null) manager.network { readLoopback(login) }
                val tokens = login.traeTokens
                if (tokens != null) {
                    login.server?.close()
                    return manager.network { TraeAccountProtocol.exchangeLogin(manager, login, tokens) }
                }
                val code = login.code
                if (code != null) {
                    login.server?.close()
                    return manager.network {
                        val body = JsonObject()
                        val url = when (login.kind) {
                            AccountProviderKind.RACCOON -> {
                                body.addProperty("authorization_code", code)
                                manager.endpoints.raccoon + "/api/web/auth/v1/login_with_authorization_code"
                            }
                            else -> {
                                body.addProperty("ClientID", TraeAccountProtocol.SOLO_CLIENT_ID)
                                body.addProperty("AuthCode", code)
                                body.addProperty("CodeVerifier", login.verifier)
                                body.addProperty("IDEVersion", "0.1.69")
                                body.add("DeviceInfo", JsonObject().apply {
                                    addProperty("DeviceID", login.deviceId); addProperty("MachineID", login.deviceId)
                                    addProperty("PlatformCode", "IDE_PC"); addProperty("DeviceType",
                                        "PC"); addProperty("DeviceName", "Aharou")
                                    addProperty("ClientVersion", "0.1.69"); addProperty("DevicePublicKey",
                                        login.devicePublicKey)
                                })
                                manager.endpoints.traeOAuth(login.kind) + "/trae/api/v3/oauth/ExchangeToken"
                            }
                        }
                        val headers = if (login.kind.isTrae) TraeAccountProtocol.oauthHeaders else emptyMap()
                        val credential = manager.parseCredential(
                            login.kind,
                            manager.readJson(manager.request(url, "POST", body, headers)),
                            deviceId = login.deviceId
                        )
                        if (login.kind.isTrae) AccountCredential(login.kind, credential.accessToken,
                            credential.refreshToken,
                            credential.expiresAt,
                            credential.deviceId,
                            credential.userId,
                            TraeAccountProtocol.SOLO_DOMAIN,
                            credential.enterpriseId
                        )
                        else credential
                    }
                }
            }
            delay(if (login.kind.isWorkBuddy) WORK_BUDDY_LOGIN_POLL_DELAY_MILLIS else LOGIN_POLL_DELAY_MILLIS)
        }
        throw AccountProviderException("login_expired", "Login cancelled or expired; start a new login",
            httpStatus = 408)
    }

    private fun workbuddyLoginHeaders(kind: AccountProviderKind): Map<String, String> = mapOf(
        "Origin" to (if (kind == AccountProviderKind
            .WORKBUDDY_GLOBAL) "https://www.workbuddy.ai" else "https://www.codebuddy.cn"), "Referer" to (if (kind ==
            AccountProviderKind.WORKBUDDY_GLOBAL) "https://www.workbuddy.ai/" else "https://www.codebuddy.cn/"),
            "X-Requested-With" to "XMLHttpRequest",
        "User-Agent" to "CLI/2.63.2 CodeBuddy/2.63.2 Aharou/1.0",
    )

    private fun readLoopback(login: AccountLogin) {
        val server = login.server ?: return
        try {
            server.accept().use { socket ->
                socket.soTimeout = LOGIN_CALLBACK_READ_TIMEOUT_MILLIS
                val input = socket.getInputStream()
                val line = StringBuilder()
                while (line.length < MAX_LOGIN_REQUEST_LINE_LENGTH) {
                    val byte = input.read()
                    if (byte == -1 || byte == '\n'.code) break
                    line.append(byte.toChar())
                }
                val request = line.toString().trim().split(' ')
                val path = request.getOrNull(1)
                val valid = request.firstOrNull() == "GET" && path != null && path.startsWith("/authorize?") &&
                    login.accept("http://127.0.0.1:${server.localPort}$path", System.currentTimeMillis())
                val body = if (valid) "Login callback received. You may return to Aharou."
                    else "Invalid or expired login callback."
                val status = if (valid) "200 OK" else "400 Bad Request"
                socket.getOutputStream()
                    .write(("HTTP/1.1 $status\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length:" +
                        " ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body").toByteArray())
            }
        } catch (_: SocketTimeoutException) { }
    }
}
