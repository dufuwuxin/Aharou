package com.aharou.feature.settings.data.account

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.net.HttpURLConnection.HTTP_BAD_GATEWAY
import java.net.HttpURLConnection.HTTP_BAD_REQUEST
import java.net.HttpURLConnection.HTTP_INTERNAL_ERROR
import java.util.Base64

private const val ACCOUNT_EXPIRY_MILLIS_PER_SECOND = 1_000L

enum class AccountProviderKind(val wireId: String) {
    TRAE("trae"), WORKBUDDY("workbuddy"), RACCOON("raccoon"),
    TRAE_GLOBAL(
        "trae-global"
    ), WORKBUDDY_GLOBAL(
        "workbuddy-global"
    ), LOOMY(
        "loomy"
    ), DUMATE(
        "dumate"
    ), DOUBAO(
        "doubao"
    ), DEEPSEEK(
        "deepseek"
    ), CODEARTS("codearts"), OUR_FREE_MODEL("our-free-model"), OFFICEACE("officeace");

    val isWebSession: Boolean get() = this == DUMATE || this == DOUBAO || this == DEEPSEEK || this == CODEARTS

    val isTrae: Boolean get() = this == TRAE || this == TRAE_GLOBAL
    val isWorkBuddy: Boolean get() = this == WORKBUDDY || this == WORKBUDDY_GLOBAL

    companion object {
        fun fromWireId(value: String): AccountProviderKind? = entries.firstOrNull { it.wireId == value }
    }
}

data class AccountProviderModel(
    val id: String,
    val name: String,
    val multiplier: String? = null,
    internal val function: String? = null,
    internal val configName: String? = null,
    internal val modelName: String? = null,
)

data class AccountSnapshot(val models: List<AccountProviderModel>, val balance: String?, val fetchedAt: Long,
    val balanceError: String? = null, val accountIssues: List<AccountPoolIssue> = emptyList())

class AccountProviderException(val errorCode: String, message: String, val httpStatus: Int = HTTP_BAD_GATEWAY,
    val retryAfterMs: Long? = null) : IOException(message)

internal fun accountHttpStatus(status: Int): Int =
    if (status in HTTP_BAD_REQUEST until HTTP_INTERNAL_ERROR) status else HTTP_BAD_GATEWAY

internal data class AccountEndpoints(
    val raccoon: String = "https://xiaohuanxiong.com",
    val workbuddy: String = "https://copilot.tencent.com",
    val workbuddyBilling: String = "https://www.codebuddy.cn",
    val trae: String = "https://trae-api-cn.mchost.guru",
    val traeAccount: String = "https://api.trae.cn",
    val workbuddyGlobal: String = "https://www.workbuddy.ai",
    val traeGlobal: String = "https://trae-api-sg.mchost.guru",
    val traeGlobalAccount: String = "https://api.trae.ai",
    val traeGlobalUsage: String = "https://ug-normal.trae.ai",
    val traeOAuth: String = "https://api.trae.com.cn",
    val loomy: String = "https://loomyad.xunfei.cn",
    val officeAce: String = "https://agentarts.cn-southwest-2.myhuaweicloud.com",
    val officeAceIam: String = "https://sts.cn-north-4.myhuaweicloud.com",
    val officeAceAuth: String = "https://auth.huaweicloud.com",
) {
    fun workbuddy(
        kind: AccountProviderKind
    ): String = if (kind == AccountProviderKind.WORKBUDDY_GLOBAL) workbuddyGlobal else workbuddy
    fun billing(
        kind: AccountProviderKind
    ): String = if (kind == AccountProviderKind.WORKBUDDY_GLOBAL) workbuddyGlobal else workbuddyBilling
    fun trae(kind: AccountProviderKind): String = if (kind == AccountProviderKind.TRAE_GLOBAL) traeGlobal else trae
    fun traeAccount(
        kind: AccountProviderKind
    ): String = if (kind == AccountProviderKind.TRAE_GLOBAL) traeGlobalAccount else traeAccount
    fun traeOAuth(
        kind: AccountProviderKind
    ): String = if (kind == AccountProviderKind.TRAE_GLOBAL) traeGlobalAccount else traeOAuth
    fun usage(
        kind: AccountProviderKind
    ): String = if (kind == AccountProviderKind.TRAE_GLOBAL) traeGlobalUsage else traeAccount
}

