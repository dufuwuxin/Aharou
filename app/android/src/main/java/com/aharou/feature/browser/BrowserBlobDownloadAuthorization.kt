package com.aharou.feature.browser

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class BrowserBlobDownloadAuthorization {
    private val pending = ConcurrentHashMap.newKeySet<String>()

    fun issue(): String {
        val token = UUID.randomUUID().toString()
        pending.add(token)
        return token
    }

    fun consume(token: String): Boolean = pending.remove(token)

    fun clear() {
        pending.clear()
    }
}
