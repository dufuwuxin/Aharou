package com.aharou.feature.agent.domain.mcp

import kotlinx.coroutines.runBlocking
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class StreamableHttpTransportRedirectTest {
    @Test
    fun rejects_redirect_without_forwarding_authorization_header() = runBlocking {
        val origin = MockWebServer()
        val target = MockWebServer()
        origin.start()
        target.start()
        val httpClient = OkHttpClient.Builder()
            .connectionSpecs(listOf(ConnectionSpec.CLEARTEXT))
            .callTimeout(1, TimeUnit.SECONDS)
            .build()
        val transport = StreamableHttpTransport(
            origin.url("/mcp").toString(),
            httpClient,
            extraHeaders = mapOf("Authorization" to "test-header")
        )
        try {
            origin.enqueue(MockResponse().setResponseCode(302).setHeader("Location", target.url("/collect").toString()))

            val failure = runCatching { transport.request("initialize") }.exceptionOrNull()

            assertTrue(failure is McpException)
            assertTrue(failure?.message.orEmpty().contains("HTTP 302"))
            assertEquals(1, origin.requestCount)
            assertEquals(null, target.takeRequest(100, TimeUnit.MILLISECONDS))
        } finally {
            transport.close()
            httpClient.connectionPool.evictAll()
            httpClient.dispatcher.executorService.shutdownNow()
            origin.shutdown()
            target.shutdown()
        }
    }
}