internal fun JsonObject.text(key: String): String? = get(key)?.takeIf {
    it.isJsonPrimitive
}?.asString?.takeIf { it.isNotBlank() }
internal fun JsonObject.rawText(
    key: String
): String? = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
internal fun JsonObject.obj(key: String): JsonObject? = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
internal fun JsonObject.array(key: String): JsonArray = get(key)?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()
internal fun JsonElement.objectOrNull(): JsonObject? = takeIf { isJsonObject }?.asJsonObject
internal fun embedded(value: JsonElement?): JsonObject? {
    if (value == null || value.isJsonNull) return null
    return if (value.isJsonObject) value.asJsonObject else if (value.isJsonPrimitive &&
        value.asJsonPrimitive.isString) {
        try { JsonParser.parseString(value.asString).objectOrNull() } catch (_: RuntimeException) { null }
    } else null
}
internal fun number(value: JsonElement?): String? {
    if (value == null || !value.isJsonPrimitive) return null
    return try {
        value.asString.toBigDecimal().takeIf {
            it.signum() >= 0
        }?.stripTrailingZeros()?.toPlainString()
    } catch (
        _: NumberFormatException
    ) { null }
}

internal object AccountProviderProtocol {
    const val WEBSITE_USER_AGENT =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    fun check(value: JsonObject) {
        val code = value.text("code") ?: value.obj("error")?.text("code")
        when (code) {
            "11140" -> throw AccountProviderException(
                "account_restricted",
                "Account restricted by the provider; signing in again will not remove the restriction",
                httpStatus = 403
            )
            "11128" -> throw AccountProviderException("channel_rejected", "Provider rejected this client channel",
                httpStatus = 403)
            "14018" -> throw AccountProviderException("quota_exhausted", "Provider account quota is exhausted",
                httpStatus = 402)
            "14003", "6004" -> throw AccountProviderException(
                "rate_limited",
                "Provider is rate limiting this account or model",
                httpStatus = 429
            )
            "12153" -> throw AccountProviderException(
                "login_required",
                "Provider login session is no longer valid",
                httpStatus = 401
            )
        }
        val error = value.get("error")
        if ((code != null && code !in setOf("0", "200", "000000")) || (error != null && !error.isJsonNull)) {
            // Do not include upstream messages: they may echo request credentials.
            val codeSuffix = code?.takeIf { it.matches(Regex("[0-9]{1,8}")) }
                ?.let { " (code $it)" }.orEmpty()
            throw AccountProviderException(
                "upstream_error",
                "Account provider rejected the request$codeSuffix"
            )
        }
        val responseError = value.obj("Response")?.obj("Error")
        if (responseError != null) throw AccountProviderException("upstream_error",
            "Account provider returned a service error")
    }

    fun models(kind: AccountProviderKind, payload: JsonObject): List<AccountProviderModel> {
        check(payload)
        if (kind.isTrae) return TraeAccountProtocol.models(payload)
        if (kind == AccountProviderKind.LOOMY) return LoomyAccountProtocol.models(payload)
        if (kind == AccountProviderKind.DOUBAO) return DoubaoAccountProtocol.models(payload)
        if (kind == AccountProviderKind.DUMATE) return DumateAccountProtocol.models(payload)
        if (kind == AccountProviderKind.CODEARTS) return CodeArtsAccountProtocol.models(payload)
        if (kind == AccountProviderKind.OUR_FREE_MODEL) return OurFreeModelProtocol.models(payload)
        val data = payload.obj("data") ?: payload
        val rows = when (kind) {
            AccountProviderKind.RACCOON -> data.array("categories").flatMap { category ->
                val group = category.objectOrNull() ?: return@flatMap emptyList()
                if (group.text("type") != null && group.text("type") !=
                    "chat") emptyList() else group.array("models").toList()
            }
            AccountProviderKind.WORKBUDDY, AccountProviderKind.WORKBUDDY_GLOBAL -> {
                val agents = data.array("agents").toList().ifEmpty {
                    data.obj("agent")?.array("agents")?.toList().orEmpty()
                }
                val cli = agents.mapNotNull { it.objectOrNull() }.firstOrNull { it.text("name") == "cli" }
                val allowed = cli?.array("models")?.mapNotNull {
                    it.takeIf { value -> value.isJsonPrimitive && value.asJsonPrimitive.isString }?.asString
                }?.toSet()
                data.array("models").filter { allowed == null || it.objectOrNull()?.text("id") in allowed }
            }
            else -> emptyList()
        }
        return rows.mapNotNull { element ->
            val entry = element.objectOrNull() ?: return@mapNotNull null
            if (entry.get("visible")?.toString() == "false" || entry.get("enabled")?.toString() == "false" ||
                entry.get("disabled")?.toString() == "true") return@mapNotNull null
            val id = if (kind == AccountProviderKind.RACCOON) entry.text("name") ?:
                entry.text("model_name") else entry.text("id") ?: entry.text("modelId")
            if (id.isNullOrBlank()) return@mapNotNull null
            val multiplier = when (kind) {
                AccountProviderKind.RACCOON -> number(entry.get("billing_effective_multiplier")) ?:
                    number(entry.get("billing_multiplier"))
                else -> number(entry.get("creditMultiplier")) ?:
                    entry.text("credits")?.let { Regex("^x([0-9]+(?:\\.[0-9]+)?)(?: credits)?$").matchEntire(it)
                    ?.groupValues?.get(1)?.toBigDecimal()?.stripTrailingZeros()?.toPlainString() }
            }
            AccountProviderModel(
                id,
                entry.text("display_name") ?: entry.text("displayName") ?: entry.text("name") ?: id,
                multiplier
            )
        }.distinctBy { it.id }
    }

