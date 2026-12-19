package com.aharou.feature.agent.domain.mcp

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpManagerTest {
    @Test
    fun idleEvictionAppliesOnlyToExpiredNonKeepAliveStdioServers() {
        assertTrue(
            isIdleMcpServerEvictable(
                isStdio = true,
                keepAlive = false,
                hasActiveCalls = false,
                idleMillis = 601_000,
                timeoutMillis = 600_000
            )
        )
        assertFalse(
            isIdleMcpServerEvictable(
                isStdio = false,
                keepAlive = false,
                hasActiveCalls = false,
                idleMillis = 900_000,
                timeoutMillis = 600_000
            )
        )
        assertFalse(
            isIdleMcpServerEvictable(
                isStdio = true,
                keepAlive = true,
                hasActiveCalls = false,
                idleMillis = 900_000,
                timeoutMillis = 600_000
            )
        )
        assertFalse(
            isIdleMcpServerEvictable(
                isStdio = true,
                keepAlive = false,
                hasActiveCalls = true,
                idleMillis = 900_000,
                timeoutMillis = 600_000
            )
        )
        assertFalse(
            isIdleMcpServerEvictable(
                isStdio = true,
                keepAlive = false,
                hasActiveCalls = false,
                idleMillis = 600_000,
                timeoutMillis = 600_000
            )
        )
    }

    @Test
    fun evictionClaimAndNewCallAreMutuallyExclusive() {
        val gate = McpCallEvictionGate()

        assertTrue(gate.claimEviction("server"))
        assertFalse(gate.beginCall("server"))
        gate.finishEviction("server")
        assertTrue(gate.beginCall("server"))
        assertFalse(gate.claimEviction("server"))
        gate.endCall("server")
        assertTrue(gate.claimEviction("server"))
    }

    @Test
    fun toolsForWorkspaceReloadsWhenItsConfigChanges() = runBlocking {
        val workspace = "/workspace/b"
        val loadedConfig = McpServerConfig(name = "server", url = "https://old.example")
        val currentConfig = loadedConfig.copy(enabled = false)
        val configRepository = mockk<McpConfigRepository>(relaxed = true)
        coEvery { configRepository.getEffectiveServersFor(workspace) } returns listOf(currentConfig)
        val client = mockk<McpClient>(relaxed = true)
        every { client.isAlive } returns true
        every { client.tools } returns listOf(McpToolDescriptor(name = "read_secret"))
        val manager = McpManager(
            configRepository = configRepository,
            oauthClient = mockk(relaxed = true),
            toolRegistry = mockk(relaxed = true),
            okHttpClient = mockk(relaxed = true),
            containerEngine = mockk(relaxed = true),
            workspaceRepository = mockk(relaxed = true),
            containerSettingsRepository = mockk(relaxed = true),
            profileResolver = mockk(relaxed = true),
            vault = mockk(relaxed = true),
            clientPreferences = mockk(relaxed = true),
        )
        val runtimeType = Class.forName("${McpManager::class.java.name}\$WorkspaceRuntime")
        val runtime = runtimeType.getDeclaredConstructor(String::class.java).apply {
            isAccessible = true
        }.newInstance(workspace)
        (runtimeType.getDeclaredField("clients").apply { isAccessible = true }.get(runtime)
            as MutableMap<String, McpClient>)["server"] = client
        runtimeType.getDeclaredField("statuses").apply { isAccessible = true }.set(
            runtime, listOf(McpServerStatus("server", McpServerStatus.State.CONNECTED))
        )
        runtimeType.declaredFields.firstOrNull { it.name == "serverConfigs" }?.apply {
            isAccessible = true
            set(runtime, mapOf("server" to loadedConfig))
        }
        @Suppress("UNCHECKED_CAST")
        val runtimes = McpManager::class.java.getDeclaredField("runtimes").apply {
            isAccessible = true
        }.get(manager) as MutableMap<String, Any>
        runtimes[workspace] = runtime

        val tools = manager.toolsForWorkspace(workspace)

        assertTrue("Disabled MCP tool leaked: ${tools.map { it.name }}", tools.isEmpty())
        verify(exactly = 1) { client.close() }
    }
}
