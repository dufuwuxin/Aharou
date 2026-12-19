package com.aharou.feature.agent.domain.provider

import com.aharou.feature.agent.domain.model.AgentMessage
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest

/** Identity of a leaf request, never its credentials or the routing provider's model. */
internal fun privateStateOrigin(providerId: String, endpoint: String, model: String, protocol: String): String? {
    if (providerId.isBlank() || model.isBlank()) return null
    val receiver = runCatching {
        val uri = URI(endpoint)
        require(uri.isAbsolute && uri.host != null)
        val query = uri.rawQuery?.split('&')?.filterNot { parameter ->
            val name = URLDecoder.decode(parameter.substringBefore('='), "UTF-8")
                .lowercase().replace("-", "").replace("_", "")
            if (name == "alt" && parameter.substringAfter('=', "") == "sse") return@filterNot true
            name in setOf(
                "key", "apikey", "xapikey", "xgoogapikey", "accesskey", "token", "authtoken", "accesstoken",
                "auth", "authorization", "password", "passwd", "secret", "apisecret", "clientsecret",
                "credential", "credentials", "sig", "signature"
            )
        }?.joinToString("&")?.ifEmpty { null }
        val path = if (protocol == "gemini.generateContent") {
            uri.rawPath.replace(":streamGenerateContent", ":generateContent")
        } else uri.rawPath
        buildString {
            append(uri.scheme.lowercase()).append("://").append(uri.host.lowercase())
            if (uri.port != -1) append(':').append(uri.port)
            append(path)
            if (query != null) append('?').append(query)
        }
    }.getOrNull() ?: return null
    val input = listOf(providerId, receiver, model, protocol).joinToString("") { "${it.length}:$it" }
    return "pso:v1:" + MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/** Strip only the outgoing copy: old archives must retain their original signed state. */
internal fun List<AgentMessage>.forPrivateStateOrigin(origin: String?): List<AgentMessage> = map { message ->
    if (message is AgentMessage.AssistantMessage &&
        (origin == null || message.privateStateOrigin != origin)
    ) {
        message.copy(reasoning = "", signature = "", thinkingBlocksJson = "", privateStateOrigin = null)
    } else message
}
