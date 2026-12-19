package com.aharou.feature.agent.domain.mcp

import com.aharou.core.security.KeystoreCipher
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpOAuthRefreshRaceTest {

    private val serverName = "oauth-server"

    @After
    fun clearKeystoreMock() {
        unmockkObject(KeystoreCipher)
    }

    @Test
    fun bearerProviderKeepsItsWorkspaceAfterTheCurrentWorkspaceSwitches() = runTest {
        val fixture = RefreshFixture(McpScope.PROJECT)
        fixture.entry = fixture.entry.copy(server = fixture.entry.server.copy(oauth =
            requireNotNull(fixture.entry.server.oauth).copy(
                accessToken = "workspace-a-access",
                expiresAt = Long.MAX_VALUE
            )
        ))
        fixture.otherEntry = fixture.entry.copy(server = fixture.entry.server.copy(oauth =
            requireNotNull(fixture.entry.server.oauth).copy(accessToken = "workspace-b-access")
        ))
        val provider = fixture.client.bearerProvider(serverName)
        fixture.workspacePath = fixture.otherWorkspacePath

        assertEquals("workspace-a-access", provider.accessToken())
        coVerify(exactly = 1) { fixture.repository.getEffectiveEntriesFor(fixture.targetWorkspacePath) }
    }

    @Test
    fun revokeWhileRefreshIsInFlight_cannotBeOverwrittenByLateRefresh() = runTest {
        val fixture = RefreshFixture()
        val refresh = async {
            runCatching { fixture.client.bearerProvider(serverName).refreshAfterUnauthorized() }
        }
        fixture.refreshCallback.await()
        val revoker = McpOAuthClient(fixture.httpClient, fixture.repository)
        revoker.revoke(serverName, McpScope.GLOBAL)
        val revokedOAuth = requireNotNull(fixture.entry.server.oauth)
        assertEquals("", revokedOAuth.accessToken)
        assertEquals("", revokedOAuth.refreshToken)
        assertEquals(0L, revokedOAuth.expiresAt)

        fixture.completeRefresh()
        assertRejectedRefresh(refresh.await(), McpOAuthErrorKind.INVALID_RESPONSE)

        val finalOAuth = requireNotNull(fixture.entry.server.oauth)
        assertEquals("", finalOAuth.accessToken)
        assertEquals("", finalOAuth.refreshToken)
        assertEquals(0L, finalOAuth.expiresAt)
    }

    @Test
    fun newAuthorizationWhileRefreshIsInFlight_isPreservedAfterWorkspaceSwitch() = runTest {
        val fixture = RefreshFixture(McpScope.PROJECT)
        val refresh = async {
            runCatching { fixture.client.bearerProvider(serverName).refreshAfterUnauthorized() }
        }
        fixture.refreshCallback.await()
        val newAuthorization = requireNotNull(fixture.entry.server.oauth).copy(
            clientId = "replacement-client",
            accessToken = "replacement-access",
            refreshToken = "replacement-refresh"
        )
        val replacement = fixture.entry.copy(server = fixture.entry.server.copy(oauth = newAuthorization, enabled = false))
        fixture.entry = replacement
        fixture.workspacePath = "/workspace/other"

        fixture.completeRefresh()
        assertRejectedRefresh(refresh.await(), McpOAuthErrorKind.INVALID_RESPONSE)
        assertEquals(replacement, fixture.entry)
        coVerify(exactly = 1) {
            fixture.repository.updateEntryAtomically(serverName, McpScope.PROJECT, fixture.targetWorkspacePath, any())
        }
    }

    @Test
    fun successfulRefresh_preservesLatestSettingsAndExistingRefreshToken() = runTest {
        val fixture = RefreshFixture()
        val originalOAuth = requireNotNull(fixture.entry.server.oauth)
        val refresh = async { fixture.client.bearerProvider(serverName).refreshAfterUnauthorized() }
        fixture.refreshCallback.await()
        val latestServer = fixture.entry.server.copy(enabled = false, disabledTools = setOf("disabled-tool"))
        fixture.entry = fixture.entry.copy(server = latestServer)

        fixture.completeRefresh("""{"access_token":"new-access","token_type":"Bearer","expires_in":3600}""")
        assertEquals("new-access", refresh.await())
        val savedOAuth = requireNotNull(fixture.entry.server.oauth)
        assertEquals("new-access", savedOAuth.accessToken)
        assertEquals(originalOAuth.refreshToken, savedOAuth.refreshToken)
        assertTrue(savedOAuth.expiresAt > System.currentTimeMillis())
        assertEquals(latestServer.copy(oauth = savedOAuth), fixture.entry.server)
    }

    @Test
    fun missingEntryOrWriteFailure_doesNotReturnUnsavedBearer() = runTest {
        for (outcome in listOf(McpUpdateOutcome.NOT_FOUND, McpUpdateOutcome.WRITE_FAILED)) {
            val fixture = RefreshFixture()
            val initialEntry = fixture.entry
            val refresh = async {
                runCatching { fixture.client.bearerProvider(serverName).refreshAfterUnauthorized() }
            }
            fixture.refreshCallback.await()
            fixture.commitOutcome = outcome
            fixture.completeRefresh()
            val expectedKind = if (outcome == McpUpdateOutcome.NOT_FOUND) McpOAuthErrorKind.INVALID_RESPONSE
            else McpOAuthErrorKind.TOKEN_EXCHANGE_FAILED
            assertRejectedRefresh(refresh.await(), expectedKind)
            assertEquals(initialEntry, fixture.entry)
        }
    }

    @Test
    fun cancelledCommit_propagatesCancellationWithoutSavingOrReturningBearer() = runTest {
        val fixture = RefreshFixture()
        val initialEntry = fixture.entry
        val cancellation = CancellationException("commit cancelled")
        coEvery {
            fixture.repository.updateEntryAtomically(serverName, McpScope.GLOBAL, fixture.targetWorkspacePath, any())
        } throws cancellation
        val refresh = async {
            runCatching { fixture.client.bearerProvider(serverName).refreshAfterUnauthorized() }
        }
        fixture.refreshCallback.await()
        fixture.completeRefresh()

        val result = refresh.await()
        assertTrue(result.exceptionOrNull() === cancellation)
        assertNull(result.getOrNull())
        assertEquals(initialEntry, fixture.entry)
    }

    private fun assertRejectedRefresh(result: Result<String>, expectedKind: McpOAuthErrorKind) {
        val failure = result.exceptionOrNull()
        assertTrue("Refresh must reject an uncommitted response", failure is McpException)
        val cause = failure?.cause
        assertTrue("Only the expected OAuth commit failure is allowed", cause is McpOAuthFlowException)
        assertEquals(expectedKind, (cause as McpOAuthFlowException).kind)
        assertNull(result.getOrNull())
    }

    private inner class RefreshFixture(val scope: McpScope = McpScope.GLOBAL) {
        val targetWorkspacePath = "/workspace/original"
        val otherWorkspacePath = "/workspace/other"
        var workspacePath = targetWorkspacePath
        var entry = McpServerEntry(
            server = McpServerConfig(
                name = serverName,
                url = "https://resource.example/mcp",
                oauth = McpOAuthConfig(
                    clientId = "client-id",
                    tokenEndpoint = "https://auth.example/token",
                    accessToken = "old-access",
                    refreshToken = "old-refresh",
                    expiresAt = 1L
                )
            ),
            scope = scope
        )
        var otherEntry = entry
        var commitOutcome: McpUpdateOutcome? = null
        val refreshCallback = CompletableDeferred<Callback>()
        val httpClient = mockk<OkHttpClient>()
        val repository = mockk<McpConfigRepository>()
        private val call = mockk<Call>(relaxed = true)
        private lateinit var tokenRequest: Request
        val client: McpOAuthClient

        init {
            mockkObject(KeystoreCipher)
            every { KeystoreCipher.encryptString(any()) } answers { firstArg() }
            every { KeystoreCipher.decryptString(any()) } answers { firstArg() }
            every { KeystoreCipher.isEncryptedString(any()) } returns false

            val noRedirectClient = mockk<OkHttpClient>()
            val builder = mockk<OkHttpClient.Builder>()
            every { httpClient.newBuilder() } returns builder
            every { builder.followRedirects(false) } returns builder
            every { builder.followSslRedirects(false) } returns builder
            every { builder.build() } returns noRedirectClient
            every { noRedirectClient.newCall(any()) } answers {
                tokenRequest = firstArg()
                this@RefreshFixture.call
            }
            every { call.enqueue(any()) } answers { refreshCallback.complete(firstArg()) }
            every { repository.currentWorkspacePath() } answers { workspacePath }
            coEvery { repository.getEffectiveEntriesFor(any()) } coAnswers {
                when (firstArg<String>()) {
                    targetWorkspacePath -> listOf(entry)
                    otherWorkspacePath -> listOf(otherEntry)
                    else -> emptyList()
                }
            }
            coEvery { repository.getGlobalServers() } coAnswers {
                if (scope == McpScope.GLOBAL) listOf(entry.server) else emptyList()
            }
            coEvery { repository.getProjectServers(targetWorkspacePath) } coAnswers {
                if (scope == McpScope.PROJECT) listOf(entry.server) else emptyList()
            }
            coEvery { repository.updateEntryAtomically(serverName, scope, targetWorkspacePath, any()) } coAnswers {
                val transform = arg<(McpServerConfig) -> McpServerConfig?>(3)
                val forcedOutcome = commitOutcome
                if (forcedOutcome != null) forcedOutcome
                else {
                    val updated = transform(entry.server)
                    if (updated == null) McpUpdateOutcome.NO_CHANGE
                    else {
                        entry = entry.copy(server = updated)
                        McpUpdateOutcome.OK
                    }
                }
            }
            client = McpOAuthClient(httpClient, repository)
        }

        suspend fun completeRefresh(
            body: String = """{"access_token":"new-access","refresh_token":"new-refresh","token_type":"Bearer","expires_in":3600}"""
        ) {
            refreshCallback.await().onResponse(
                call,
                Response.Builder()
                    .request(tokenRequest)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            )
        }
    }
}
