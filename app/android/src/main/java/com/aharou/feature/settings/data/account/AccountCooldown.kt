package com.aharou.feature.settings.data.account

import okhttp3.Headers
import java.util.concurrent.ConcurrentHashMap

/**
 * 账号级冷却状态：某账号返回配额/限流错误后，短时间内排到接力队列末尾。
 *
 * 只在进程内保存，不落盘、不跨进程共享；失败是排序提示而非拒收，
 * 全部账号都在冷却时仍按原顺序尝试（对齐 Magpie 的 fail-open）。
 */
internal class AccountCooldown {

    private data class Key(val providerId: String, val kind: String, val accountId: String)

    private val until = ConcurrentHashMap<Key, Long>()

    fun cooling(providerId: String, kind: String, accountId: String, now: Long = System.currentTimeMillis()): Boolean {
        val expires = until[Key(providerId, kind, accountId)] ?: return false
        return if (expires <= now) {
            until.remove(Key(providerId, kind, accountId), expires)
            false
        } else true
    }

    fun mark(providerId: String, kind: String, accountId: String, status: Int, now: Long = System.currentTimeMillis(),
        retryAfterMs: Long? = null) {
        val durationMs = when (status) {
            HTTP_TOO_MANY_REQUESTS -> retryAfterMs?.takeIf { it >= 0L && it <= Long.MAX_VALUE - now } ?: RATE_LIMIT_MS
            HTTP_UNAUTHORIZED, HTTP_PAYMENT_REQUIRED, HTTP_FORBIDDEN -> QUOTA_MS
            else -> return
        }
        val key = Key(providerId, kind, accountId)
        while (true) {
            val previous = until[key]
            if (previous != null && previous > now + durationMs) return
            if (previous == null) {
                if (until.putIfAbsent(key, now + durationMs) == null) return
            } else if (until.replace(key, previous, now + durationMs)) {
                return
            }
        }
    }

    fun clear(providerId: String, kind: String, accountId: String) {
        until.remove(Key(providerId, kind, accountId))
    }

    /** 稳定排序：冷却账号移到末尾，其余保持原有顺序。 */
    fun <T> deferCooling(
        providerId: String,
        kind: String,
        slots: List<T>,
        accountId: (T) -> String,
        now: Long = System.currentTimeMillis(),
    ): List<T> {
        if (slots.size < 2) return slots
        val (ready, cooling) = slots.partition { !cooling(providerId, kind, accountId(it), now) }
        return if (cooling.isEmpty()) slots else ready + cooling
    }

    companion object {
        private const val RATE_LIMIT_MS = 60_000L
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_PAYMENT_REQUIRED = 402
        private const val HTTP_FORBIDDEN = 403
        private const val MILLISECONDS_PER_SECOND = 1_000L
        private const val QUOTA_MS = 10 * 60_000L

        fun retryAfterMillis(headers: Headers, now: Long = System.currentTimeMillis()): Long? {
            val value = headers["Retry-After"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (value.all { it in '0'..'9' }) {
                val seconds = value.toLongOrNull()?.takeIf {
                    it <= Long.MAX_VALUE / MILLISECONDS_PER_SECOND
                } ?: return null
                return seconds * MILLISECONDS_PER_SECOND
            }
            val date = headers.getDate("Retry-After") ?: return null
            return (date.time - now).coerceAtLeast(0L)
        }
    }
}