    fun balance(kind: AccountProviderKind, payload: JsonObject): String? {
        check(payload)
        val data = payload.obj("data") ?: payload
        return when (kind) {
            AccountProviderKind.RACCOON -> (number(data.get("total_chargeable_points")) ?:
                number(data.get("available_points")))?.let { "$it points" }
            AccountProviderKind.DUMATE, AccountProviderKind.DOUBAO, AccountProviderKind.DEEPSEEK, AccountProviderKind
                .CODEARTS, AccountProviderKind.OUR_FREE_MODEL, AccountProviderKind.OFFICEACE -> null
            AccountProviderKind.LOOMY -> LoomyAccountProtocol.balance(payload)
            AccountProviderKind.TRAE, AccountProviderKind.TRAE_GLOBAL -> {
                TraeAccountProtocol.balance(payload)?.let { return it }
                val summary = data.obj("usage_summary") ?: return null
                val total = number(summary.get("total_amount"))?.toBigDecimal() ?: return null
                val consumed = number(summary.get("consumed_amount"))?.toBigDecimal() ?: return null
                "${total.subtract(consumed).stripTrailingZeros().toPlainString()} credits (official summary)"
            }
            AccountProviderKind.WORKBUDDY, AccountProviderKind.WORKBUDDY_GLOBAL -> {
                val resourceData = data.obj("Response")?.obj("Data") ?: data
                if (!resourceData.has("Accounts")) return null
                val resources = resourceData.array("Accounts").toList()
                if (resources.isEmpty()) return null
                var total = java.math.BigDecimal.ZERO
                var remaining = java.math.BigDecimal.ZERO
                for (element in resources) {
                    val resource = element.objectOrNull() ?: return null
                    val size = (number(resource.get("CycleCapacitySizePrecise")) ?:
                        number(resource.get("CycleCapacitySize")))?.toBigDecimal() ?: return null
                    val left = (number(resource.get("CycleCapacityRemainPrecise")) ?:
                        number(resource.get("CycleCapacityRemain")))?.toBigDecimal() ?: return null
                    total += size
                    remaining += left.min(size)
                }
                "${remaining.stripTrailingZeros().toPlainString()} / ${total.stripTrailingZeros().toPlainString()}" +
                    " cycle credits"
            }
        }
    }

    fun expiry(token: String): Long? = try {
        val part = token.split('.').getOrNull(1)
        if (part == null) null else JsonParser.parseString(String(Base64.getUrlDecoder().decode(part),
            Charsets.UTF_8)).asJsonObject.text("exp")?.toLongOrNull()?.let {
                Math.multiplyExact(it, ACCOUNT_EXPIRY_MILLIS_PER_SECOND)
            }
    } catch (_: RuntimeException) { null }
}

internal class AccountCredential(
    val kind: AccountProviderKind,
    val accessToken: String,
    val refreshToken: String?,
    val expiresAt: Long?,
    val deviceId: String,
    val userId: String?,
    val domain: String? = null,
    val enterpriseId: String? = null,
    internal val webCookie: String? = null,
    internal val officeAceState: JsonObject? = null,
) {
    fun json(): JsonObject = JsonObject().apply {
        addProperty("kind", kind.wireId)
        addProperty("accessToken", accessToken)
        addProperty("refreshToken", refreshToken)
        addProperty("expiresAt", expiresAt)
        addProperty("deviceId", deviceId)
        addProperty("userId", userId)
        addProperty("domain", domain)
        addProperty("enterpriseId", enterpriseId)
        if (kind.isWebSession) addProperty("webCookie", webCookie)
        if (kind == AccountProviderKind.OFFICEACE) add("officeAceState", officeAceState?.deepCopy())
    }

    override fun toString(): String = "AccountCredential(${kind.wireId}, redacted)"
}
