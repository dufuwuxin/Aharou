package com.aharou.feature.settings.data.account

import okhttp3.ConnectionSpec
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

class AccountRetryAfterTest {
    private fun headers(value: String) = Headers.Builder().add("Retry-After", value).build()

    @Test
    fun `delta seconds are converted to milliseconds`() {
        assertEquals(180_000L, AccountCooldown.retryAfterMillis(headers("180"), now = 1_000L))
        assertEquals(0L, AccountCooldown.retryAfterMillis(headers("0"), now = 1_000L))
    }

    @Test
    fun `HTTP date is relative to the current time`() {
        val time = headers("Wed, 21 Oct 2015 07:28:00 GMT")
        assertEquals(120_000L, AccountCooldown.retryAfterMillis(time, now = 1_445_412_360_000L))
        assertEquals(0L, AccountCooldown.retryAfterMillis(time, now = 1_445_412_600_000L))
    }

    @Test
    fun `missing malformed and overflowing values do not invent a wait time`() {
        assertNull(AccountCooldown.retryAfterMillis(Headers.Builder().build()))
        for (value in listOf(
            "",
            "nonsense",
            "-1",
            "+1",
            "1.5",
            Long.MAX_VALUE.toString(),
            "999999999999999999999999"
        )) {
            assertNull(value, AccountCooldown.retryAfterMillis(headers(value), now = 1_000L))
        }
    }

    @Test
    fun `server delay can exceed the fixed fallback`() {
        val cooldown = AccountCooldown()
        cooldown.mark("p", "k", "a", 429, now = 1_000L, retryAfterMs = 180_000L)
        assertTrue(cooldown.cooling("p", "k", "a", now = 61_001L))
        assertFalse(cooldown.cooling("p", "k", "a", now = 181_000L))
    }

    @Test
    fun `server delay can be shorter than the fallback`() {
        val cooldown = AccountCooldown()
        cooldown.mark("p", "k", "a", 429, now = 1_000L, retryAfterMs = 2_000L)
        assertTrue(cooldown.cooling("p", "k", "a", now = 2_999L))
        assertFalse(cooldown.cooling("p", "k", "a", now = 3_000L))
    }

    @Test
    fun `zero server delay does not add an artificial cooldown`() {
        val cooldown = AccountCooldown()
        cooldown.mark("p", "k", "a", 429, now = 1_000L, retryAfterMs = 0L)
        assertFalse(cooldown.cooling("p", "k", "a", now = 1_000L))
    }

    @Test
    fun `invalid or overflowing duration retains the fixed fallback`() {
        for (duration in listOf(null, -1L, Long.MAX_VALUE)) {
            val cooldown = AccountCooldown()
            cooldown.mark("p", "k", "a", 429, now = 1_000L, retryAfterMs = duration)
            assertTrue(cooldown.cooling("p", "k", "a", now = 60_999L))
            assertFalse(cooldown.cooling("p", "k", "a", now = 61_000L))
        }
    }

    @Test
    fun `largest accepted seconds value is still converted`() {
        val maxSeconds = Long.MAX_VALUE / 1_000L
        assertEquals(maxSeconds * 1_000L, AccountCooldown.retryAfterMillis(headers(maxSeconds.toString()), now = 0L))
        assertNull(AccountCooldown.retryAfterMillis(headers((maxSeconds + 1).toString()), now = 0L))
    }

    @Test
    fun `non positive and overflowing delays keep an active long cooldown`() {
        for (duration in listOf(0L, -1L, Long.MAX_VALUE)) {
            val cooldown = AccountCooldown()
            cooldown.mark("p", "k", "a", 429, now = 1_000L, retryAfterMs = 180_000L)
            cooldown.mark("p", "k", "a", 429, now = 2_000L, retryAfterMs = duration)
            assertTrue("duration=$duration", cooldown.cooling("p", "k", "a", now = 180_999L))
            assertFalse("duration=$duration", cooldown.cooling("p", "k", "a", now = 181_000L))
        }
    }

    @Test
    fun `later failures do not shorten a longer active cooldown`() {
        val cooldown = AccountCooldown()
        cooldown.mark("p", "k", "a", 429, now = 1_000L, retryAfterMs = 180_000L)
        cooldown.mark("p", "k", "a", 429, now = 2_000L, retryAfterMs = 1_000L)
        assertTrue(cooldown.cooling("p", "k", "a", now = 180_999L))
        assertFalse(cooldown.cooling("p", "k", "a", now = 181_000L))
    }

    @Test
    fun `rate limit hints do not change authentication or quota cooldowns`() {
        val cooldown = AccountCooldown()
        for (status in listOf(401, 402, 403)) {
            cooldown.mark("p", "k", status.toString(), status, now = 1_000L, retryAfterMs = 1L)
            assertTrue(cooldown.cooling("p", "k", status.toString(), now = 600_999L))
            assertFalse(cooldown.cooling("p", "k", status.toString(), now = 601_000L))
        }
    }

    private class Vault : AccountCredentialVault {
        private val values = ConcurrentHashMap<String, String>()
        override fun read(id: String): String? = values[id]
        override fun write(id: String, value: String?) {
            if (value == null) values.remove(id) else values[id] = value
        }
    }

    @Test(timeout = 10_000)
    fun `HTTP retry header reaches the actual account cooldown`() {
        MockWebServer().use { server ->
            val transport = OkHttpClient.Builder()
                .connectionSpecs(listOf(ConnectionSpec.CLEARTEXT))
                .retryOnConnectionFailure(false)
                .build()
            val manager = AccountProviderManager(Vault(), transport,
                AccountEndpoints(raccoon = server.url("/").toString().trimEnd('/')))
            manager.importCredentials("id", AccountProviderKind.RACCOON,
                """{"accessToken":"fixture-access","refreshToken":"fixture-refresh"}""")
            val accountId = manager.accounts("id", AccountProviderKind.RACCOON).single().accountId
            val cooldown = AccountCooldown()
            val client = transport.newBuilder().addInterceptor(AccountGatewayInterceptor(manager, cooldown)).build()
            server.enqueue(
                MockResponse().setBody(
                    """{"data":{"categories":[{"type":"chat","models":[{"name":"m"}]}]}}"""
                )
            )
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "180").setBody("limited"))
            val request = Request.Builder().url(
                manager.baseUrl(AccountProviderKind.RACCOON, "id") + "/chat/completions"
            )
                .post("""{"model":"m","stream":true,"messages":[]}""".toRequestBody()).build()

            client.newCall(request).execute().use { assertEquals(429, it.code) }
            val now = System.currentTimeMillis()
            assertTrue(cooldown.cooling("id", AccountProviderKind.RACCOON.wireId, accountId, now = now + 61_000L))
            assertFalse(cooldown.cooling("id", AccountProviderKind.RACCOON.wireId, accountId, now = now + 181_000L))
            assertEquals(2, server.requestCount)
        }
    }
}
