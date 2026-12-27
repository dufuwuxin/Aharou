package com.aharou.feature.agent.domain.mcp

import android.net.Uri
import com.aharou.core.security.KeystoreCipher
import com.aharou.core.util.writeTextSafely
import com.aharou.core.watch.FileChangeBatch
import com.aharou.core.watch.FileChangeHub
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.settings.data.repository.ExecutionMode
import com.aharou.feature.settings.data.repository.ExecutionModeHolder
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.ProjectAharouRoot
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class McpOAuthAuthorizationRaceTest {

    private val serverName = "oauth-server"

    @get:Rule
    val temporaryFolder = TemporaryFolder()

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

    @Test
    fun firstAuthorizationExchange_savesTokensAndConsumesCallback() = runTest {
        val fixture = AuthorizationFixture()
        val begin = fixture.client.beginAuthorization(
            serverName = serverName,
            scope = fixture.scope,
            serverUrl = "https://resource.example/mcp",
            clientId = "client-id",
            clientSecret = "",
            redirectUri = MCP_OAUTH_CUSTOM_SCHEME_REDIRECT
        )
        val authorizationUrl = (begin as McpOAuthClient.BeginResult.AuthUrl).url.toHttpUrl()
        val redirectUrl = Uri.parse(MCP_OAUTH_CUSTOM_SCHEME_REDIRECT).buildUpon()
            .appendQueryParameter("code", "authorization-code")
            .appendQueryParameter("state", requireNotNull(authorizationUrl.queryParameter("state")))
            .build().toString()
        val completion = async { fixture.client.completeAuthorization(serverName, redirectUrl) }
        val (request, call, callback) = fixture.codeExchange.await()
        assertTrue(!fixture.client.isPendingAuthorizationCallback(serverName, redirectUrl))
        val repeated = runCatching { fixture.client.completeAuthorization(serverName, redirectUrl) }
        val failure = repeated.exceptionOrNull()
        assertTrue(failure is McpOAuthFlowException)
        assertEquals(McpOAuthErrorKind.INVALID_RESPONSE, (failure as McpOAuthFlowException).kind)
        assertNull(repeated.getOrNull())

        callback.onResponse(
            call,
            jsonResponse(
                request,
                """
                {
                  "access_token": "valid-access",
                  "refresh_token": "valid-refresh",
                  "token_type": "Bearer",
                  "expires_in": 3600
                }
                """.trimIndent()
            )
        )
        val result = completion.await()
        assertEquals("valid-access", result.accessToken)
        assertEquals("valid-refresh", result.refreshToken)
        assertTrue(result.expiresAt > System.currentTimeMillis())
        assertEquals(result, fixture.entry.server.oauth)
    }

    @Test
    fun inFlightAuthorizations_areIsolatedByScopeAndWorkspaceAndDoNotDelayRevoke() = runTest {
        for ((revokedScope, otherScope, otherWorkspace) in listOf(
            Triple(McpScope.PROJECT, McpScope.GLOBAL, false),
            Triple(McpScope.GLOBAL, McpScope.PROJECT, false),
            Triple(McpScope.PROJECT, McpScope.PROJECT, true)
        )) {
            val fixture = AuthorizationFixture()
            val originalWorkspace = fixture.workspacePath
            val revokedRedirect = fixture.begin(revokedScope)
            if (otherWorkspace) fixture.workspacePath = fixture.otherWorkspacePath
            val retainedWorkspace = fixture.workspacePath
            val retainedRedirect = fixture.begin(otherScope)
            assertTrue(fixture.client.isPendingAuthorizationCallback(serverName, revokedRedirect))
            assertTrue(fixture.client.isPendingAuthorizationCallback(serverName, retainedRedirect))

            val revokedCompletion = async {
                runCatching { fixture.client.completeAuthorization(serverName, revokedRedirect) }
            }
            val revokedExchange = fixture.exchanges.receive()
            val retainedCompletion = async { fixture.client.completeAuthorization(serverName, retainedRedirect) }
            val retainedExchange = fixture.exchanges.receive()
            fixture.workspacePath = originalWorkspace
            withContext(Dispatchers.IO) { fixture.client.revoke(serverName, revokedScope) }

            respondToExchange(revokedExchange, "revoked-access")
            val revoked = revokedCompletion.await()
            assertNull(revoked.getOrNull())
            val failure = revoked.exceptionOrNull()
            assertTrue(failure is McpOAuthFlowException)
            assertEquals(McpOAuthErrorKind.INVALID_RESPONSE, (failure as McpOAuthFlowException).kind)
            assertEquals("", fixture.readOAuth(revokedScope, originalWorkspace).accessToken)

            respondToExchange(retainedExchange, "retained-access")
            assertEquals("retained-access", retainedCompletion.await().accessToken)
            assertEquals("retained-access", fixture.readOAuth(otherScope, retainedWorkspace).accessToken)
        }
    }

    @Test
    fun inFlightGlobalAuthorization_revokedFromOtherWorkspaceCannotRestore() = runTest {
        val fixture = AuthorizationFixture()
        val originalWorkspace = fixture.workspacePath
        val redirect = fixture.begin(McpScope.GLOBAL)
        val completion = async { runCatching { fixture.client.completeAuthorization(serverName, redirect) } }
        val exchange = fixture.exchanges.receive()

        fixture.workspacePath = fixture.otherWorkspacePath
        withContext(Dispatchers.IO) { fixture.client.revoke(serverName, McpScope.GLOBAL) }
        val remainsPending = fixture.client.isPendingAuthorizationCallback(serverName, redirect)
        respondToExchange(exchange, "late-global-access")

        assertFalse(remainsPending)
        val result = completion.await()
        assertNull(result.getOrNull())
        val failure = result.exceptionOrNull()
        assertTrue(failure is McpOAuthFlowException)
        assertEquals(McpOAuthErrorKind.INVALID_RESPONSE, (failure as McpOAuthFlowException).kind)
        assertEquals("", fixture.readOAuth(McpScope.GLOBAL, originalWorkspace).accessToken)
        assertEquals("", fixture.readOAuth(McpScope.GLOBAL, fixture.otherWorkspacePath).accessToken)
    }

    @Test
    fun globalAuthorizationAcrossWorkspaces_replacesPriorAndRejectsRevokedLateResponse() = runTest {
        for (revokeReplacement in listOf(false, true)) {
            val fixture = AuthorizationFixture()
            val originalWorkspace = fixture.workspacePath
            val configFile = fixture.configFile(McpScope.GLOBAL, originalWorkspace)
            assertEquals(configFile, fixture.configFile(McpScope.GLOBAL, fixture.otherWorkspacePath))
            val priorRedirect = fixture.begin(McpScope.GLOBAL)
            val priorCompletion = async {
                runCatching { fixture.client.completeAuthorization(serverName, priorRedirect) }
            }
            val priorExchange = fixture.exchanges.receive()

            fixture.workspacePath = fixture.otherWorkspacePath
            val replacementRedirect = fixture.begin(McpScope.GLOBAL)
            respondToExchange(priorExchange, "superseded-access")
            val priorResult = priorCompletion.await()
            assertNull(priorResult.getOrNull())
            val priorFailure = priorResult.exceptionOrNull()
            assertTrue(priorFailure is McpOAuthFlowException)
            assertEquals(McpOAuthErrorKind.INVALID_RESPONSE, (priorFailure as McpOAuthFlowException).kind)
            assertEquals("", fixture.readOAuth(McpScope.GLOBAL, originalWorkspace).accessToken)
            assertTrue(fixture.client.isPendingAuthorizationCallback(serverName, replacementRedirect))

            val replacementCompletion = async {
                runCatching { fixture.client.completeAuthorization(serverName, replacementRedirect) }
            }
            val replacementExchange = fixture.exchanges.receive()
            if (revokeReplacement) {
                fixture.workspacePath = originalWorkspace
                withContext(Dispatchers.IO) { fixture.client.revoke(serverName, McpScope.GLOBAL) }
            }
            respondToExchange(replacementExchange, "replacement-access")
            val replacementResult = replacementCompletion.await()
            if (revokeReplacement) {
                assertNull(replacementResult.getOrNull())
                val failure = replacementResult.exceptionOrNull()
                assertTrue(failure is McpOAuthFlowException)
                assertEquals(McpOAuthErrorKind.INVALID_RESPONSE, (failure as McpOAuthFlowException).kind)
            } else {
                assertEquals("replacement-access", replacementResult.getOrThrow().accessToken)
            }
            val expectedAccess = if (revokeReplacement) "" else "replacement-access"
            assertEquals(expectedAccess, fixture.readOAuth(McpScope.GLOBAL, originalWorkspace).accessToken)
            assertEquals(expectedAccess, fixture.readOAuth(McpScope.GLOBAL, fixture.otherWorkspacePath).accessToken)
        }
    }

    @Test
    fun revokeAfterExternalOAuthChange_preservesPendingAndPersistedConfiguration() = runTest {
        for (removeOAuth in listOf(false, true)) {
            val fixture = AuthorizationFixture()
            val redirect = fixture.begin()
            val prior = fixture.readOAuth(fixture.scope, fixture.workspacePath)
            fixture.replaceOAuthOnDisk(if (removeOAuth) null else prior.copy(accessToken = "external-access"))
            val configFile = fixture.configFile(fixture.scope, fixture.workspacePath)
            val externalConfiguration = configFile.readText()

            withContext(Dispatchers.IO) { fixture.client.revoke(serverName, fixture.scope) }
            assertTrue(fixture.client.isPendingAuthorizationCallback(serverName, redirect))
            assertEquals(externalConfiguration, configFile.readText())

            val completion = async { runCatching { fixture.client.completeAuthorization(serverName, redirect) } }
            respondToExchange(fixture.exchanges.receive(), "late-access")
            val result = completion.await()
            assertNull(result.getOrNull())
            val failure = result.exceptionOrNull()
            assertTrue(failure is McpOAuthFlowException)
            assertEquals(McpOAuthErrorKind.INVALID_RESPONSE, (failure as McpOAuthFlowException).kind)
            assertEquals(externalConfiguration, configFile.readText())
        }
    }

    @Test
    fun revokeWriteFailure_preservesInFlightCallbackAndPersistedAuthorization() = runTest {
        val fixture = AuthorizationFixture()
        val initialRedirect = fixture.begin()
        val initialCompletion = async { fixture.client.completeAuthorization(serverName, initialRedirect) }
        respondToExchange(fixture.exchanges.receive(), "active-access")
        assertEquals("active-access", initialCompletion.await().accessToken)
        val redirect = fixture.begin()
        val completion = async { runCatching { fixture.client.completeAuthorization(serverName, redirect) } }
        val exchange = fixture.exchanges.receive()
        val configFile = fixture.configFile(fixture.scope, fixture.workspacePath)
        val original = configFile.readText()
        val backup = File(configFile.parentFile, "mcp.saved.json")
        assertEquals("active-access", fixture.entry.server.oauth?.accessToken)
        mockkStatic("com.aharou.core.util.SafeFileWriteKt")
        try {
            every { configFile.writeTextSafely(any(), any()) } answers {
                assertTrue(configFile.renameTo(backup))
                assertTrue(configFile.mkdir())
                val blocker = File(configFile, "blocker").apply { writeText("block") }
                try {
                    callOriginal().also { assertFalse("The real file write must fail", it) }
                } finally {
                    assertTrue(blocker.delete())
                    assertTrue(configFile.delete())
                    assertTrue(backup.renameTo(configFile))
                }
            }
            val failed = runCatching { fixture.client.revoke(serverName, fixture.scope) }.exceptionOrNull()
            assertTrue(failed is McpOAuthFlowException)
            assertEquals(McpOAuthErrorKind.TOKEN_EXCHANGE_FAILED, (failed as McpOAuthFlowException).kind)
            verify(exactly = 1) { configFile.writeTextSafely(any(), any()) }
            assertEquals(original, configFile.readText())
            assertEquals("active-access", fixture.entry.server.oauth?.accessToken)
        } finally {
            unmockkStatic("com.aharou.core.util.SafeFileWriteKt")
        }

        respondToExchange(exchange, "retained-access")
        assertEquals("retained-access", completion.await().getOrThrow().accessToken)
        assertEquals("retained-access", fixture.entry.server.oauth?.accessToken)
    }

    @Test
    fun beginWriteFailure_preservesPriorCallbackAndPersistedConfiguration() = runTest {
        val fixture = AuthorizationFixture()
        val redirect = fixture.begin()
        val configFile = fixture.configFile(fixture.scope, fixture.workspacePath)
        val original = configFile.readText()
        val backup = File(configFile.parentFile, "mcp.saved.json")
        mockkStatic("com.aharou.core.util.SafeFileWriteKt")
        try {
            every { configFile.writeTextSafely(any(), any()) } answers {
                assertTrue(configFile.renameTo(backup))
                assertTrue(configFile.mkdir())
                val blocker = File(configFile, "blocker").apply { writeText("block") }
                try {
                    callOriginal().also { assertFalse("The real file write must fail", it) }
                } finally {
                    assertTrue(blocker.delete())
                    assertTrue(configFile.delete())
                    assertTrue(backup.renameTo(configFile))
                }
            }
            val failed = runCatching { fixture.begin(clientId = "next-client-id") }.exceptionOrNull()
            assertTrue(failed is McpOAuthFlowException)
            assertEquals(McpOAuthErrorKind.TOKEN_EXCHANGE_FAILED, (failed as McpOAuthFlowException).kind)
            verify(exactly = 1) { configFile.writeTextSafely(any(), any()) }
            assertEquals(original, configFile.readText())
            assertTrue(fixture.client.isPendingAuthorizationCallback(serverName, redirect))
        } finally {
            unmockkStatic("com.aharou.core.util.SafeFileWriteKt")
        }

        val completion = async { fixture.client.completeAuthorization(serverName, redirect) }
        respondToExchange(fixture.exchanges.receive(), "prior-access")
        assertEquals("prior-access", completion.await().accessToken)
        assertEquals("prior-access", fixture.entry.server.oauth?.accessToken)
    }

    @Test
    fun cancelledCodeExchange_cancelsCallAndKeepsCallbackConsumed() = runTest {
        val fixture = AuthorizationFixture()
        val redirect = fixture.begin()
        val completion = async { fixture.client.completeAuthorization(serverName, redirect) }
        val (_, call, _) = fixture.codeExchange.await()
        completion.cancelAndJoin()

        verify(exactly = 1) { call.cancel() }
        assertFalse(fixture.client.isPendingAuthorizationCallback(serverName, redirect))
        val failure = runCatching { fixture.client.completeAuthorization(serverName, redirect) }.exceptionOrNull()
        assertTrue(failure is McpOAuthFlowException)
        assertEquals(McpOAuthErrorKind.INVALID_RESPONSE, (failure as McpOAuthFlowException).kind)
        assertEquals("", fixture.entry.server.oauth?.accessToken)
    }

    private inner class AuthorizationFixture {
        val scope = McpScope.PROJECT
        private val globalDirectory = temporaryFolder.newFolder()
        var workspacePath = temporaryFolder.newFolder().absolutePath
        val otherWorkspacePath = temporaryFolder.newFolder().absolutePath
        private val initialServer = McpServerConfig(
            name = serverName,
            url = "https://resource.example/mcp",
            oauth = McpOAuthConfig(
                clientId = "client-id",
                authorizationEndpoint = "https://auth.example/authorize",
                tokenEndpoint = "https://auth.example/token",
                redirectUri = MCP_OAUTH_CUSTOM_SCHEME_REDIRECT
            )
        )
        private val repository: McpConfigRepository
        val entry: McpServerEntry
            get() = McpServerEntry(repository.parse(configFile(scope, workspacePath).readText()).single(), scope)
        val codeExchange = CompletableDeferred<Triple<Request, Call, Callback>>()
        val exchanges = Channel<Triple<Request, Call, Callback>>(Channel.UNLIMITED)
        val client: McpOAuthClient

        init {
            mockkObject(KeystoreCipher)
            every { KeystoreCipher.encryptString(any()) } answers { firstArg() }
            every { KeystoreCipher.decryptString(any()) } answers { firstArg() }
            every { KeystoreCipher.isEncryptedString(any()) } returns false

            val installer = mockk<ContainerInstaller>()
            every { installer.aharouDir } returns globalDirectory
            val workspace = mockk<WorkspaceRepository>()
            every { workspace.currentPath() } answers { workspacePath }
            val executionMode = mockk<ExecutionModeHolder>()
            every { executionMode.currentMode() } returns ExecutionMode.LOCAL_PROOT
            val root = ProjectAharouRoot(workspace, executionMode, installer, mockk(relaxed = true))
            val changes = mockk<FileChangeHub>()
            every { changes.watchAicode() } returns emptyFlow<FileChangeBatch>()
            every { changes.watchWorkspace(any()) } returns emptyFlow<FileChangeBatch>()
            repository = McpConfigRepository(installer, workspace, root, changes)
            for (file in listOf(
                configFile(McpScope.GLOBAL, workspacePath),
                configFile(scope, workspacePath),
                configFile(scope, otherWorkspacePath)
            )) {
                val parent = requireNotNull(file.parentFile)
                check(parent.isDirectory || parent.mkdirs())
                file.writeText(repository.serialize(listOf(initialServer)))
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
                        val exchange = Triple(request, call, callback)
                        codeExchange.complete(exchange)
                        check(exchanges.trySend(exchange).isSuccess)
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

        fun configFile(scope: McpScope, path: String): File =
            if (scope == McpScope.GLOBAL) File(globalDirectory, "mcp.json") else File(path, ".aharou/mcp.json")

        fun readOAuth(scope: McpScope, path: String): McpOAuthConfig =
            requireNotNull(repository.parse(configFile(scope, path).readText()).single().oauth)

        fun replaceOAuthOnDisk(oauth: McpOAuthConfig?) {
            val file = configFile(scope, workspacePath)
            val current = repository.parse(file.readText()).single()
            file.writeText(repository.serialize(listOf(current.copy(oauth = oauth))))
        }

        suspend fun begin(scope: McpScope = this.scope, clientId: String = "client-id"): String {
            val result = client.beginAuthorization(
                serverName, scope, "https://resource.example/mcp", clientId, "", MCP_OAUTH_CUSTOM_SCHEME_REDIRECT
            ) as McpOAuthClient.BeginResult.AuthUrl
            return Uri.parse(MCP_OAUTH_CUSTOM_SCHEME_REDIRECT).buildUpon()
                .appendQueryParameter("code", "authorization-code")
                .appendQueryParameter("state", requireNotNull(result.url.toHttpUrl().queryParameter("state")))
                .build().toString()
        }
    }

    private fun respondToExchange(exchange: Triple<Request, Call, Callback>, accessToken: String) {
        val (request, call, callback) = exchange
        callback.onResponse(
            call,
            jsonResponse(
                request,
                """{"access_token":"$accessToken","refresh_token":"valid-refresh","expires_in":3600}"""
            )
        )
    }

    private fun jsonResponse(request: Request, body: String): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()
}
