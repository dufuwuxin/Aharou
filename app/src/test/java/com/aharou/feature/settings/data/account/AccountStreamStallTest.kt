package com.aharou.feature.settings.data.account

import com.google.gson.JsonObject
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AccountStreamStallTest {
    private class Vault : AccountCredentialVault {
        override fun read(id: String): String? = null
        override fun write(id: String, value: String?) = Unit
    }

    private fun client() = OkHttpClient.Builder()
        .connectionSpecs(listOf(ConnectionSpec.CLEARTEXT))
        .callTimeout(1, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private fun manager(client: OkHttpClient = client()) = AccountProviderManager(Vault(), client)

    @Test(timeout = 10_000)
    fun `streaming read timeout stays delegated to the application watchdog`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ok").setHeadersDelay(1500, TimeUnit.MILLISECONDS))
            manager().request(server.url("/").toString(), streaming = true).use { response ->
                assertEquals(0L, response.body!!.source().timeout().timeoutNanos())
                assertEquals("ok", response.body!!.string())
            }
        }
    }

    @Test(timeout = 10_000)
    fun `progressing stream can exceed the base call timeout`() {
        MockWebServer().use { server ->
            val content = "123456789"
            server.enqueue(MockResponse().setBody(content).throttleBody(1, 250, TimeUnit.MILLISECONDS))
            val started = System.nanoTime()
            manager().request(server.url("/").toString(), streaming = true).use { response ->
                assertEquals(content, response.body!!.string())
            }
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) >= 1_000)
        }
    }

    @Test(timeout = 10_000)
    fun `stream flag in JSON also preserves application level timeout control`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ok"))
            val body = JsonObject().apply { addProperty("stream", true) }
            manager().request(server.url("/").toString(), method = "POST", body = body).use { response ->
                assertEquals(0L, response.body!!.source().timeout().timeoutNanos())
                assertEquals("ok", response.body!!.string())
            }
        }
    }

    @Test(timeout = 10_000)
    fun `non streaming request retains its existing read timeout`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ok").setBodyDelay(2, TimeUnit.SECONDS))
            val transport = client().newBuilder()
                .callTimeout(0, TimeUnit.SECONDS)
                .readTimeout(500, TimeUnit.MILLISECONDS)
                .build()
            manager(transport).request(server.url("/").toString()).use { response ->
                assertThrows(SocketTimeoutException::class.java) { response.body!!.string() }
            }
        }
    }

    @Test(timeout = 10_000)
    fun `parent cancellation interrupts a blocked read despite unlimited socket timeout`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ab").throttleBody(1, 4, TimeUnit.SECONDS))
            val transport = client()
            val parent = transport.newCall(Request.Builder().url(server.url("/parent")).build())
            val manager = manager(transport)
            val scheduler = Executors.newSingleThreadScheduledExecutor()
            try {
                manager.withParentCall(parent) {
                    manager.request(server.url("/").toString(), streaming = true)
                }.use { response ->
                    val source = response.body!!.source()
                    assertEquals('a'.code.toByte(), source.readByte())
                    scheduler.schedule({ parent.cancel() }, 200, TimeUnit.MILLISECONDS)
                    val started = System.nanoTime()
                    val error = assertThrows(IOException::class.java) { source.readByte() }
                    assertTrue(error !is SocketTimeoutException)
                    assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2_000)
                }
            } finally {
                parent.cancel()
                scheduler.shutdownNow()
            }
        }
    }
}
