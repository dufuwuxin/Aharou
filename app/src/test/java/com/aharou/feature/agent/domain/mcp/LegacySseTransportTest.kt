package com.aharou.feature.agent.domain.mcp

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacySseTransportTest {
    private fun withTransport(
        timeoutMs: Long = 2_000,
        headers: Map<String, String> = emptyMap(),
        authProvider: McpBearerProvider? = null,
        block: suspend (MockWebServer, LegacySseTransport) -> Unit,
    ) = runBlocking {
        val server = MockWebServer()
        server.start()
        val client = OkHttpClient.Builder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        val transport = LegacySseTransport(
            endpoint = server.url("/events").toString(),
            client = client,
            extraHeaders = headers,
            authProvider = authProvider,
        )
        try {
            block(server, transport)
        } finally {
            transport.close()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
            server.shutdown()
        }
    }

    private fun eventStream(vararg messages: String) = buildString {
        append("event: endpoint\ndata: /messages?session=abc\n\n")
        messages.forEach { append("event: message\ndata: ").append(it).append("\n\n") }
    }

    private fun streamingResponse(body: String) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setChunkedBody(body + ": keep-alive\n\n".repeat(32_768), 1_024)
        .throttleBody(1_024, 100, TimeUnit.MILLISECONDS)
        .setSocketPolicy(SocketPolicy.KEEP_OPEN)

    @Test
    fun resolves_relative_endpoint_and_pairs_concurrent_responses_by_id() = withTransport(
        headers = mapOf("X-Server-Key" to "server-a"),
    ) { server, transport ->
        server.enqueue(
            streamingResponse(
                eventStream(
                    """{"jsonrpc":"2.0","id":2,"result":{"value":"second"}}""",
                    """{"jsonrpc":"2.0","method":"notifications/progress","params":{}}""",
                    """{"jsonrpc":"2.0","id":1,"result":{"value":"first"}}""",
                )
            )
        )
        repeat(3) { server.enqueue(MockResponse().setResponseCode(202)) }

        coroutineScope {
            val first = async(start = CoroutineStart.UNDISPATCHED) { transport.request("first") }
            val second = async(start = CoroutineStart.UNDISPATCHED) { transport.request("second") }
            assertEquals("first", first.await().result?.get("value")?.jsonPrimitive?.content)
            assertEquals("second", second.await().result?.get("value")?.jsonPrimitive?.content)
        }
        transport.notify("notifications/initialized")

        val get = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
        assertEquals("GET", get.method)
        val posts = List(3) { requireNotNull(server.takeRequest(1, TimeUnit.SECONDS)) }
        assertTrue(posts.all { it.method == "POST" })
        assertTrue(posts.all { it.path == "/messages?session=abc" })
        assertTrue(posts.all { it.getHeader("X-Server-Key") == "server-a" })
        assertTrue(posts.any {
            Json.parseToJsonElement(it.body.readUtf8()).jsonObject["method"]?.jsonPrimitive?.content ==
                "notifications/initialized"
        })
    }

    @Test
    fun refreshes_oauth_after_post_401_and_omits_static_authorization() = withTransport(
        headers = mapOf("X-Server-Key" to "server-a", "Authorization" to "static-secret"),
        authProvider = object : McpBearerProvider {
            private var token = "expired"
            override suspend fun accessToken() = token
            override suspend fun refreshAfterUnauthorized(): String {
                token = "refreshed"
                return token
            }
        },
    ) { server, transport ->
        server.enqueue(streamingResponse(eventStream("""{"jsonrpc":"2.0","id":1,"result":{}}""")))
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(202))

        transport.request("initialize")

        val get = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
        val rejectedPost = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
        val retriedPost = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
        assertEquals("Bearer expired", get.getHeader("Authorization"))
        assertEquals("Bearer expired", rejectedPost.getHeader("Authorization"))
        assertEquals("Bearer refreshed", retriedPost.getHeader("Authorization"))
        assertTrue(listOf(get, rejectedPost, retriedPost).all { it.getHeader("X-Server-Key") == "server-a" })
        assertTrue(listOf(get, rejectedPost, retriedPost).all { it.getHeader("Authorization") != "static-secret" })
    }

    @Test
    fun rejects_cross_origin_endpoint_before_posting_any_message() = withTransport { server, transport ->
        server.enqueue(streamingResponse("event: endpoint\ndata: https://example.net/messages\n\n"))
        try {
            transport.request("initialize")
            throw AssertionError("Cross-origin endpoint should fail")
        } catch (error: McpException) {
            assertTrue(error.message.orEmpty().contains("同源"))
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun failed_post_returns_http_error() = withTransport { server, transport ->
        server.enqueue(streamingResponse(eventStream("""{"jsonrpc":"2.0","id":1,"result":{}}""")))
        server.enqueue(MockResponse().setResponseCode(500))
        try {
            transport.request("initialize")
            throw AssertionError("HTTP failure should be reported")
        } catch (error: McpException) {
            assertTrue(error.message.orEmpty().contains("HTTP 500"))
        }
    }

    @Test
    fun timeout_and_cancellation_release_pending_requests() = withTransport(timeoutMs = 250) { server, transport ->
        server.enqueue(streamingResponse("event: endpoint\ndata: /messages\n\n"))
        server.enqueue(MockResponse().setResponseCode(202))
        try {
            transport.request("wait")
            throw AssertionError("Missing SSE response should time out")
        } catch (error: McpException) {
            assertTrue(error.message.orEmpty().contains("超时"))
        }
        requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
        requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))

        server.enqueue(streamingResponse("event: endpoint\ndata: /messages\n\n"))
        server.enqueue(MockResponse().setResponseCode(202))
        coroutineScope {
            val cancelled = async { transport.request("cancel") }
            requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            cancelled.cancelAndJoin()
            assertTrue(cancelled.isCancelled)
        }
    }
}
