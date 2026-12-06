package com.aharou.feature.settings.data.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountCooldownTest {

    private data class Slot(val accountId: String)

    @Test
    fun `failed account is deferred to the end but never dropped`() {
        val cooldown = AccountCooldown()
        cooldown.mark("provider", "kind", "bad", 429, now = 1_000L)

        val ordered = cooldown.deferCooling(
            "provider", "kind", listOf(Slot("first"), Slot("bad"), Slot("last")),
            { it.accountId }, now = 1_001L,
        )

        assertEquals(listOf("first", "last", "bad"), ordered.map { it.accountId })
    }

    @Test
    fun `cooldown expires and clears itself on read`() {
        val cooldown = AccountCooldown()
        cooldown.mark("provider", "kind", "bad", 401, now = 1_000L)
        assertTrue(cooldown.cooling("provider", "kind", "bad", now = 1_001L))
        // 配额类冷却 10 分钟，到期后恢复原顺序。
        assertFalse(cooldown.cooling("provider", "kind", "bad", now = 1_000L + 10 * 60_000L + 1))
        val ordered = cooldown.deferCooling(
            "provider", "kind", listOf(Slot("bad"), Slot("other")),
            { it.accountId }, now = 1_000L + 10 * 60_000L + 1,
        )
        assertEquals(listOf("bad", "other"), ordered.map { it.accountId })
    }

    @Test
    fun `all cooling accounts keep original order`() {
        val cooldown = AccountCooldown()
        cooldown.mark("provider", "kind", "a", 429, now = 0L)
        cooldown.mark("provider", "kind", "b", 402, now = 0L)

        val ordered = cooldown.deferCooling(
            "provider", "kind", listOf(Slot("a"), Slot("b")),
            { it.accountId }, now = 1L,
        )
        assertEquals(listOf("a", "b"), ordered.map { it.accountId })
    }

    @Test
    fun `states are isolated by provider kind and account`() {
        val cooldown = AccountCooldown()
        cooldown.mark("provider", "kind", "bad", 429, now = 1_000L)

        assertTrue(cooldown.cooling("provider", "kind", "bad", now = 1_001L))
        assertFalse(cooldown.cooling("other", "kind", "bad", now = 1_001L))
        assertFalse(cooldown.cooling("provider", "other", "bad", now = 1_001L))
        assertFalse(cooldown.cooling("provider", "kind", "good", now = 1_001L))
    }

    @Test
    fun `success clears cooldown for that account only`() {
        val cooldown = AccountCooldown()
        cooldown.mark("provider", "kind", "a", 429, now = 0L)
        cooldown.mark("provider", "kind", "b", 429, now = 0L)

        cooldown.clear("provider", "kind", "a")

        assertFalse(cooldown.cooling("provider", "kind", "a", now = 1L))
        assertTrue(cooldown.cooling("provider", "kind", "b", now = 1L))
    }
}
