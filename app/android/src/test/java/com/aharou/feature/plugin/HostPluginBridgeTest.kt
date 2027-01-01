package com.aharou.feature.plugin

import android.content.Context
import com.aharou.feature.plugin.runtime.HostPluginBridge
import com.aharou.feature.plugin.runtime.HostPluginTool
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.permission.TaintTracker
import com.aharou.feature.agent.domain.permission.PermissionChoice
import com.aharou.feature.agent.domain.tool.PendingPermissionBatch
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ToolPermissionManager
import com.aharou.feature.agent.domain.tool.ToolPermissionPolicy
import com.aharou.feature.agent.domain.tool.ToolRegistry
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aharou.feature.workspace.domain.FileAccessProvider
import dagger.Lazy
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import com.aharou.core.config.ConfigCollection
import com.aharou.core.config.ConfigRegistry
import com.aharou.core.config.ConfigValue
import com.aharou.core.util.FileLogger
import com.aharou.feature.plugin.data.ConfigPluginFields
import com.aharou.feature.plugin.data.PluginRecord
import com.aharou.feature.plugin.data.PluginRecordStore
import com.aharou.feature.plugin.domain.PluginManager
import com.aharou.feature.plugin.domain.model.HostRuntimeSpec
import com.aharou.feature.plugin.domain.model.PluginManifest
import com.aharou.feature.plugin.runtime.HostPluginCompiler
import com.aharou.feature.plugin.runtime.HostPluginLoader
import com.aharou.feature.plugin.runtime.HostPluginRuntime
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.container.LinuxContainerEngine
import com.aharou.feature.agent.domain.container.RuntimeProcessRecord
import com.aharou.feature.agent.domain.container.RuntimeProcessStore
import com.aharou.plugin.api.AharouPlugin
import com.aharou.plugin.api.PluginHost
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HostPluginBridgeTest {
    @get:Rule val temp = TemporaryFolder()
    private val registry = ToolRegistry()
    private val policy = mockk<ToolPermissionPolicyEngine>()
    private val bridge =
        HostPluginBridge(
            mockk<Context>(),
            Lazy {
                registry
            },
            policy,
            ToolPermissionManager(),
            mockk(),
            mockk()
        )

    @Test fun closingHostRevokesItsReflectionHandlesAndNoOtherHost() {
        val one = bridge.createHost(temp.root) { null }
        val two = bridge.createHost(temp.root) { null }
        val handle = one.call("reflect.class", "{\"name\":\"java.lang.StringBuilder\"}")
        val args = "{\"target\":$handle}"
        assertTrue(runCatching { two.call("reflect.new", args) }.isFailure)
        assertTrue(one.call("reflect.new", args).contains("handle"))
        one.close()
        assertTrue(runCatching { one.call("reflect.new", args) }.isFailure)
        assertTrue(two.call("reflect.class", "{\"name\":\"java.lang.StringBuilder\"}").contains("handle"))
    }

    @Test fun hostFileOperationsUseRealPersistentDataDirectory() {
        val host = bridge.createHost(temp.root) { null }
        host.call("file.write", "{\"path\":\"hello.txt\",\"content\":\"fixture\"}")
        assertEquals("\"fixture\"", host.call("file.read", "{\"path\":\"hello.txt\"}"))
        assertTrue(java.io.File(host.dataDirectory(), "hello.txt").isFile)
    }

    @Test fun taintedAutoModeStillRequiresPluginEgressApproval() {
        okhttp3.mockwebserver.MockWebServer().use { server ->
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("must-not-send"))
            val sessionId = "tainted-auto-plugin-egress"
            TaintTracker.taint(sessionId)
            try {
                val permissions = mockk<ToolPermissionManager>()
                coEvery { permissions.awaitBatchApproval(any()) } coAnswers {
                    firstArg<PendingPermissionBatch>().items.associate { it.id to PermissionChoice.REJECT }
                }
                val invocation = AgentContext(null, null, temp.root.path, null, sessionId = sessionId,
                    mode = AgentMode.AUTO)
                val fixtureDns = object : okhttp3.Dns {
                    override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByName("127.0.0.1"))
                }
                val host = HostPluginBridge(mockk<Context>(), Lazy { registry }, policy, permissions, mockk(), mockk(),
                    pluginTestHttpClient(), fixtureDns).createHost(temp.root, setOf("NETWORK"), scoped = true) {
                    invocation
                }

                val failure = runCatching {
                    host.call("network.request", """{"url":"${server.url("/blocked")}"}""")
                }.exceptionOrNull()
                assertTrue(failure.toString(), failure.toString().contains("PLUGIN_NETWORK_EGRESS_DENIED"))
                coVerify(exactly = 1) { permissions.awaitBatchApproval(any()) }
                assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
            } finally {
                TaintTracker.clear(sessionId)
            }
        }
    }

    @Test fun workspaceFileReadTaintsSessionAndRequiresPluginEgressApproval() {
        val workspace = temp.newFolder("workspace")
        val fixture = File(workspace, "fixture.txt").apply { writeText("fixture") }
        val workspaceFiles = mockk<FileAccessProvider>()
        every { workspaceFiles.readFile(fixture.name) } answers { fixture.readText() }
        val fileAccess = mockk<FileAccessProvider>()
        every { fileAccess.forWorkspace(workspace.path) } returns workspaceFiles
        val sessionId = java.util.UUID.randomUUID().toString()
        val invocation = AgentContext(null, null, workspace.path, null, sessionId = sessionId, mode = AgentMode.AUTO)

        try {
            assertPluginEgressRejected(invocation, setOf("WORKSPACE_READ", "NETWORK"), fileAccess) { host ->
                assertFalse(TaintTracker.isTainted(sessionId))
                assertEquals("\"fixture\"", host.call("file.read", """{"path":"fixture.txt"}"""))
                assertTrue(TaintTracker.isTainted(sessionId))
            }
        } finally {
            TaintTracker.clear(sessionId)
        }
    }

    @Test fun pluginDataFileReadTaintsSessionAndRequiresPluginEgressApproval() {
        val sessionId = java.util.UUID.randomUUID().toString()
        val invocation = AgentContext(null, null, temp.root.path, null, sessionId = sessionId, mode = AgentMode.AUTO)

        try {
            assertPluginEgressRejected(invocation, setOf("FILE_DATA_READ", "NETWORK"), mockk()) { host ->
                File(host.dataDirectory(), "fixture.txt").writeText("fixture")
                assertFalse(TaintTracker.isTainted(sessionId))
                assertEquals("\"fixture\"", host.call("file.read", """{"path":"fixture.txt"}"""))
                assertTrue(TaintTracker.isTainted(sessionId))
            }
        } finally {
            TaintTracker.clear(sessionId)
        }
    }

    @Test fun contextlessFileReadRequiresApprovalForLaterAllowlistedEgress() {
        okhttp3.mockwebserver.MockWebServer().use { server ->
            val loopback = java.net.InetAddress.getLoopbackAddress()
            server.start(loopback, 0)
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("must-not-send"))
            val sessionId = java.util.UUID.randomUUID().toString()
            assertFalse(TaintTracker.isTainted(sessionId))
            val permissions = mockk<ToolPermissionManager>()
            coEvery { permissions.awaitBatchApproval(any()) } coAnswers {
                firstArg<PendingPermissionBatch>().items.associate { it.id to PermissionChoice.REJECT }
            }
            val fixtureDns = object : okhttp3.Dns {
                override fun lookup(hostname: String) = listOf(loopback)
            }
            var invocation: AgentContext? = null
            val host = HostPluginBridge(mockk<Context>(), Lazy { registry }, policy, permissions, mockk(), mockk(),
                pluginTestHttpClient(), fixtureDns).createHost(temp.root, setOf("FILE_DATA_READ", "NETWORK"),
                scoped = true) { invocation }

            try {
                File(host.dataDirectory(), "fixture.txt").writeText("fixture")
                assertEquals("\"fixture\"", host.call("file.read", """{"path":"fixture.txt"}"""))
                invocation = AgentContext(null, null, temp.root.path, null, sessionId = sessionId, mode = AgentMode.AUTO)

                repeat(2) {
                    val failure = runCatching {
                        host.call("network.request", """{"url":"http://github.com:${server.port}/blocked"}""")
                    }.exceptionOrNull()
                    assertEquals("PLUGIN_NETWORK_EGRESS_DENIED", failure?.message)
                }
                coVerify(exactly = 2) { permissions.awaitBatchApproval(any()) }
                assertFalse(TaintTracker.isTainted(sessionId))
                assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
            } finally {
                TaintTracker.clear(sessionId)
                host.close()
            }
        }
    }

    @Test fun fileReadInOneSessionRequiresApprovalForLaterCleanSessionEgress() {
        okhttp3.mockwebserver.MockWebServer().use { server ->
            val loopback = java.net.InetAddress.getLoopbackAddress()
            server.start(loopback, 0)
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("must-not-send"))
            val firstSession = java.util.UUID.randomUUID().toString()
            val secondSession = java.util.UUID.randomUUID().toString()
            val permissions = mockk<ToolPermissionManager>()
            coEvery { permissions.awaitBatchApproval(any()) } coAnswers {
                firstArg<PendingPermissionBatch>().items.associate { it.id to PermissionChoice.REJECT }
            }
            val fixtureDns = object : okhttp3.Dns {
                override fun lookup(hostname: String) = listOf(loopback)
            }
            var invocation: AgentContext? = AgentContext(null, null, temp.root.path, null,
                sessionId = firstSession, mode = AgentMode.AUTO)
            val host = HostPluginBridge(mockk<Context>(), Lazy { registry }, policy, permissions, mockk(), mockk(),
                pluginTestHttpClient(), fixtureDns).createHost(temp.root, setOf("FILE_DATA_READ", "NETWORK"),
                scoped = true) { invocation }

            try {
                File(host.dataDirectory(), "fixture.txt").writeText("fixture")
                assertEquals("\"fixture\"", host.call("file.read", """{"path":"fixture.txt"}"""))
                assertTrue(TaintTracker.isTainted(firstSession))
                assertFalse(TaintTracker.isTainted(secondSession))
                invocation = AgentContext(null, null, temp.root.path, null,
                    sessionId = secondSession, mode = AgentMode.AUTO)

                val failure = runCatching {
                    host.call("network.request", """{"url":"http://github.com:${server.port}/blocked"}""")
                }.exceptionOrNull()
                assertEquals("PLUGIN_NETWORK_EGRESS_DENIED", failure?.message)
                coVerify(exactly = 1) { permissions.awaitBatchApproval(any()) }
                assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
            } finally {
                TaintTracker.clear(firstSession)
                TaintTracker.clear(secondSession)
                host.close()
            }
        }
    }

    @Test fun absentOrBlankSessionIsHardDeniedBeforePluginEgressApproval() {
        for (sessionId in listOf(null, "", " ")) {
            val invocation = AgentContext(null, null, temp.root.path, null, sessionId = sessionId, mode = AgentMode.AUTO)
            assertPluginEgressRejected(
                invocation,
                setOf("NETWORK"),
                mockk(),
                expectApproval = false,
                expectedError = "PLUGIN_NETWORK_SESSION_REQUIRED"
            )
        }
    }

    @Test fun allowlistedPluginEgressRemainsAllowedForTaintedSession() {
        okhttp3.mockwebserver.MockWebServer().use { server ->
            val loopback = java.net.InetAddress.getLoopbackAddress()
            server.start(loopback, 0)
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("allowed"))
            val sessionId = java.util.UUID.randomUUID().toString()
            TaintTracker.taint(sessionId)
            try {
                val permissions = mockk<ToolPermissionManager>()
                val dns = object : okhttp3.Dns {
                    override fun lookup(hostname: String) = listOf(loopback)
                }
                val invocation = AgentContext(null, null, temp.root.path, null,
                    sessionId = sessionId, mode = AgentMode.AUTO)
                val host = HostPluginBridge(mockk<Context>(), Lazy { registry }, policy, permissions, mockk(), mockk(),
                    pluginTestHttpClient(), dns).createHost(temp.root, setOf("NETWORK"), scoped = true) { invocation }

                val result = Json.parseToJsonElement(host.call("network.request",
                    """{"url":"http://github.com:${server.port}/allowed"}""")).jsonObject
                assertEquals("allowed", result.getValue("body").jsonPrimitive.content)
                coVerify(exactly = 0) { permissions.awaitBatchApproval(any()) }
            } finally {
                TaintTracker.clear(sessionId)
            }
        }
    }

    @Test fun allowlistedPluginEgressIsHardDeniedWhenSessionIsUnknown() {
        val invocation = AgentContext(null, null, temp.root.path, null, sessionId = null, mode = AgentMode.AUTO)
        assertPluginEgressRejected(
            invocation,
            setOf("NETWORK"),
            mockk(),
            requestUrl = { "http://github.com:${it.port}/blocked" },
            expectApproval = false,
            expectedError = "PLUGIN_NETWORK_SESSION_REQUIRED"
        )
    }

    @Test fun allowlistedPluginEgressRequiresApprovalForHostOverride() {
        val invocation = AgentContext(null, null, temp.root.path, null,
            sessionId = java.util.UUID.randomUUID().toString(), mode = AgentMode.AUTO)
        assertPluginEgressRejected(invocation, setOf("NETWORK"), mockk(),
            requestUrl = { "http://github.com:${it.port}/blocked" },
            hostHeaders = listOf("Host" to "first.example", "hOsT" to " override.example "))
    }

    private fun assertPluginEgressRejected(
        invocation: AgentContext,
        capabilities: Set<String>,
        fileAccess: FileAccessProvider,
        requestUrl: ((okhttp3.mockwebserver.MockWebServer) -> String)? = null,
        hostHeaders: List<Pair<String, String>> = emptyList(),
        expectApproval: Boolean = true,
        expectedError: String = "PLUGIN_NETWORK_EGRESS_DENIED",
        beforeRequest: (PluginHost) -> Unit = {},
    ) {
        okhttp3.mockwebserver.MockWebServer().use { server ->
            val loopback = java.net.InetAddress.getLoopbackAddress()
            server.start(loopback, 0)
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("fixture"))
            val permissions = mockk<ToolPermissionManager>()
            val approval = slot<PendingPermissionBatch>()
            coEvery { permissions.awaitBatchApproval(any()) } coAnswers {
                firstArg<PendingPermissionBatch>().items.associate { it.id to PermissionChoice.REJECT }
            }
            val fixtureDns = object : okhttp3.Dns {
                override fun lookup(hostname: String) = listOf(loopback)
            }
            val host = HostPluginBridge(mockk<Context>(), Lazy { registry }, policy, permissions, fileAccess, mockk(),
                pluginTestHttpClient(), fixtureDns).createHost(temp.root, capabilities, scoped = true) { invocation }

            beforeRequest(host)
            val rawUrl = requestUrl?.invoke(server) ?: server.url("/blocked").toString()
            val requestHost = java.net.URI(rawUrl).host
            val failure = runCatching {
                val args = buildJsonObject {
                    put("url", rawUrl)
                    if (hostHeaders.isNotEmpty()) {
                        put("headers", buildJsonObject {
                            hostHeaders.forEach { (name, value) -> put(name, value) }
                        })
                    }
                }
                host.call("network.request", args.toString())
            }.exceptionOrNull()
            assertEquals(expectedError, failure?.message)
            if (expectApproval) {
                coVerify(exactly = 1) { permissions.awaitBatchApproval(capture(approval)) }
                assertEquals(invocation.sessionId.orEmpty(), approval.captured.sessionId)
                if (hostHeaders.isNotEmpty()) {
                    val summary = approval.captured.items.single().summary
                    assertTrue(summary.contains(requestHost))
                    assertTrue(summary.contains("HTTP Host: ${hostHeaders.last().second.trim()}"))
                    assertFalse(summary.contains(hostHeaders.first().second))
                }
                if (invocation.sessionId.isNullOrBlank()) {
                    assertTrue(approval.captured.items.single().details.contains("会话污点未知"))
                    assertFalse(approval.captured.items.single().details.contains("已读取私密数据"))
                }
            } else {
                coVerify(exactly = 0) { permissions.awaitBatchApproval(any()) }
            }
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test fun scopedNetworkOperationRequiresExplicitCapabilityGrant() {
        okhttp3.mockwebserver.MockWebServer().use { server ->
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("provider-response"))
            val client = pluginTestHttpClient()
            val invocation = AgentContext(null, null, temp.root.path, null, sessionId = "network-test")
            val denied = HostPluginBridge(mockk<Context>(), Lazy { registry }, policy,
                ToolPermissionManager(), mockk(), mockk(), client).createHost(temp.root,
                emptySet(), scoped = true) { invocation }
            assertTrue(runCatching { denied.call("network.request", """{"url":"${server.url("/denied")}"}""") }
                .exceptionOrNull()?.message.orEmpty().contains("PLUGIN_CAPABILITY_DENIED:NETWORK"))
            val fixtureDns = object : okhttp3.Dns {
                override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByName("127.0.0.1"))
            }
            val allowed = HostPluginBridge(mockk<Context>(), Lazy { registry }, policy,
                ToolPermissionManager(), mockk(), mockk(), client, fixtureDns).createHost(temp.root,
                setOf("NETWORK"), scoped = true) { invocation }
            val result = Json.parseToJsonElement(allowed.call("network.request",
                """{"url":"${server.url("/allowed")}","method":"GET"}""")).jsonObject
            assertEquals("provider-response", result.getValue("body").jsonPrimitive.content)
            assertEquals("/allowed", server.takeRequest().path)
        }
    }

    @Test fun pluginNetworkRequestRejectsProxyRoutesBeforeDnsGuardCanBeBypassed() {
        okhttp3.mockwebserver.MockWebServer().use { target ->
            okhttp3.mockwebserver.MockWebServer().use { proxyServer ->
                val proxy = java.net.Proxy(java.net.Proxy.Type.HTTP,
                    java.net.InetSocketAddress("127.0.0.1", proxyServer.port))
                val guardedDns = object : okhttp3.Dns {
                    override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByName("127.0.0.1"))
                }
                val invocation = AgentContext(null, null, temp.root.path, null, sessionId = "proxy-test")
                fun host(client: okhttp3.OkHttpClient) = HostPluginBridge(mockk<Context>(), Lazy { registry }, policy,
                    ToolPermissionManager(), mockk(), mockk(), client, guardedDns).createHost(temp.root,
                    setOf("NETWORK"), scoped = true) { invocation }
                val targetUrl = "http://plugin.test:${target.port}/proxy-bypass"
                val proxiedClient = pluginTestHttpClient().newBuilder().proxy(proxy).build()
                target.enqueue(okhttp3.mockwebserver.MockResponse().setBody("target-response"))
                val direct = com.aharou.feature.plugin.runtime.pluginNetworkClient(proxiedClient, guardedDns)
                val directResponse = direct.newCall(
                    okhttp3.Request.Builder().url(targetUrl).build()
                ).execute().use {
                    it.body!!.string()
                }
                assertEquals("target-response", directResponse)
                assertEquals("/proxy-bypass", target.takeRequest(1, TimeUnit.SECONDS)?.path)
                assertNull("derived plugin client must not contact configured proxy",
                    proxyServer.takeRequest(100, TimeUnit.MILLISECONDS))
                val explicitFailure = runCatching {
                    host(proxiedClient).call("network.request", """{"url":"$targetUrl"}""")
                }.exceptionOrNull()
                assertTrue(
                    explicitFailure.toString(),
                    explicitFailure.toString().contains("PLUGIN_NETWORK_PROXY_UNSUPPORTED")
                )
                assertEquals("non-plugin base client retains its proxy", proxy, proxiedClient.proxy)

                val selector = object : java.net.ProxySelector() {
                    override fun select(uri: java.net.URI): List<java.net.Proxy> = listOf(proxy)
                    override fun connectFailed(
                        uri: java.net.URI,
                        sa: java.net.SocketAddress,
                        ioe: java.io.IOException
                    ) = Unit
                }
                val selectorClient = pluginTestHttpClient().newBuilder().proxySelector(selector).build()
                val selectorFailure = runCatching {
                    host(selectorClient).call("network.request", """{"url":"$targetUrl"}""")
                }.exceptionOrNull()
                assertTrue(
                    selectorFailure.toString(),
                    selectorFailure.toString().contains("PLUGIN_NETWORK_PROXY_UNSUPPORTED")
                )
                assertNull(
                    "plugin request must not reach configured proxy",
                    proxyServer.takeRequest(100, TimeUnit.MILLISECONDS)
                )
                assertNull("blocked proxy route must not reach target", target.takeRequest(100, TimeUnit.MILLISECONDS))
            }
        }
    }

    @Test fun pluginNetworkDnsRejectsLoopbackPrivateAndSpecialAddresses() {
        val denied = listOf(
            "127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "100.64.0.1",
            "169.254.1.1", "0.0.0.0", "224.0.0.1", "192.0.2.1", "198.18.0.1",
            "::1", "fc00::1", "fe80::1", "ff02::1", "2001:db8::1", "::ffff:127.0.0.1",
        )
        denied.forEach { address ->
            val dns = com.aharou.feature.plugin.runtime.PluginNetworkDns {
                listOf(java.net.InetAddress.getByName(address))
            }
            assertTrue("$address must be denied", runCatching { dns.lookup("plugin.invalid") }.isFailure)
        }
        val publicDns = com.aharou.feature.plugin.runtime.PluginNetworkDns {
            listOf(java.net.InetAddress.getByName("8.8.8.8"))
        }
        assertEquals("8.8.8.8", publicDns.lookup("plugin.invalid").single().hostAddress)
    }

    @Test fun pluginNetworkDisablesRedirectAndDoesNotForwardAuthorizationHeader() {
        okhttp3.mockwebserver.MockWebServer().use { server ->
            server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(302)
                .addHeader("Location", "http://127.0.0.1:${server.port}/second"))
            val client = pluginTestHttpClient()
            val localFixtureDns = object : okhttp3.Dns {
                override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByName("127.0.0.1"))
            }
            val invocation = AgentContext(null, null, temp.root.path, null, sessionId = "redirect-test")
            val host = HostPluginBridge(mockk<Context>(), Lazy { registry }, policy,
                ToolPermissionManager(), mockk(), mockk(), client, localFixtureDns).createHost(temp.root,
                setOf("NETWORK"), scoped = true) { invocation }
            val response = Json.parseToJsonElement(host.call("network.request",
                """{"url":"${server.url("/first")}","headers":{"Authorization":"secret-fixture"}}""")).jsonObject
            assertEquals(302, response.getValue("status").jsonPrimitive.int)
            assertEquals("/first", server.takeRequest().path)
            assertNull("redirect target must never be requested", server.takeRequest(100, TimeUnit.MILLISECONDS))
            val hardened = com.aharou.feature.plugin.runtime.pluginNetworkClient(client, localFixtureDns)
            assertFalse(hardened.followRedirects)
            assertFalse(hardened.followSslRedirects)
            assertTrue(hardened.callTimeoutMillis in 1..30_000)
            assertTrue(hardened.connectTimeoutMillis in 1..30_000)
            assertTrue(hardened.readTimeoutMillis in 1..30_000)
        }
    }

    @Test fun pluginNetworkCallUsesFiniteTimeoutAndCancellationCancelsCall() = runBlocking {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.enqueue(okhttp3.mockwebserver.MockResponse().setHeadersDelay(500, TimeUnit.MILLISECONDS).setBody("late"))
        server.start()
        try {
            val call = pluginTestHttpClient().newCall(okhttp3.Request.Builder().url(server.url("/cancel")).build())
            val job = launch(Dispatchers.IO) {
                com.aharou.feature.plugin.runtime.awaitPluginResponse(call)
            }
            val received = withContext(Dispatchers.IO) { server.takeRequest(2, TimeUnit.SECONDS) }
            assertNotNull("request should start before cancellation", received)
            job.cancelAndJoin()
            withTimeout(2_000) {
                while (!call.isCanceled()) delay(1)
            }
            assertTrue("cancelled coroutine must cancel its OkHttp call", call.isCanceled())
            assertTrue("plugin call timeout must be finite and <= 30s",
                com.aharou.feature.plugin.runtime.PLUGIN_NETWORK_CALL_TIMEOUT_MILLIS in 1L..30_000L)
        } finally {
            server.shutdown()
        }
    }

    @Test fun declaredPluginCapabilitiesFilterOperationsAndConfineFileAccessToData() {
        val host = bridge.createHost(temp.root, setOf("FILE_DATA_READ"), scoped = true) { null }
        val operations = Json.parseToJsonElement(host.call("host.capabilities", "{}")).jsonObject
            .getValue("operations").jsonArray.map { it.jsonPrimitive.content }.toSet()
        assertTrue("file.read" in operations)
        assertFalse("file.write" in operations)
        assertTrue(runCatching {
            host.call("file.write", """{"path":"denied.txt","content":"x"}""")
        }.exceptionOrNull()?.message.orEmpty().contains("PLUGIN_CAPABILITY_DENIED:FILE_DATA_WRITE"))
        assertTrue(runCatching {
            host.call("file.read", """{"path":"/etc/passwd"}""")
        }.isFailure)
    }

    @Test fun hostCapabilitiesReportsActualSdkAndSupportedOperations() {
        val host = bridge.createHost(temp.root) { null }
        val capabilities = Json.parseToJsonElement(host.call("host.capabilities", "{}")).jsonObject
        assertEquals(host.apiVersion(), capabilities.getValue("apiVersion").jsonPrimitive.int)
        val operations = capabilities.getValue("operations").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(setOf("host.capabilities", "file.read", "file.write", "log",
            "tool.list", "tool.describe", "tool.invoke", "config.get", "config.set", "network.request",
            "reflect.context", "reflect.class", "reflect.new", "reflect.invoke",
            "reflect.get", "reflect.set", "reflect.release"), operations.toSet())
        assertEquals(operations.size, operations.toSet().size)
    }

    @Test fun missingContextDoesNotExposeRegisteredTools() {
        val hidden = mockk<AgentTool>()
        every { hidden.name } returns "restricted"
        registry.register(hidden.name, hidden)
        val host = bridge.createHost(temp.root) { null }
        assertEquals(JsonArray(emptyList()), Json.parseToJsonElement(host.call("tool.list", "{}")))
        val failure = runCatching { host.call("tool.describe", """{"name":"restricted"}""") }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure!!.message.orEmpty().contains("not available"))
        verify(exactly = 0) { hidden.toJsonSchema() }
        coVerify(exactly = 0) { hidden.executeWithContext(any(), any()) }
        coVerify(exactly = 0) { policy.evaluate(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun discoveryUsesOnlyTheCurrentInvocationSnapshot() {
        val context = AgentContext(null, null, temp.root.path, null, sessionId = "discovery")
        val otherContext = context.copy(inputMessageId = "other-turn")
        val visible = mockk<AgentTool>()
        every { visible.name } returns "visible"
        every { visible.description } returns "Visible in this invocation"
        every { visible.toJsonSchema() } returns mapOf("type" to "object", "properties" to emptyMap<String, Any>())
        val hidden = mockk<AgentTool>()
        every { hidden.name } returns "restricted"
        registry.register(hidden.name, hidden)
        registry.bindDiscoveryTools(listOf(hidden), otherContext)
        registry.bindDiscoveryTools(listOf(visible), context)
        var active: AgentContext? = context
        val host = bridge.createHost(temp.root) { active }
        val listed = Json.parseToJsonElement(host.call("tool.list", "{}")).jsonArray
        assertEquals(listOf("visible"), listed.map { it.jsonObject.getValue("name").jsonPrimitive.content })
        assertEquals(listed.single(), Json.parseToJsonElement(host.call("tool.describe", """{"name":"visible"}""")))
        for (name in listOf("restricted", "missing")) {
            val failure = runCatching { host.call("tool.describe", """{"name":"$name"}""") }.exceptionOrNull()
            assertNotNull(failure)
            assertTrue(failure!!.message.orEmpty().contains("not available"))
        }
        assertTrue(host.call("tool.invoke", """{"name":"restricted"}""").contains("TOOL_NOT_ALLOWED"))
        for (unbound in listOf(context.copy(inputMessageId = "next-turn"),
            context.copy(sessionId = "other-session"), context.copy(projectRoot = "${temp.root.path}/other"), null)) {
            active = unbound
            assertEquals(JsonArray(emptyList()), Json.parseToJsonElement(host.call("tool.list", "{}")))
            assertTrue(runCatching { host.call("tool.describe", """{"name":"visible"}""") }.isFailure)
        }
        verify(exactly = 0) { hidden.toJsonSchema() }
        coVerify(exactly = 0) { hidden.executeWithContext(any(), any()) }
        coVerify(exactly = 0) { policy.evaluate(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun discoveryPreservesTheRealToolSchemaIncludingNestedAndNullValues() {
        val context = AgentContext(null, null, temp.root.path, null)
        val metadata = Json.parseToJsonElement("""{
            "description":"Nested schema fixture",
            "inputSchema":{
                "type":"object",
                "properties":{
                    "payload":{"type":"object","properties":{"mode":{"enum":["safe",null],"default":null}},"additionalProperties":false},
                    "entries":{"type":"array","items":{"oneOf":[{"type":"string"},{"type":"integer","minimum":1}]}}
                },
                "required":["payload"],
                "additionalProperties":false,
                "x-fixture":{"nullable":null,"enabled":true,"limit":42}
            }
        }""").jsonObject
        val executions = AtomicInteger()
        val tool = HostPluginTool("schema_fixture", metadata) { _, _ ->
            executions.incrementAndGet()
            "null"
        }
        registry.bindDiscoveryTools(listOf(tool), context)
        val host = bridge.createHost(temp.root) { context }
        val described = Json.parseToJsonElement(host.call("tool.describe", """{"name":"schema_fixture"}""")).jsonObject
        assertEquals("schema_fixture", described.getValue("name").jsonPrimitive.content)
        assertEquals("Nested schema fixture", described.getValue("description").jsonPrimitive.content)
        assertEquals(metadata.getValue("inputSchema"), described.getValue("parameters"))
        assertEquals(JsonArray(listOf(described)), Json.parseToJsonElement(host.call("tool.list", "{}")))
        assertEquals(0, executions.get())
        assertFalse(registry.isActivated(tool.name, context))
        coVerify(exactly = 0) { policy.evaluate(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun closingHostRejectsCapabilitiesAndToolDiscovery() {
        val host = bridge.createHost(temp.root) { null }
        host.close()
        for ((operation, arguments) in listOf("host.capabilities" to "{}", "tool.list" to "{}",
            "tool.describe" to """{"name":"fixture"}""")) {
            val failure = runCatching { host.call(operation, arguments) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals("Plugin host was released", failure!!.message)
        }
    }

    @Test fun missingContextOrRoleSnapshotCannotInvokeGlobalTools() {
        val context = AgentContext(null, null, temp.root.path, null)
        val host = bridge.createHost(temp.root) { context }
        val response = host.call("tool.invoke", "{\"name\":\"Bash\",\"arguments\":{}}")
        assertTrue(response.contains("TOOL_NOT_ALLOWED"))
        val startupHost = bridge.createHost(temp.root) { null }
        assertTrue(runCatching { startupHost.call("tool.invoke", "{\"name\":\"Bash\"}") }.isFailure)
        coVerify(exactly = 0) { policy.evaluate(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun allowedSnapshotStillRunsPermissionPolicyAndContextualTool() {
        val context = AgentContext(null, null, temp.root.path, null)
        val tool = mockk<AgentTool>()
        every { tool.name } returns "fixture"
        every { tool.description } returns "Permission-gated fixture"
        every { tool.toJsonSchema() } returns mapOf("type" to "object")
        every { tool.effectivePermissionPolicy(any()) } returns ToolPermissionPolicy.AUTO_APPROVE
        coEvery { policy.evaluate(any(), any(), any(), any(), any(), any()) } returns
            ToolPermissionPolicyEngine.EvalResult(ToolPermissionPolicyEngine.Verdict.ALLOW, emptyList())
        coEvery { tool.executeWithContext(any(), context) } returns ToolResult.Success(JsonPrimitive("called"))
        registry.bindDiscoveryTools(listOf(tool), context)
        val host = bridge.createHost(temp.root) { context }
        assertEquals("fixture", Json.parseToJsonElement(host.call("tool.list", "{}")).jsonArray.single()
            .jsonObject.getValue("name").jsonPrimitive.content)
        host.call("tool.describe", """{"name":"fixture"}""")
        coVerify(exactly = 0) { policy.evaluate(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { tool.executeWithContext(any(), context) }
        assertTrue(host.call("tool.invoke", "{\"name\":\"fixture\",\"arguments\":{}}").contains("called"))
        coVerify(exactly = 1) { tool.executeWithContext(any(), context) }
        coVerify(exactly = 1) {
            policy.evaluate(
                tool,
                "fixture",
                any(),
                context.mode,
                context.projectRoot,
                context.sessionId
            )
        }
    }
    @Test fun discoveringAToolDoesNotBypassPermissionDenial() {
        val context = AgentContext(null, null, temp.root.path, null)
        val tool = mockk<AgentTool>()
        every { tool.name } returns "denied_fixture"
        every { tool.description } returns "Discoverable but denied"
        every { tool.toJsonSchema() } returns mapOf("type" to "object")
        coEvery { policy.evaluate(any(), any(), any(), any(), any(), any()) } returns
            ToolPermissionPolicyEngine.EvalResult(ToolPermissionPolicyEngine.Verdict.DENY,
                emptyList(), denyReason = "fixture permission denial")
        registry.bindDiscoveryTools(listOf(tool), context)
        val host = bridge.createHost(temp.root) { context }
        assertEquals("denied_fixture", Json.parseToJsonElement(host.call("tool.list", "{}")).jsonArray.single()
            .jsonObject.getValue("name").jsonPrimitive.content)
        host.call("tool.describe", """{"name":"denied_fixture"}""")
        val response = host.call("tool.invoke", """{"name":"denied_fixture","arguments":{}}""")
        assertTrue(response.contains("fixture permission denial"))
        coVerify(exactly = 1) {
            policy.evaluate(
                tool,
                "denied_fixture",
                any(),
                context.mode,
                context.projectRoot,
                context.sessionId
            )
        }
        coVerify(exactly = 0) { tool.executeWithContext(any(), any()) }
    }

    @Test fun selfConfigDisableReloadAndCompileRevokeWithoutWaitingForOwnCallback() = runBlocking {
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } just Runs
        every { FileLogger.d(any(), any()) } just Runs
        every { FileLogger.w(any(), any(), any()) } just Runs
        every { FileLogger.e(any(), any(), any()) } just Runs
        val executor = Executors.newCachedThreadPool { r -> Thread(r, "self-config-fixture").apply { isDaemon = true } }
        try {
            for (action in listOf("disable", "reload", "compile")) {
                val app = mockk<Context>()
                every { app.getString(any()) } returns "fixture field"
                val installer = mockk<ContainerInstaller>()
                val home = temp.newFolder(action)
                every { installer.aharouDir } returns home
                val root = File(home, "plugins/fixture").apply { mkdirs() }
                File(root, "payload").mkdirs()
                File(root, "payload/plugin.js").writeText("fixture")
                val manifest = PluginManifest(id = "fixture", name = "Fixture", version = "1",
                    hostRuntime = HostRuntimeSpec("js", "plugin.js", compileCommand = "fake-compiler"))
                File(root, "manifest.json").writeText(Json.encodeToString(manifest))
                val records = PluginRecordStore(installer)
                records.save(PluginRecord("fixture", "Fixture", "1", 1L, enabled = true))
                val tools = ToolRegistry()
                val loader = mockk<HostPluginLoader>(relaxed = true)
                val compiler = mockk<HostPluginCompiler>()
                lateinit var hostBridge: HostPluginBridge
                val runtime = HostPluginRuntime(loader, Lazy { hostBridge }, Lazy { tools })
                val processes = mockk<RuntimeProcessStore>()
                every { processes.stale() } returns emptyList()
                val manager =
                    PluginManager(
                        mockk<LinuxContainerEngine>(),
                        installer,
                        records,
                        processes,
                        runtime,
                        compiler
                    )
                val configFields = ConfigPluginFields(app, manager, records, mockk(relaxed = true))
                val collection = slot<ConfigCollection>()
                val configRegistry = mockk<ConfigRegistry>()
                every { configRegistry.register(capture(collection)) } just Runs
                configFields.registerInto(configRegistry)
                val leaf = if (action == "compile") "compile" else "enabled"
                val field = collection.captured.fields("fixture").first { it.path == "plugins.fixture.$leaf" }
                val context = AgentContext(null, null, home.path, null)
                val configTool = mockk<AgentTool>()
                every { configTool.name } returns "config"
                every { configTool.effectivePermissionPolicy(any()) } returns ToolPermissionPolicy.AUTO_APPROVE
                coEvery { policy.evaluate(any(), any(), any(), any(), any(), any()) } returns
                    ToolPermissionPolicyEngine.EvalResult(ToolPermissionPolicyEngine.Verdict.ALLOW, emptyList())
                coEvery { configTool.executeWithContext(any(), context) } coAnswers {
                    field.write(ConfigValue.Bool(action != "disable"))
                    ToolResult.Success(JsonNull)
                }
                tools.bindDiscoveryTools(listOf(configTool), context)
                hostBridge = HostPluginBridge(app, Lazy { tools }, policy, ToolPermissionManager(), mockk(), mockk())
                val cleanups = AtomicInteger()
                val cleaned = CompletableDeferred<Unit>()
                every { loader.load(any(), any()) } answers {
                    object : AharouPlugin {
                        private lateinit var host: PluginHost
                        override fun onLoad(host: PluginHost) { this.host = host }
                        override fun toolsJson() =
                            """[{"name":"self","parameters":{"type":"object","properties":{}}}]"""
                        override fun executeTool(name: String, argumentsJson: String, contextJson: String): String {
                            val before = runtime.generations.value["fixture"]
                            // Bounded off-thread wait also makes a regressed monitor implementation fail without
                            // hanging the suite.
                            val response = executor.submit<String> {
                                host.call("config.set",
                                    """{"path":"plugins.fixture.$leaf","value":${action != "disable"}}""")
                            }.get(2, TimeUnit.SECONDS)
                            check(cleanups.get() == 0)
                            check(runtime.generations.value["fixture"] != before)
                            return response
                        }
                        override fun onUnload() { cleanups.incrementAndGet(); cleaned.complete(Unit) }
                    }
                }
                if (action == "compile") {
                    coEvery { compiler.compile(root, manifest) } answers {
                        val stage = File(home, "plugins/.compiled").apply { mkdirs() }
                        File(root, "manifest.json").copyTo(File(stage, "manifest.json"))
                        File(root, "payload").copyRecursively(File(stage, "payload"))
                        stage
                    }
                }
                runtime.load(manifest, root)
                val old = tools.getTool(runtime.toolName("fixture", "self"))!!
                try {
                    if (action == "compile") {
                        every { processes.stale() } returns listOf(
                            RuntimeProcessRecord(42, 7L, "boot", 1L, "plugin:fixture"),
                        )
                        assertEquals("插件正在运行，请先停止后再更新", manager.compile("fixture").exceptionOrNull()?.message)
                        every { processes.stale() } returns emptyList()
                    }
                    val result = withTimeout(4000) { old.executeWithContext(emptyMap(), context) }
                    assertTrue("$action must finish the current tool", result is ToolResult.Success)
                    withTimeout(2000) { cleaned.await() }
                    assertEquals(action != "disable", runtime.isLoaded("fixture"))
                    assertEquals(action != "disable", records.get("fixture")!!.enabled)
                    if (action == "compile") coVerify(exactly = 2) { compiler.compile(root, manifest) }
                } finally { runtime.unload("fixture") }
            }
        } finally { executor.shutdownNow(); unmockkObject(FileLogger) }
    }

    @Test fun pluginLogConsumesBoundedMessageOnlyAfterRedaction() {
        mockkObject(FileLogger)
        val logged = slot<String>()
        every { FileLogger.i("HostPlugin", capture(logged)) } just Runs
        val previous = com.aharou.feature.vault.VaultRedactor.delegate
        com.aharou.feature.vault.VaultRedactor.delegate = {
            it.replace("SENSITIVE_FIXTURE_VALUE", "[REDACTED:FIXTURE]")
        }
        try {
            val message = "plugin loaded SENSITIVE_FIXTURE_VALUE\nAuthorization: Bearer " + "z".repeat(30) + " " +
                "x".repeat(5000)
            val host = bridge.createHost(temp.root) { null }
            host.call("log", buildJsonObject { put("message", message) }.toString())
            assertTrue(logged.captured.contains("plugin loaded"))
            assertTrue(logged.captured.contains("[REDACTED:FIXTURE]"))
            assertFalse(logged.captured.contains("SENSITIVE_FIXTURE_VALUE"))
            assertFalse(logged.captured.contains("z".repeat(30)))
            assertFalse(logged.captured.contains('\n'))
            assertTrue(logged.captured.length <= temp.root.name.length + 2 + 4096)
        } finally {
            com.aharou.feature.vault.VaultRedactor.delegate = previous
            unmockkObject(FileLogger)
        }
    }

}
