package com.aharou.feature.agent.domain.mcp

import android.net.Uri
import com.aharou.core.security.KeystoreCipher
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class McpOAuthAuthorizationRaceTest {

    private val serverName = "oauth-server"

    @After
    fun clearKeystoreMock() {
        unmockkObject(KeystoreCipher)
    }

    @Test
    fun revokeWhileFirstCodeExchangeIsInFlight_cannotRestoreAuthorization() = runTest {
        val fixture = AuthorizationFixture()
        val begin = fixture.client.beginAuthorization(
            serverName = serverName,
            scope = fixture.scope,
            serverUrl = "https://resource.example/mcp",
            clientId = "client-id",
            clientSecret = "",
            redirectUri = MCP_OAUTH_CUSTOM_SCHEME_REDIRECT
        )
        assertTrue(begin is McpOAuthClient.BeginResult.AuthUrl)
        val authorizationUrl = (begin as McpOAuthClient.BeginResult.AuthUrl).url.toHttpUrl()
        val redirectUrl = Uri.parse(MCP_OAUTH_CUSTOM_SCHEME_REDIRECT).buildUpon()
            .appendQueryParameter("code", "authorization-code")
            .appendQueryParameter("state", requireNotNull(authorizationUrl.queryParameter("state")))
            .build().toString()
        assertTrue(fixture.client.isPendingAuthorizationCallback(serverName, redirectUrl))

        val completion = async {
            runCatching { fixture.client.completeAuthorization(serverName, redirectUrl) }
        }
        val (request, call, callback) = fixture.codeExchange.await()
        assertEquals("POST", request.method)
        val form = request.body as FormBody
        val parameters = (0 until form.size).associate { form.name(it) to form.value(it) }
        assertEquals("authorization_code", parameters["grant_type"])
        assertEquals("authorization-code", parameters["code"])
        assertEquals(MCP_OAUTH_CUSTOM_SCHEME_REDIRECT, parameters["redirect_uri"])

        fixture.client.revoke(serverName, fixture.scope)
        val revokedOAuth = requireNotNull(fixture.entry.server.oauth)
        assertEquals("", revokedOAuth.accessToken)
        assertEquals("", revokedOAuth.refreshToken)
        assertEquals(0L, revokedOAuth.expiresAt)

        callback.onResponse(
            call,
            jsonResponse(
                request,
                """
                {
                  "access_token": "late-access",
                  "refresh_token": "late-refresh",
                  "token_type": "Bearer",
                  "expires_in": 3600
                }
                """.trimIndent()
            )
        )
        val result = completion.await()
        val finalOAuth = requireNotNull(fixture.entry.server.oauth)
        assertEquals("Late code exchange must not restore the access token", "", finalOAuth.accessToken)
        assertEquals("Late code exchange must not restore the refresh token", "", finalOAuth.refreshToken)
        assertEquals(0L, finalOAuth.expiresAt)
        assertEquals(fixture.scope, fixture.entry.scope)
        assertNull("Revoked authorization must not return exchanged tokens", result.getOrNull())
        val failure = result.exceptionOrNull()
        assertTrue("Only an OAuth rejection is expected", failure is McpOAuthFlowException)
        assertEquals(McpOAuthErrorKind.INVALID_RESPONSE, (failure as McpOAuthFlowException).kind)
    }

    private inner class AuthorizationFixture {
        val scope = McpScope.PROJECT
        val workspacePath = "/workspace/original"
        var entry = McpServerEntry(
            server = McpServerConfig(
                name = serverName,
                url = "https://resource.example/mcp",
                oauth = McpOAuthConfig(
                    clientId = "client-id",
                    authorizationEndpoint = "https://auth.example/authorize",
                    tokenEndpoint = "https://auth.example/token",
                    redirectUri = MCP_OAUTH_CUSTOM_SCHEME_REDIRECT,
                    accessToken = "",
                    refreshToken = "",
                    expiresAt = 0L
                )
            ),
            scope = scope
        )
        val codeExchange = CompletableDeferred<Triple<Request, Call, Callback>>()
        val client: McpOAuthClient

        init {
            mockkObject(KeystoreCipher)
            every { KeystoreCipher.encryptString(any()) } answers { firstArg() }
            every { KeystoreCipher.decryptString(any()) } answers { firstArg() }
            every { KeystoreCipher.isEncryptedString(any()) } returns false

            val repository = mockk<McpConfigRepository>()
            val repositoryMutex = Mutex()
            every { repository.currentWorkspacePath() } returns workspacePath
            coEvery { repository.getProjectServers(workspacePath) } coAnswers { listOf(entry.server) }
            coEvery { repository.updateEntryAtomically(serverName, scope, workspacePath, any()) } coAnswers {
                val transform = arg<(McpServerConfig) -> McpServerConfig?>(3)
                repositoryMutex.withLock {
                    val updated = transform(entry.server)
                    if (updated == null) McpUpdateOutcome.NO_CHANGE
                    else {
                        entry = entry.copy(server = updated)
                        McpUpdateOutcome.OK
                    }
                }
            }

            val httpClient = mockk<OkHttpClient>()
            val noRedirectClient = mockk<OkHttpClient>()
            val builder = mockk<OkHttpClient.Builder>()
            every { httpClient.newBuilder() } returns builder
            every { builder.followRedirects(false) } returns builder
            every { builder.followSslRedirects(false) } returns builder
            every { builder.build() } returns noRedirectClient
            every { noRedirectClient.newCall(any()) } answers {
                val request = firstArg<Request>()
                val call = mockk<Call>(relaxed = true)
                every { call.enqueue(any()) } answers {
                    val callback = firstArg<Callback>()
                    if (request.url.toString() == "https://auth.example/token") {
                        check(codeExchange.complete(Triple(request, call, callback)))
                    } else {
                        assertEquals("GET", request.method)
                        val body = when (request.url.toString()) {
                            "https://resource.example/.well-known/oauth-protected-resource/mcp" ->
                                """
                                {
                                  "resource": "https://resource.example/mcp",
                                  "authorization_servers": ["https://auth.example"]
                                }
                                """.trimIndent()
                            "https://auth.example/.well-known/oauth-authorization-server" ->
                                """
                                {
                                  "issuer": "https://auth.example",
                                  "authorization_endpoint": "https://auth.example/authorize",
                                  "token_endpoint": "https://auth.example/token",
                                  "response_types_supported": ["code"],
                                  "grant_types_supported": ["authorization_code", "refresh_token"],
                                  "code_challenge_methods_supported": ["S256"]
                                }
                                """.trimIndent()
                            else -> error("Unexpected OAuth request: ${request.url}")
                        }
                        callback.onResponse(call, jsonResponse(request, body))
                    }
                }
                call
            }
            client = McpOAuthClient(httpClient, repository)
        }
    }

    private fun jsonResponse(request: Request, body: String): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()
}
