package com.aharou.feature.settings.data.account

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import okio.buffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AccountGatewayInterceptorTest {
    private class StreamFixture {
        val cooldown = AccountCooldown()
        val chats = mutableListOf<String>()
        var businessCode: String? = null
        var readFailure: java.io.IOException? = null
        var closed = false
        private val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val chat = request.url.encodedPath.endsWith("/chat/completions")
            val slot = if (request.header("Authorization") == "Bearer fixture-first") "first" else "second"
            val wire = if (!chat) {
                """{"data":{"categories":[{"type":"chat","models":[{"name":"m"}]}]}}"""
            } else {
                chats.add(slot)
                if (slot == "first" && businessCode != null) "data: {\"code\":\"$businessCode\"}\n\n"
                else "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\ndata: [DONE]\n\n"
            }
            val body = object : okhttp3.ResponseBody() {
                private val buffered = object : okio.Source {
                    private val remaining = okio.Buffer().writeUtf8(wire)
                    override fun read(sink: okio.Buffer, byteCount: Long): Long {
                        if (chat) readFailure?.let { throw it }
                        return remaining.read(sink, byteCount)
                    }
                    override fun timeout() = okio.Timeout.NONE
                    override fun close() { if (chat) closed = true }
                }.buffer()
                override fun contentType() = (if (chat) "text/event-stream" else "application/json").toMediaType()
                override fun contentLength() = -1L
                override fun source() = buffered
            }
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("OK").body(body).build()
        }.connectionSpecs(listOf(okhttp3.ConnectionSpec.CLEARTEXT)).build()
        val manager = AccountProviderManager(Vault(), transport, AccountEndpoints(raccoon = "https://fixture.invalid"))
        val client = OkHttpClient.Builder().connectionSpecs(
            listOf(okhttp3.ConnectionSpec.CLEARTEXT)
        ).addInterceptor(AccountGatewayInterceptor(manager, cooldown)).build()
        init {
            manager.importCredentials("id", AccountProviderKind.RACCOON,
                (
                    """{"kind":"raccoon","poolVersion":2,""" +
                    """"accounts":[{"kind":"raccoon","accountId":"first",""" +
                    """"accessToken":"fixture-first"},{"kind":"raccoon",""" +
                    """"accountId":"second","accessToken":"fixture-second"}]}"""
                ))
        }
        fun call() = client.newCall(Request.Builder()
            .url(manager.baseUrl(AccountProviderKind.RACCOON, "id") + "/chat/completions")
            .post("""{"model":"m","stream":true,"messages":[]}""".toRequestBody()).build())
    }

    @Test fun streamBusinessFailuresDeferOnlyTheFailingSlotOnTheNextRequest() {
        for ((code, status) in listOf("14003" to 429, "14018" to 402)) {
            val fixture = StreamFixture().apply { businessCode = code }
            fixture.call().execute().use { response ->
                assertEquals(200, response.code)
                try {
                    response.body!!.string()
                    fail("Expected the real stream parser to reject business code $code")
                } catch (error: AccountProviderException) {
                    assertEquals(status, error.httpStatus)
                }
            }
            assertTrue(fixture.closed)
            assertEquals(listOf("first"), fixture.chats)
            assertTrue(fixture.cooldown.cooling("id", "raccoon", "first"))
            assertFalse(fixture.cooldown.cooling("id", "raccoon", "second"))
            assertFalse(fixture.cooldown.cooling("other", "raccoon", "first"))
            assertFalse(fixture.cooldown.cooling("id", "workbuddy", "first"))
            fixture.call().execute().use { assertTrue(it.body!!.string().contains("[DONE]")) }
            assertEquals(listOf("first", "second"), fixture.chats)
            assertTrue(fixture.cooldown.cooling("id", "raccoon", "first"))
        }
    }

    @Test fun successfulStreamClearsCooldownWhenConsumerStopsAtDone() {
        val fixture = StreamFixture()
        fixture.cooldown.mark("id", "raccoon", "first", 429)
        fixture.cooldown.mark("id", "raccoon", "second", 429)
        fixture.call().execute().use { response ->
            val source = response.body!!.source()
            while (true) {
                val line = source.readUtf8LineStrict()
                if (line == "data: [DONE]") break
            }
            assertFalse(fixture.cooldown.cooling("id", "raccoon", "first"))
            assertTrue(fixture.cooldown.cooling("id", "raccoon", "second"))
        }
        assertTrue(fixture.closed)
    }

    @Test fun successfulStreamClearsOnlyItsOwnCooldownAfterReadingToEnd() {
        val fixture = StreamFixture()
        for ((provider, kind, slot) in listOf(
            Triple("id", "raccoon", "first"), Triple("id", "raccoon", "second"),
            Triple("other", "raccoon", "first"), Triple("id", "workbuddy", "first"),
        )) fixture.cooldown.mark(provider, kind, slot, 429)
        fixture.call().execute().use { response ->
            assertTrue(fixture.cooldown.cooling("id", "raccoon", "first"))
            assertTrue(response.body!!.source().readUtf8Line()!!.startsWith("data:"))
            assertTrue(fixture.cooldown.cooling("id", "raccoon", "first"))
            response.body!!.string()
            assertFalse(fixture.cooldown.cooling("id", "raccoon", "first"))
        }
        assertTrue(fixture.closed)
        assertTrue(fixture.cooldown.cooling("id", "raccoon", "second"))
        assertTrue(fixture.cooldown.cooling("other", "raccoon", "first"))
        assertTrue(fixture.cooldown.cooling("id", "workbuddy", "first"))
    }

    @Test fun ioCancellationAndEarlyCloseNeitherMarkNorClearCooldown() {
        for (cooling in listOf(false, true)) for (mode in listOf("io", "cancel", "close")) {
            val fixture = StreamFixture()
            if (cooling) for (slot in listOf("first", "second")) fixture.cooldown.mark("id", "raccoon", slot, 429)
            val call = fixture.call()
            call.execute().use { response ->
                if (mode != "close") {
                    val failure = java.io.IOException(if (mode == "cancel") "Canceled" else "fixture read failure")
                    fixture.readFailure = failure
                    if (mode == "cancel") call.cancel()
                    try {
                        response.body!!.string()
                        fail("Expected the original read failure")
                    } catch (error: java.io.IOException) {
                        if (mode == "cancel") assertEquals("Account request cancelled", error.message)
                        else assertSame(failure, error)
                    }
                }
            }
            assertTrue(fixture.closed)
            assertEquals(cooling, fixture.cooldown.cooling("id", "raccoon", "first"))
            assertEquals(cooling, fixture.cooldown.cooling("id", "raccoon", "second"))
            assertEquals(listOf("first"), fixture.chats)
        }
    }

    private class Vault : AccountCredentialVault {
        val values = ConcurrentHashMap<String, String>()
        override fun read(id: String) = values[id]
        override fun write(id: String, value: String?) { if (value == null) values.remove(id) else values[id] = value }
    }

    private fun manager(server: MockWebServer, vault: Vault = Vault()): AccountProviderManager =
        AccountProviderManager(
            vault,
            OkHttpClient.Builder().connectionSpecs(
                listOf(okhttp3.ConnectionSpec.CLEARTEXT)
            ).followRedirects(false).followSslRedirects(false).build(),
            AccountEndpoints(raccoon = server.url("/").toString().trimEnd('/'))
        )

    private fun seed(manager: AccountProviderManager) {
        manager.importCredentials(
            "id",
            AccountProviderKind.RACCOON,
            """{"accessToken":"fixture-access","refreshToken":"fixture-refresh"}"""
        )
    }

    @Test fun streamAndToolsUseSeparateAuthenticatedTransport() {
        MockWebServer().use { server ->
            val manager = manager(server)
            seed(manager)
            server.enqueue(
                MockResponse().setBody(
                    """{"data":{"categories":[{"type":"chat","models":[{"name":"m"}]}]}}"""
                )
            )
            server.enqueue(
                MockResponse().setHeader(
                    "Content-Type",
                    "text/event-stream"
                ).setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\ndata: [DONE]\n\n"
                )
            )
            val client = OkHttpClient.Builder().connectionSpecs(listOf(okhttp3.ConnectionSpec.CLEARTEXT))
                .addInterceptor(manager.interceptor()).build()
            val request = Request.Builder().url(manager.baseUrl(AccountProviderKind.RACCOON, "id") +
                "/chat/completions").post(
                (
                """{"model":"m","stream":true,"messages":[{"role":"tool",""" +
                """"tool_call_id":"c","content":"result"}]}"""
            )
                .toRequestBody()).build()
            client.newCall(request).execute().use { assertTrue(it.body!!.string().contains("[DONE]")) }
            val catalog = server.takeRequest(1, TimeUnit.SECONDS)!!
            val chat = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("Bearer fixture-access", catalog.getHeader("Authorization"))
            assertEquals("/api/web/llm/v2/chat/completions", chat.path)
            assertTrue(chat.body.readUtf8().contains("tool_call_id"))
        }
    }

    @Test fun unknownModelAndRedirectAreRejected() {
        MockWebServer().use { server ->
            val manager = manager(server)
            seed(manager)
            server.enqueue(MockResponse().setBody("""{"data":{"categories":[]}}"""))
            val client = OkHttpClient.Builder().connectionSpecs(listOf(okhttp3.ConnectionSpec.CLEARTEXT))
                .addInterceptor(manager.interceptor()).build()
            val request = Request.Builder().url(
                manager.baseUrl(AccountProviderKind.RACCOON, "id") + "/chat/completions"
            ).post("""{"model":"unknown","messages":[]}""".toRequestBody()).build()
            client.newCall(request).execute().use { assertEquals(400, it.code) }
            assertEquals(1, server.requestCount)
            server.enqueue(
                MockResponse().setResponseCode(
                    302
                ).setHeader("Location", "https://example.com/credential-sink")
            )
            try { manager.catalog("id",
                AccountProviderKind.RACCOON); fail("No redirects") } catch (_: AccountProviderException) { }
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun concurrentRefreshRotatesBothTokensOnlyOnce() {
        MockWebServer().use { server ->
            val manager = manager(server)
            seed(manager)
            server.enqueue(
                MockResponse().setBody(
                    """{"data":{"access_token":"next-access","refresh_token":"next-refresh"}}"""
                )
            )
            val executor = Executors.newFixedThreadPool(2)
            try {
                val first = executor.submit<String> {
                    manager.refresh("id", AccountProviderKind.RACCOON, "fixture-access").accessToken
                }
                val second = executor.submit<String> {
                    manager.refresh("id", AccountProviderKind.RACCOON, "fixture-access").accessToken
                }
                assertEquals("next-access", first.get(3, TimeUnit.SECONDS))
                assertEquals("next-access", second.get(3, TimeUnit.SECONDS))
                val exported = com.google.gson.JsonParser.parseString(manager.exportCredentials("id")).asJsonObject
                assertEquals("next-refresh", exported.get("refreshToken").asString)
                assertEquals(1, server.requestCount)
            } finally { executor.shutdownNow() }
        }
    }

    @Test fun refreshRotationCannotResurrectLoggedOutAccount() {
        MockWebServer().use { server ->
            val vault = Vault()
            val manager = manager(server, vault)
            seed(manager)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    entered.countDown()
                    release.await(2, TimeUnit.SECONDS)
                    return MockResponse()
                        .setBody("""{"code":0,"data":{"access_token":"next-access","refresh_token":"next-refresh"}}""")
                }
            }
            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<Boolean> {
                    try { manager.refresh("id", AccountProviderKind.RACCOON,
                        "fixture-access"); false } catch (_: AccountProviderException) { true }
                }
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                manager.logout("id")
                release.countDown()
                assertTrue(future.get(3, TimeUnit.SECONDS))
                assertFalse(manager.isLoggedIn("id"))
                assertNull(vault.read("id"))
            } finally { release.countDown(); executor.shutdownNow() }
        }
    }
    @Test fun regionalInferenceUsesMatchingCatalogGatewayAndStreamConverter() {
        for (kind in listOf(AccountProviderKind.WORKBUDDY_GLOBAL, AccountProviderKind.TRAE_GLOBAL)) {
            MockWebServer().use { global ->
                MockWebServer().use { domestic ->
                    val base = global.url("/").toString().trimEnd('/')
                    val cn = domestic.url("/").toString().trimEnd('/')
                    val manager =
                        AccountProviderManager(
                            Vault(),
                            OkHttpClient.Builder().connectionSpecs(
                                listOf(okhttp3.ConnectionSpec.CLEARTEXT)
                            ).followRedirects(false).build(),
                            AccountEndpoints(
                                workbuddy = cn,
                                trae = cn,
                                workbuddyGlobal = base,
                                traeGlobal = base
                            )
                        )
                    manager.importCredentials("id", kind, """{"accessToken":"fixture"}""")
                    val catalog = if (kind
                        .isTrae) (
                        """{"data":{"config_info_list":[{"config_name":"m",""" +
                        """"model_detail_list":[{"model_name":"native-model"}]}]}}"""
                    ) else """{"data":{"models":[{"id":"m"}]}}"""
                    val stream = if (kind
                        .isTrae) (
                        "event: output\ndata: {\"response\":\"hello\"}\n\nevent: " +
                        "done\ndata: {\"finish_reason\":\"stop\"}\n\n"
                    ) else (
                        "data: {\"choices\":[{\"delta\":{\"content\":\"hello\"}," +
                        "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                    )
                    for (streaming in listOf(true, false)) {
                        global.enqueue(MockResponse().setBody(catalog))
                        global.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(stream))
                        val client = OkHttpClient.Builder().connectionSpecs(listOf(okhttp3.ConnectionSpec.CLEARTEXT))
                            .addInterceptor(manager.interceptor()).build()
                        val request = Request.Builder().url(manager.baseUrl(kind, "id") + "/chat/completions")
                            .post("""{"model":"m","stream":$streaming,"messages":[{"role":"user","content":"hi"}]}"""
                            .toRequestBody()).build()
                        client.newCall(request).execute().use { response -> assertEquals(200,
                            response.code); assertTrue(response.body!!.string().contains("hello")) }
                        val directory = global.takeRequest(1, TimeUnit.SECONDS)!!
                        assertEquals(if (kind.isTrae) "/api/ide/v1/get_detail_param" else "/v3/config", directory.path)
                        val inference = global.takeRequest(1, TimeUnit.SECONDS)!!
                        assertEquals(
                            if (kind.isTrae) "/api/agent/v3/llm_utils_chat" else "/v2/chat/completions",
                            inference.path
                        )
                        assertEquals(
                            if (kind.isTrae) "Cloud-IDE-JWT fixture" else "Bearer fixture",
                            inference.getHeader("Authorization")
                        )
                        if (!kind.isTrae) assertEquals("https://www.workbuddy.ai", inference.getHeader("Origin"))
                    }
                    assertEquals(0, domestic.requestCount)
                }
            }
        }
    }

}
