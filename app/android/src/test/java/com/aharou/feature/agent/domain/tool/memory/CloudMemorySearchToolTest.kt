package com.aharou.feature.agent.domain.tool.memory

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.aharou.core.config.ConfigAccess
import com.aharou.core.config.ConfigError
import com.aharou.core.config.ConfigField
import com.aharou.core.config.ConfigRegistry
import com.aharou.core.config.ConfigRisk
import com.aharou.core.config.ConfigValue
import com.aharou.feature.agent.data.ConfigMemorySyncFields
import com.aharou.feature.agent.domain.memory.CloudMemorySearch
import com.aharou.feature.agent.domain.memory.MemorySyncManager
import com.aharou.feature.agent.domain.memory.MemorySyncScheduler
import com.aharou.feature.agent.domain.memory.MemorySyncSettings
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.permission.PermissionChoice
import com.aharou.feature.agent.domain.permission.TaintTracker
import com.aharou.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aharou.feature.agent.domain.prompt.InjectedContextStore
import com.aharou.feature.agent.domain.prompt.RequestPrompt
import com.aharou.feature.agent.domain.provider.PluginAIProvider
import com.aharou.feature.agent.domain.provider.PluginModelCapabilities
import com.aharou.feature.agent.domain.provider.ProviderFailoverCoordinator
import com.aharou.feature.agent.domain.provider.ProviderRequestLimiter
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.agent.domain.tool.ToolPermissionManager
import com.aharou.feature.agent.domain.tool.ToolRegistry
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.custom.ToolInjectionGate
import com.aharou.feature.agent.domain.tool.custom.ToolSettingsStore
import com.aharou.feature.agent.domain.tool.mode.PlanApprovalManager
import com.aharou.feature.agent.domain.workflow.AgentEvent
import com.aharou.feature.agent.domain.workflow.CompactionResult
import com.aharou.feature.agent.domain.workflow.StatefulAgentWorkflow
import com.aharou.feature.agent.domain.workflow.WorkflowProviderFactory
import com.aharou.feature.credentials.data.repository.FileCredentialRepository
import com.aharou.feature.settings.data.remote.ModelMetadataService
import com.aharou.feature.settings.data.repository.ContextPreferences
import com.aharou.feature.settings.data.repository.GeneralSettingsRepository
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelMetadata
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.presentation.MemorySyncViewModel
import dagger.Lazy
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class CloudMemorySearchToolTest {
    private lateinit var context: Context
    private lateinit var settings: MemorySyncSettings

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("aharou_memory_sync", Context.MODE_PRIVATE).edit().clear().commit()
        settings = MemorySyncSettings(context)
    }

    @Test fun externalPreferenceChangesReachCloudSearchConfiguration() {
        val preferences = context.getSharedPreferences("aharou_memory_sync", Context.MODE_PRIVATE)
        val initial = settings.cloudSearchConfiguration.value
        assertTrue(preferences.edit()
            .putBoolean("cloud_search_enabled", true)
            .commit())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(settings.cloudSearchConfiguration.value.enabled)
        assertEquals(initial.endpoint, settings.cloudSearchConfiguration.value.endpoint)

        assertTrue(preferences.edit()
            .putString("cloud_search_endpoint", "https://memory.example.invalid/external")
            .commit())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(settings.cloudSearchConfiguration.value.enabled)
        assertEquals("https://memory.example.invalid/external", settings.cloudSearchConfiguration.value.endpoint)
    }

    @Test fun defaultOffAndEmptyPersistWithoutChangingGitSyncSettings() {
        assertFalse(settings.cloudSearchEnabled)
        assertEquals("", settings.cloudSearchEndpoint)
        settings.repoUrl = "git-repository"
        settings.autoSync = false
        settings.cloudSearchEndpoint = "  https://memory.example.invalid/search  "
        settings.cloudSearchEnabled = true
        val reloaded = MemorySyncSettings(context)
        assertEquals("https://memory.example.invalid/search", reloaded.cloudSearchEndpoint)
        assertTrue(reloaded.cloudSearchEnabled)
        assertEquals("git-repository", reloaded.repoUrl)
        assertFalse(reloaded.autoSync)
        reloaded.cloudSearchEndpoint = ""
        assertEquals("", settings.cloudSearchEndpoint)
        assertTrue(settings.cloudSearchEnabled)
    }

    @Test fun invalidEndpointDoesNotOverwritePreviouslySavedEndpoint() {
        settings.cloudSearchEndpoint = "https://memory.example.invalid/search"
        listOf(
            "http://memory.example.invalid",
            "https://u:p@memory.example.invalid",
            "https://memory.example.invalid/#x",
            "https://memory.example.invalid/?key=x", "invalid").forEach { endpoint ->
            assertThrows(IllegalArgumentException::class.java) { settings.cloudSearchEndpoint = endpoint }
            assertEquals("https://memory.example.invalid/search", settings.cloudSearchEndpoint)
        }
    }

    @Test fun configAndExistingViewModelShareStorageAndNeverStartSyncOrReadCredentials() {
        val scheduler = mockk<MemorySyncScheduler>()
        val credentials = mockk<FileCredentialRepository>()
        val manager = mockk<MemorySyncManager>()
        val viewModel = MemorySyncViewModel(manager, settings, scheduler, credentials)
        val registry = mockk<ConfigRegistry>()
        val fields = mutableListOf<ConfigField>()
        every { registry.register(any<ConfigField>()) } answers { fields += firstArg<ConfigField>(); Unit }
        ConfigMemorySyncFields(context, settings, scheduler, credentials, mockk()).registerInto(registry)
        val enabled = fields.single { it.path == "memory.cloud_search.enabled" }
        val endpoint = fields.single { it.path == "memory.cloud_search.endpoint" }
        assertEquals(ConfigAccess.READWRITE, enabled.access)
        assertEquals(ConfigRisk.NORMAL, enabled.risk)
        assertTrue(enabled.revertable)
        assertEquals(ConfigAccess.READWRITE, endpoint.access)
        assertTrue(endpoint.revertable)
        assertEquals(ConfigValue.Bool(false), enabled.read())
        endpoint.write(ConfigValue.Str("https://memory.example.invalid/query"))
        enabled.write(ConfigValue.Bool(true))
        assertEquals("https://memory.example.invalid/query", viewModel.cloudSearchEndpoint())
        assertTrue(viewModel.cloudSearchEnabled())
        assertTrue(viewModel.cloudSearchConfiguration.value.enabled)
        assertEquals("https://memory.example.invalid/query", viewModel.cloudSearchConfiguration.value.endpoint)
        assertFalse(
            viewModel.saveCloudSearchEndpoint(
                "https://new.example.invalid/query",
                "https://stale.example.invalid/query"
            )
        )
        assertEquals("https://memory.example.invalid/query", settings.cloudSearchEndpoint)
        viewModel.setCloudSearchEnabled(false)
        viewModel.saveCloudSearchEndpoint("")
        assertEquals(ConfigValue.Bool(false), enabled.read())
        assertEquals(ConfigValue.Str(""), endpoint.read())
        assertThrows(ConfigError.InvalidValue::class.java) {
            endpoint.write(ConfigValue.Str("http://memory.example.invalid"))
        }
        verify { scheduler wasNot Called }
        verify { credentials wasNot Called }
        verify { manager wasNot Called }
    }

    @Test fun rejectingTaintedCloudSearchDoesNotReachTransport() = runTest {
        settings.cloudSearchEndpoint = "https://memory.example.invalid/search"
        settings.cloudSearchEnabled = true
        val transport = mockk<Call.Factory>()
        val tool = CloudMemorySearchTool(CloudMemorySearch(settings, transport))
        val call = ToolCall("cloud-query", tool.name, mapOf(
            "tool_title" to JsonPrimitive("Search cloud memory"), "query" to JsonPrimitive("fixture query"),
        ))
        val sessionId = "tainted-cloud-search-workflow"
        val context = AgentContext(null, null, "/workspace", null, sessionId = sessionId, mode = AgentMode.ALL)
        val registry = ToolRegistry().apply {
            register(tool.name, tool)
            activate(listOf(tool.name), context)
        }
        val approval = ToolPermissionManager()
        val workflow = cloudSearchWorkflow(registry, call, approval)
        val finished = mutableListOf<AgentEvent.ToolCallFinished>()
        val rejection = async {
            approval.pendingBatch.filterNotNull().first().also {
                approval.resolveBatch(it.id, PermissionChoice.REJECT)
            }
        }

        TaintTracker.taint(sessionId)
        try {
            workflow.executeEvents("Search cloud memory", context, registry.getAvailableTools()).collect { event ->
                when (event) {
                    is AgentEvent.AssistantText -> event.persisted?.complete(Unit)
                    is AgentEvent.ToolCallFinished -> {
                        finished += event
                        event.persisted?.complete(Unit)
                    }
                    else -> Unit
                }
            }
            verify(exactly = 0) { transport.newCall(any()) }
            assertTrue("Cloud search must request approval before sending", rejection.isCompleted)
            val batch = rejection.await()
            assertEquals(sessionId, batch.sessionId)
            val request = batch.items.single()
            assertEquals(call.id, request.id)
            assertTrue(request.rememberablePatterns.isEmpty())
            val rejected = finished.single()
            assertEquals(call.id, rejected.id)
            assertTrue(rejected.isError)
            val result = Json.parseToJsonElement(rejected.result).jsonObject
            assertEquals("USER_REJECTED", result["code"]?.jsonPrimitive?.content)
        } finally {
            rejection.cancel()
            TaintTracker.clear(sessionId)
        }
    }

    private fun cloudSearchWorkflow(
        registry: ToolRegistry,
        call: ToolCall,
        approval: ToolPermissionManager,
    ): StatefulAgentWorkflow {
        val providerRef = "fixture:provider"
        val config = AIProviderConfig("fixture", "Fixture", ProviderType.OPENAI, "",
            baseUrl = "", defaultModel = "fixture-model", pluginProviderRef = providerRef)
        var sentCall = false
        val provider = PluginAIProvider(
            providerRef,
            PluginModelCapabilities(100_000, null, supportsTools = true, supportsVision = false,
                supportsReasoning = false, supportsCustomTemperature = false),
        ) { _, _, _ ->
            val response = if (sentCall) """{"content":"Done"}""" else {
                sentCall = true
                """{"content":"","toolCalls":[{"id":"cloud-query","name":"${call.name}","arguments":{"tool_title":"Search cloud memory","query":"fixture query"}}]}"""
            }
            flowOf("""{"type":"final","response":$response}""")
        }.apply { providerId = providerRef; model = config.defaultModel }
        val prompt = RequestPrompt("fixture")
        val metadata = mockk<ModelMetadataService> {
            coEvery { resolve(any(), any(), any()) } returns ModelMetadata(config.defaultModel,
                contextTokens = 100_000, supportsTools = true)
        }
        val settings = mockk<GeneralSettingsRepository>(relaxed = true) {
            coEvery { contextPreferences() } returns ContextPreferences()
        }
        val failover = mockk<ProviderFailoverCoordinator>(relaxed = true) {
            coEvery { overrideConfig(any(), any()) } returns null
            every { bindOrigin(any(), any()) } returns provider
        }
        return StatefulAgentWorkflow(
            toolRegistry = registry,
            aiProviderRepository = mockk { coEvery { getProviderById(config.id) } returns config },
            providerFactory = WorkflowProviderFactory(
                pluginProviderFactory = mockk {
                    coEvery { create(any(), any()) } returns provider
                },
                openAIApi = mockk(),
                anthropicApi = mockk(),
                geminiApi = mockk(),
                localLlmEngine = mockk(),
                keyRotator = mockk { every { activeKey(any(), any()) } returns null },
                modelMetadataService = metadata,
                generalSettingsRepository = settings,
                providerRequestLimiter = ProviderRequestLimiter(),
                failoverCoordinator = failover,
            ),
            promptProvider = mockk(relaxed = true) {
                every { buildNativeRequest(any()) } returns prompt
                coEvery { buildRequest(any(), any(), any()) } returns prompt
            },
            permissionManager = approval,
            policyEngine = ToolPermissionPolicyEngine(
                mockk { coEvery { loadEffectiveFor(any(), ignoreProjectDenies = true) } returns emptyList() },
                mockk(),
            ),
            contextCompactor = mockk {
                coEvery { compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                    CompactionResult(firstArg(), false)
                }
            },
            planApprovalManager = PlanApprovalManager(),
            toolOutputStore = mockk { every { process(any(), any(), any()) } answers { arg<ToolResult>(2) } },
            modelMetadataService = metadata,
            compactionModelSettingsRepository = mockk(relaxed = true),
            titleModelSettingsRepository = mockk(),
            defaultModelSettingsRepository = mockk(relaxed = true) {
                coEvery { resolveRouting(isNull(), any()) } returns config
                coEvery { routeForSession(any()) } returns null
            },
            generalSettingsRepository = settings,
            sessionUseCase = mockk { coEvery { getSessionById(any()) } returns null },
            messagePersistenceUseCase = mockk(relaxed = true),
            checkpointManager = mockk(),
            llmCallRecordDao = mockk(relaxed = true),
            generatedImagePersister = mockk(),
            failoverCoordinator = failover,
            workspaceModelChain = mockk {
                coEvery { begin(any(), any(), any()) } returns null
                every { routeSelection(any()) } returns null
                coEvery { current(any()) } returns null
            },
            routeNetworkState = mockk(),
            agentNotificationCenter = mockk { every { peek(any()) } returns emptyList() },
            eventInjector = mockk(),
            memoryCurator = mockk(),
            fileAccess = mockk(),
            receiptRepository = mockk(relaxed = true),
            ocrEngine = mockk(),
            injectedContexts = InjectedContextStore(),
            vault = mockk(relaxed = true) { every { redact(any()) } answers { firstArg<String>() } },
            reminderEngine = mockk { coEvery { turnEndReminder(any(), any(), any()) } returns null },
            memoryCompactor = Lazy { mockk() },
            toolInjectionGate = mockk {
                coEvery { snapshotForProject(any()) } returns ToolSettingsStore.Snapshot()
                every { visible(any(), any(), any()) } answers { firstArg() }
            },
        )
    }
}
