package com.aharou.feature.plugin

import com.aharou.feature.plugin.runtime.HostPluginHttpInterceptor
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HostPluginHttpInterceptorTest {
    private fun <T> withLocalServer(block: (MockWebServer) -> T): T {
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val server = MockWebServer().apply {
            protocols = listOf(Protocol.HTTP_1_1)
            start(loopback, 0)
        }
        val result = runCatching { block(server) }
        val shutdownError = runCatching { server.shutdown() }.exceptionOrNull()
        if (shutdownError != null) {
            val testError = result.exceptionOrNull()
            // MockWebServer 4.12 closes its listening ServerSocket before waiting for its
            // shared TaskRunner queues. On this host the idle queue can time out after that
            // close; ignore only that exact post-close cleanup error.
            if (testError != null) {
                if (testError !== shutdownError) testError.addSuppressed(shutdownError)
            } else if (shutdownError !is IOException ||
                shutdownError.message != "Gave up waiting for queue to shut down"
            ) {
                throw shutdownError
            }
        }
        return result.getOrThrow()
    }
    private fun localUrl(server: MockWebServer, path: String) =
        "http://127.0.0.1:${server.port}$path".toHttpUrl()

    private fun drainEventSource(source: HostPluginHttpInterceptor.EventSource, sink: Buffer) {
        val chunk = Buffer()
        while (true) {
            val byteCount = source.read(chunk, 8192)
            if (byteCount == -1L) break
            if (byteCount > 0L) sink.write(chunk, byteCount)
        }
    }

    @Test fun frameReaderPreservesDoneCommentsAndOnlyTransformsConsumedFrames() {
        var calls = 0
        val upstream = Buffer().writeUtf8(": keepalive\nevent: token\ndata: {\"text\":\"old\"}\n\ndata: [DONE]\n\n")
        val source = HostPluginHttpInterceptor.EventSource(upstream) { calls++; "{\"text\":\"new\"}" }
        val sink = Buffer()
        assertTrue(source.read(sink, 1) > 0)
        assertEquals(1, calls)
        drainEventSource(source, sink)
        val result = sink.readUtf8()
        assertTrue(result.contains(": keepalive\nevent: token"))
        assertTrue(result.contains("data: {\"text\":\"new\"}"))
        assertTrue(result.endsWith("data: [DONE]\n\n"))
        assertEquals(1, calls)
        source.close()
    }

    @Test fun realHttpConsumerChangesModelBodiesButLeavesLoginAlone() {
        withLocalServer { server ->
            server.enqueue(
                MockResponse().setHeader("Content-Type", "application/json")
                    .setHeader("Connection", "close").setBody("{\"answer\":1}"),
            )
            server.enqueue(MockResponse().setHeader("Connection", "close").setBody("ok"))
            val client = OkHttpClient.Builder().protocols(listOf(Protocol.HTTP_1_1))
                .connectionSpecs(listOf(okhttp3.ConnectionSpec.CLEARTEXT)).addInterceptor(HostPluginHttpInterceptor(
                { it.replace("original", "changed") }, { it.replace("1", "2") },
            )).build()
            val json = "application/json".toMediaType()
            try {
                val request = Request.Builder().url(localUrl(server, "/v1/chat/completions"))
                    .post("{\"model\":\"m\",\"messages\":[],\"tag\":\"original\"}".toRequestBody(json)).build()
                client.newCall(request).execute().use { assertEquals("{\"answer\":2}", it.body!!.string()) }
                assertTrue(server.takeRequest().body.readUtf8().contains("changed"))
                val login = "{\"login\":\"original\"}"
                client.newCall(
                    Request.Builder().url(localUrl(server, "/login"))
                        .post(login.toRequestBody(json)).build(),
                ).execute().close()
                assertEquals(login, server.takeRequest().body.readUtf8())
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
                client.dispatcher.executorService.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
    }

    @Test fun authenticationRoutesRemainUntouchedEvenWithModelShapedBodies() {
        withLocalServer { server ->
            var hooks = 0
            val client = OkHttpClient.Builder().protocols(listOf(Protocol.HTTP_1_1))
                .connectionSpecs(listOf(ConnectionSpec.CLEARTEXT))
                .addInterceptor(
                    HostPluginHttpInterceptor({ hooks++; it.replace("original", "changed") }, { hooks++; it }),
                ).build()
            try {
                val body = "{\"model\":\"original\",\"messages\":[]}"
                for (path in listOf("/login", "/oauth/token", "/auth/refresh", "/v1/oauth/token", "/auth/refresh/")) {
                    server.enqueue(
                        MockResponse().setHeader("Content-Type", "application/json")
                            .setHeader("Connection", "close").setBody("{\"token\":\"fixture\"}"),
                    )
                    client.newCall(Request.Builder().url(localUrl(server, path))
                        .post(body.toRequestBody("application/json".toMediaType())).build()).execute().close()
                    assertEquals(body, server.takeRequest().body.readUtf8())
                }
                assertEquals(0, hooks)
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
                client.dispatcher.executorService.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
    }

    @Test fun hookErrorsAndMalformedResultsPreservePayload() {
        assertEquals("{}", HostPluginHttpInterceptor.applyHook("{}") { error("fixture") })
        assertEquals("{}", HostPluginHttpInterceptor.applyHook("{}") { "invalid" })
    }
    @Test fun prettyHookToolArgumentsAndUsageRemainValidSseData() {
        val frames = listOf(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":""" +
                """{"name":"weather","arguments":"{\"city\":\"Oslo\"}"}}]}}]}""",
            """{"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":3,"total_tokens":15}}""",
        )
        val pretty = Json { prettyPrint = true }
        val upstream = Buffer()
        frames.forEachIndexed { index, json ->
            upstream.writeUtf8("id: $index\nevent: message\n")
            // Multi-line input is also legal SSE and must reassemble before calling the hook.
            pretty.encodeToString(JsonElement.serializer(), Json.parseToJsonElement(json)).lines()
                .forEach { upstream.writeUtf8("data: $it\n") }
            upstream.writeUtf8("\n")
        }
        upstream.writeUtf8("data: [DONE]\n\n")
        var calls = 0
        val source = HostPluginHttpInterceptor.EventSource(upstream) { json ->
            calls++
            val changed = JsonObject(Json.parseToJsonElement(json).jsonObject + ("hooked" to JsonPrimitive(true)))
            pretty.encodeToString(JsonElement.serializer(), changed)
        }
        val sink = Buffer()
        drainEventSource(source, sink)
        val emitted = sink.readUtf8().trim().split("\n\n")
        assertEquals(3, emitted.size)
        emitted.take(2).forEachIndexed { index, frame ->
            assertTrue(frame.lines().all { it.startsWith("data:") || it.startsWith("id:") || it.startsWith("event:") })
            val payload = frame.lines().filter { it.startsWith("data:") }
                .joinToString("\n") { it.substring(5).removePrefix(" ") }
            val expected = JsonObject(
                Json.parseToJsonElement(frames[index]).jsonObject + ("hooked" to JsonPrimitive(true)),
            )
            assertEquals(expected, Json.parseToJsonElement(payload))
        }
        assertEquals("data: [DONE]", emitted.last())
        assertEquals(2, calls)
        source.close()
    }

}
