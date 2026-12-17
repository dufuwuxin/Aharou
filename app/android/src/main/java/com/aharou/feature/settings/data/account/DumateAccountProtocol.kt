package com.aharou.feature.settings.data.account

import com.google.gson.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.time.Instant

/** Website cookies and gateway tickets are intentionally separate credentials. */
internal object DumateAccountProtocol {
    private const val HTTPS_DEFAULT_PORT = 443
    private const val MAX_COOKIE_LENGTH = 32_768
    private const val MIN_COOKIE_CHAR_CODE = 32
    private const val MAX_ASCII_CHAR_CODE = 126
    private const val MAX_GATEWAY_TOKEN_LENGTH = 32_768
    private const val MIN_TOKEN_CHAR_CODE = 33
    const val WEB = "https://dumate.baidu.com"
    const val LOGIN = "$WEB/app"
    const val GATEWAY = "https://dumate-svc.baidu.com/gateway/apis/v1"
    const val BALANCE_UNSUPPORTED = "balance_unsupported"

    fun isWebOrigin(value: String): Boolean {
        val url = value.toHttpUrlOrNull() ?: return false
        return url.scheme == "https" && url.host == "dumate.baidu.com" && url.port == HTTPS_DEFAULT_PORT &&
            url.username.isEmpty() && url.password.isEmpty() &&
            try { java.net.URI(value).rawUserInfo == null } catch (_: java.net.URISyntaxException) { false }
    }

    fun requireGateway(value: String) {
        val url = value.toHttpUrlOrNull()
        val hasUserInfo = try { java.net.URI(value).rawUserInfo != null } catch (
            _: java.net.URISyntaxException
        ) { true }
        if (hasUserInfo || url == null || url.scheme != "https" || url.host != "dumate-svc.baidu.com" || url.port !=
            HTTPS_DEFAULT_PORT ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null ||
            url.encodedPath !in setOf("/gateway/apis/v1/models", "/gateway/apis/v1/chat/completions")) {
            throw AccountProviderException("invalid_gateway", "Unexpected Dumate gateway", httpStatus = 400)
        }
    }

    fun requireCookie(cookie: String): String {
        if (cookie.isBlank() || cookie.length > MAX_COOKIE_LENGTH || cookie.any { it.code !in MIN_COOKIE_CHAR_CODE..
            MAX_ASCII_CHAR_CODE } || !cookie.contains('=')) {
            throw AccountProviderException("invalid_credentials", "Invalid Dumate website session", httpStatus = 400)
        }
        return cookie
    }

    fun models(payload: JsonObject): List<AccountProviderModel> {
        AccountProviderProtocol.check(payload)
        return payload.array("data").mapNotNull { row ->
            val value = row.objectOrNull() ?: return@mapNotNull null
            val id = value.text("id") ?: return@mapNotNull null
            AccountProviderModel(id, value.text("name") ?: id)
        }.distinctBy { it.id }
    }

    fun restore(value: JsonObject): AccountCredential {
        val origin = value.text("domain") ?: "https://www.dumate.cn"
        if (origin !in setOf(WEB, "https://www.dumate.cn")) throw AccountProviderException("account_mismatch",
            "Unexpected Dumate credential origin", httpStatus = 400)
        if (value.text("kind") != AccountProviderKind.DUMATE.wireId) {
            throw AccountProviderException("account_mismatch", "Dumate credentials require their provider kind",
                httpStatus = 400)
        }
        val cookie = requireCookie(value.text("webCookie") ?: throw AccountProviderException("login_required",
            "Sign in to Dumate again", httpStatus = 401))
        val token = value.text("accessToken")?.takeIf { it.length <= MAX_GATEWAY_TOKEN_LENGTH &&
            it.all { char -> char.code in MIN_TOKEN_CHAR_CODE..MAX_ASCII_CHAR_CODE } }
            ?: throw AccountProviderException("invalid_credentials", "Invalid Dumate gateway ticket", httpStatus = 400)
        val expiry = value.text("expiresAt")?.toLongOrNull()
            ?: throw AccountProviderException("invalid_credentials", "Dumate ticket expiry is missing",
                httpStatus = 400)
        val uid = value.text("userId") ?: throw AccountProviderException("invalid_credentials",
            "Dumate account identity is missing", httpStatus = 400)
        return AccountCredential(
            AccountProviderKind.DUMATE,
            token,
            null,
            expiry,
            value.text("deviceId").orEmpty(),
            uid,
            domain = origin,
            webCookie = cookie
        )
    }

    fun exchange(manager: AccountProviderManager, cookie: String, deviceId: String,
        previousUserId: String? = null): AccountCredential {
        val webHeaders = mapOf("Cookie" to requireCookie(cookie), "Referer" to "$WEB/", "Origin" to WEB,
            "User-Agent" to AccountProviderProtocol.WEBSITE_USER_AGENT)
        val ticket = manager.readJson(manager.request("$WEB/api/dumate/app/token/get",
            headers = webHeaders)).obj("result")
            ?: throw AccountProviderException("invalid_credentials", "Dumate did not return a gateway ticket",
                httpStatus = 401)
        val token = ticket.text("token")?.takeIf { it.length <= MAX_GATEWAY_TOKEN_LENGTH &&
            it.all { char -> char.code in MIN_TOKEN_CHAR_CODE..MAX_ASCII_CHAR_CODE } }
            ?: throw AccountProviderException("invalid_credentials", "Invalid Dumate gateway ticket", httpStatus = 401)
        val expiry = try { Instant.parse(ticket.text("expired_at")).toEpochMilli() } catch (
            _: RuntimeException
        ) { null }
        if (expiry == null || expiry <= System.currentTimeMillis()) {
            throw AccountProviderException("invalid_credentials", "Dumate ticket has no valid expiry", httpStatus = 401)
        }
        val account = manager.readJson(manager.request("$WEB/api/dumate/user/info", headers = webHeaders))
        val user = account.obj("result") ?: throw AccountProviderException("invalid_credentials",
            "Dumate account identity is missing", httpStatus = 401)
        val uid = user.text("bceUserId")?.takeIf { it.isNotBlank() }
            ?: throw AccountProviderException("invalid_credentials", "Dumate account identity is missing",
                httpStatus = 401)
        if (previousUserId != null && uid != previousUserId) throw AccountProviderException("account_mismatch",
            "Dumate website account changed; sign in again", httpStatus = 401)
        return AccountCredential(
            AccountProviderKind.DUMATE,
            token,
            null,
            expiry,
            deviceId,
            uid,
            domain = WEB,
            webCookie = cookie
        )
    }

    fun validateDirectory(manager: AccountProviderManager, credential: AccountCredential) {
        val payload = manager.readJson(manager.request("$GATEWAY/models", headers = manager.headers(credential)))
        if (models(payload).isEmpty()) throw AccountProviderException("empty_catalog",
            "Dumate returned no usable gateway models")
    }
}
