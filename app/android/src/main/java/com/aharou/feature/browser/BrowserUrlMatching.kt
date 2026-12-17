package com.aharou.feature.browser

internal fun normalizeUrlForMatch(raw: String): String {
    if (raw.isEmpty()) return ""
    return try {
        val uri = android.net.Uri.parse(raw)
        val scheme = uri.scheme?.lowercase() ?: ""
        val host = uri.host?.lowercase() ?: ""
        val path = (uri.path ?: "").trimEnd('/')
        "$scheme://$host$path"
    } catch (_: Exception) {
        raw.trimEnd('/')
    }
}
