package com.aharou.feature.settings.data.account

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
        if (expires <= now) {
            until.remove(Key(providerId, kind, accountId), expires)
            return false
        }
        return true
    }

    fun mark(providerId: String, kind: String, accountId: String, status: Int, now: Long = System.currentTimeMillis()) {
        val durationMs = when (status) {
            429 -> RATE_LIMIT_MS
            401, 402, 403 -> QUOTA_MS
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

    private companion object {
        const val RATE_LIMIT_MS = 60_000L
        const val QUOTA_MS = 10 * 60_000L
    }
}
