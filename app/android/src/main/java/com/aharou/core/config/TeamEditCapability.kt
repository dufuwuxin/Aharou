package com.aharou.core.config

import java.security.MessageDigest
import java.security.SecureRandom
import java.net.URLDecoder
import java.net.URLEncoder
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val BYTE_MASK = 255
private const val MINUTES_PER_HOUR = 60
private const val SECONDS_PER_MINUTE = 60
private const val MILLIS_PER_SECOND = 1000

/** In-process capability, deliberately absent from config schemas and default model prompts. */
object TeamEditCapability {
    private data class Grant(val token: String, val workspace: String, val expires: Long)
    private var grant: Grant? = null
    private val expiryScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default
    )
    private var expiry: kotlinx.coroutines.Job? = null
    private val _address = MutableStateFlow<String?>(null)
    val address = _address.asStateFlow()
    private val fields = Regex(
        (
        "(?:teams\\.(?:global|project):[0-9a-f]+\\.(?:routes|nodes)|" +
        "team\\.stages\\.(?:global|project):[0-9a-f]+:[0-9]" +
        "+\\.(?:communication|message_limit|communication_guide|" +
        "condition))"
    ))
    const val PREFIX = "aharou-team://"

    @Synchronized fun issue(workspace: String): String {
        require(workspace.isNotBlank()) { "A workspace is required" }
        val token = ByteArray(size = 32).also {
            SecureRandom().nextBytes(it)
        }.joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }
        grant = Grant(token, workspace,
            System.currentTimeMillis() + MINUTES_PER_HOUR * SECONDS_PER_MINUTE * MILLIS_PER_SECOND)
        expiry?.cancel()
        expiry = expiryScope.launchExpiry(token)
        return "$PREFIX$token/".also { _address.value = it }
    }

    private fun kotlinx.coroutines.CoroutineScope.launchExpiry(token: String) = launch {
        kotlinx.coroutines.delay(timeMillis = 60 * 60 * 1000L)
        synchronized(this@TeamEditCapability) { if (grant?.token == token) { grant = null; _address.value = null } }
    }

    @Synchronized fun revoke() { expiry?.cancel(); expiry = null; grant = null; _address.value = null }
    fun allowed(
        path: String
    ) = fields.matches(path) || path == "roles" || Regex("roles\\.(?:global|project):[0-9a-f]+\\.form").matches(path)
    fun fingerprint(json: String): String = MessageDigest.getInstance("SHA-256").digest(json.toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }
    fun childAddress(base: String, path: String): String = base + URLEncoder.encode(path, "UTF-8")

    @Synchronized fun <T> use(address: String, workspace: String?, action: (String) -> T): T {
        val current = grant ?: error("Team capability is disabled or revoked")
        if (current.expires <= System.currentTimeMillis()) { grant = null; _address.value =
            null; error("Team capability expired; enable again") }
        check(workspace == current.workspace) { "Team capability belongs to another workspace" }
        require(address.startsWith(PREFIX))
        val rest = address.removePrefix(PREFIX)
        val token = rest.substringBefore('/')
        check(MessageDigest.isEqual(current.token.toByteArray(), token.toByteArray())) { "Invalid team capability" }
        val path = URLDecoder.decode(rest.substringAfter('/', ""), "UTF-8")
        check(path.isEmpty() || allowed(path)) {
            "Team capability only allows team controls and scoped role definitions"
        }
        return action(path)
    }
}
