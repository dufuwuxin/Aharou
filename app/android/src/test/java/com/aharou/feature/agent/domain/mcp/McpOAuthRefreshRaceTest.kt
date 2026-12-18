package com.aharou.feature.agent.domain.mcp

import com.aharou.core.security.KeystoreCipher
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class McpOAuthRefreshRaceTest {

    private val serverName = "oauth-server"

    @After
    fun clearKeystoreMock() {
        unmockkObject(KeystoreCipher)
    }

    @Test
    fun revokeWhileRefreshIsInFlight_cannotBeOverwrittenByLateRefresh() = runTest {
        mockkObject(KeystoreCipher)
        every { KeystoreCipher.encryptString(any()) } answers { firstArg() }
        every { KeystoreCipher.decryptString(any()) } answers { firstArg() }

        val responseCallback = CompletableDeferred<Callback>()
        val call = mockk<Call>(relaxed = true)
        val noRedirectClient = mockk<OkHttpClient>()
        val builder = mockk<OkHttpClient.Builder>()
        val httpClient = mockk<OkHttpClient>()
        every { httpClient.newBuilder() } returns builder
        every { builder.followRedirects(false) } returns builder
        every { builder.followSslRedirects(false) } returns builder
        every { builder.build() } returns noRedirectClient
        every { noRedirectClient.newCall(any()) } returns call
        every { call.enqueue(any()) } answers { responseCallback.complete(firstArg()) }

        val oauth = McpOAuthConfig(
            clientId = "client-id",
            tokenEndpoint = "https://oauth.example/token",
            accessToken = "old-access",
            refreshToken = "old-refresh"
        )
        var entry = McpServerEntry(
            server = McpServerConfig(name = serverName, url = "https://mcp.example", oauth = oauth),
            scope = McpScope.GLOBAL
        )
        val repository = mockk<McpConfigRepository>()
        coEvery { repository.findEntry(serverName) } coAnswers { entry }
        coEvery { repository.updateServerOAuth(serverName, McpScope.GLOBAL, any()) } coAnswers {
            entry = entry.copy(server = entry.server.copy(oauth = thirdArg<McpOAuthConfig?>()))
        }

        val client = McpOAuthClient(httpClient, repository)
        val refresh = async { client.bearerProvider(serverName).refreshAfterUnauthorized() }
        val callback = responseCallback.await()

        client.revoke(serverName, McpScope.GLOBAL)
        val revokedOAuth = requireNotNull(entry.server.oauth)
        assertEquals("", revokedOAuth.accessToken)
        assertEquals("", revokedOAuth.refreshToken)
        assertEquals(0L, revokedOAuth.expiresAt)
        callback.onResponse(
            call,
            Response.Builder()
                .request(Request.Builder().url("https://oauth.example/token").build())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(
                    """{"access_token":"new-access","refresh_token":"new-refresh","token_type":"Bearer","expires_in":3600}"""
                        .toResponseBody("application/json".toMediaType())
                )
                .build()
        )

        refresh.await()
        val finalOAuth = requireNotNull(entry.server.oauth)
        assertEquals("", finalOAuth.accessToken)
        assertEquals("", finalOAuth.refreshToken)
        assertEquals(0L, finalOAuth.expiresAt)
    }
}
