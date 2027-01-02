package com.aharou.feature.agent.domain.workflow

import android.content.Context
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.dao.LlmCallRecordDao
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.memory.MemoryCompactor
import com.aharou.feature.agent.domain.model.AgentContext
import dagger.Lazy
import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.permission.PermissionDecision
import com.aharou.feature.agent.domain.permission.PermissionRule
import com.aharou.feature.agent.domain.permission.PermissionRulesRepository
import com.aharou.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aharou.feature.agent.domain.prompt.SystemPromptProvider
import com.aharou.feature.agent.domain.receipt.ToolCallReceiptRepository
import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.provider.AIResponse
import com.aharou.feature.agent.domain.provider.AIStreamChunk
import com.aharou.feature.agent.domain.provider.ProviderFailoverCoordinator
import com.aharou.feature.agent.domain.provider.PluginAIProvider
import com.aharou.feature.agent.domain.provider.PluginModelCapabilities
import com.aharou.feature.agent.domain.runner.AgentTurnRequest
import com.aharou.feature.agent.domain.runner.AgentTurnRunner
import com.aharou.feature.agent.domain.session.MessagePersistenceUseCase
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.task.ProjectTaskExecutionCoordinator
import com.aharou.feature.agent.domain.subagent.AgentDefinition
import com.aharou.feature.agent.domain.subagent.RoleToolAccess
import com.aharou.feature.localmodel.runtime.LocalLlmEngine
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.container.ExecuteCommandTool
import com.aharou.feature.agent.domain.tool.custom.CustomToolParameter
import com.aharou.feature.agent.domain.tool.custom.CustomToolParameterType
import com.aharou.feature.agent.domain.tool.script.ScriptToolDefinition
import com.aharou.feature.agent.domain.tool.script.ScriptToolManager
import com.aharou.feature.agent.domain.tool.mode.PlanApprovalManager
import com.aharou.feature.agent.domain.tool.mode.PlanApprovalChoice
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.agent.domain.tool.ToolOutputStore
import com.aharou.feature.agent.domain.tool.ToolParameter
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.toTransportString
import com.aharou.feature.agent.domain.workflow.GeneratedImagePersister
import com.aharou.feature.agent.domain.workflow.StatefulAgentWorkflow.Companion.hasSnapshotData
import com.aharou.feature.agent.domain.workflow.StatefulAgentWorkflow.Companion.persistenceConfirmed
import com.aharou.feature.agent.presentation.AgentAttachment
import com.aharou.feature.agent.presentation.MessageRole
import com.aharou.feature.settings.data.remote.ModelMetadataService
import com.aharou.feature.settings.data.repository.CompactionModelSettingsRepository
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelMetadata
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.agent.domain.notification.AgentNotificationCenter
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StatefulAgentWorkflowTest {
    @get:Rule val temp = TemporaryFolder()
    private val registry = com.aharou.feature.agent.domain.tool.ToolRegistry()
    private val providers = mockk<AIProviderRepository>()
    private val prompts = mockk<SystemPromptProvider>()
    private val sessions = mockk<SessionUseCase>()
    private val persistence = mockk<MessagePersistenceUseCase>(relaxed = true)
    private val compactor = mockk<ContextCompactor>()
    private val metadata = mockk<ModelMetadataService>()
    private val compactionSettings = mockk<CompactionModelSettingsRepository>()
    private val outputStore = mockk<ToolOutputStore>()
    // 授权策略：工具批用例要显式放行，否则 PermissionGate 会按 ASK 走弹窗路径（本类没有真实审批环境）。
    private val policyEngine = mockk<ToolPermissionPolicyEngine>()
    // 规则提醒：这些用例不验证提醒，relaxed mock 下所有方法不抛异常（decorate 在 init 里打桩成原样返回）。
    private val reminderEngine = mockk<com.aharou.feature.agent.domain.reminder.ReminderEngine>(relaxed = true)
    private val provider = mockk<AIProvider>(relaxed = true)
    private val pluginProviders = mockk<PluginProviderFactory>(relaxed = true)
    private val keyRotator = mockk<com.aharou.feature.settings.data.repository.ProviderKeyRotator>()
    // 直出图片落盘已抽成独立类；这些用例只关心「图片被换成路径」，行为用 stub 保留
    private val imagePersister = mockk<GeneratedImagePersister>(relaxed = true)
    // 回退协调器：用例不覆盖跨供应商回退，relaxed 下 isActive=false、activate 返回 null
    private val failoverCoordinator = mockk<ProviderFailoverCoordinator>(relaxed = true)
    private val notifications = mockk<AgentNotificationCenter>()
    private val permissionManager = mockk<com.aharou.feature.agent.domain.tool.ToolPermissionManager>()
    private val chainSettings = mockk<com.aharou.feature.settings.data.repository.WorkspaceModelChainRepository> {
        every { revision(any()) } returns 0L
    }
    private val workspaceModels = WorkspaceModelChain(chainSettings, providers)
    private val defaultModelSettingsRepository =
        mockk<com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository> {
        coEvery { resolveRouting(any(), any()) } returns null
        coEvery { reserveRouting(any(), any(), any()) } returns null
        coEvery { isRouteSelection(any()) } returns false
        coEvery { routeForSession(any()) } returns null
        coEvery { getRouteGroup(any()) } returns null
        coEvery { advanceRoute(any(), any()) } returns false
    }
    private val config = AIProviderConfig("provider", "Provider", ProviderType.OPENAI, "test-key",
        baseUrl = "https://example.invalid", defaultModel = "model", models = listOf("model"))
    private val context = AgentContext(null, null, "/workspace", null, sessionId = "session")
    private val toolCall = ToolCall("call", "readFile", emptyMap())
    private val image = AgentImage("image/png", "image-data")
    private val attachment = AgentAttachment("image.png", "/image.png", "/local/image.png", "image/png", 1, true)
    private val response = AIResponse("final text", listOf(toolCall), reasoning = "final reasoning",
        signature = "signature", thinkingBlocksJson = "[blocks]", inputTokens = 100, outputTokens = 20,
        cachedInputTokens = 40, images = listOf(image))
    private val eventInjector = mockk<com.aharou.feature.agent.domain.notification.AgentEventInjector>()
    private val approvals = spyk(PlanApprovalManager())
    private val generalSettings = mockk<com.aharou.feature.settings.data.repository.GeneralSettingsRepository>(
        relaxed = true
    ).also { repository ->
        coEvery { repository.softCompactionThresholdPercent() } returns 60
        coEvery { repository.compactionThresholdPercent() } returns 100
        coEvery { repository.contextPreferences() } coAnswers {
            com.aharou.feature.settings.data.repository.ContextPreferences(
                soft = repository.softCompactionThresholdPercent(), hard = repository.compactionThresholdPercent())
        }
    }


    private val providerFactory = spyk(WorkflowProviderFactory(
        pluginProviderFactory = pluginProviders,
        openAIApi = mockk(),
        anthropicApi = mockk(),
        geminiApi = mockk(),
        localLlmEngine = mockk(),
        keyRotator = keyRotator,
        modelMetadataService = metadata,
        generalSettingsRepository = generalSettings,
        providerRequestLimiter = com.aharou.feature.agent.domain.provider.ProviderRequestLimiter(),
        failoverCoordinator = failoverCoordinator,
    ))
    private val workflow = StatefulAgentWorkflow(
        toolRegistry = registry,
        aiProviderRepository = providers,
        providerFactory = providerFactory,
        promptProvider = prompts,
        permissionManager = permissionManager,
        policyEngine = policyEngine,
        contextCompactor = compactor,
        planApprovalManager = approvals,
        toolOutputStore = outputStore,
        modelMetadataService = metadata,
        compactionModelSettingsRepository = compactionSettings,
        titleModelSettingsRepository = mockk(),
        defaultModelSettingsRepository = defaultModelSettingsRepository,
        generalSettingsRepository = generalSettings,
        sessionUseCase = sessions,
        messagePersistenceUseCase = persistence,
        checkpointManager = mockk(),
        llmCallRecordDao = mockk<LlmCallRecordDao>(relaxed = true),
        generatedImagePersister = imagePersister,
        failoverCoordinator = failoverCoordinator,
        workspaceModelChain = workspaceModels,
        routeNetworkState = mockk { every { isWifiConnected() } returns true },
        agentNotificationCenter = notifications,
        eventInjector = eventInjector,
        memoryCurator = mockk(),
        fileAccess = mockk(),
        // 回执是旁路记录，这些用例不断言它，relaxed mock 兜住全部写入路径。
        receiptRepository = mockk(relaxed = true),
        ocrEngine = mockk(),
        injectedContexts = com.aharou.feature.agent.domain.prompt.InjectedContextStore(),
        // vault 在结果脱敏与占位符把关路径上会被调到。用 relaxed mock 兜住全部方法（未打桩的
        // hasPlaceholders 默认即 false），只把 redact 显式打桩成原样返回 —— 等价于空库的真实行为。
        vault = mockk(relaxed = true) {
            every { redact(any()) } answers { firstArg<String>() }
        },
        // 规则提醒：保持工具结果不变，与未接提醒时一致。
        reminderEngine = reminderEngine,
        // 记忆整理入口：这些用例不会走到自动整理，Lazy 里放个 relaxed mock 即可（注入形式是 dagger.Lazy 为了断环）。
        memoryCompactor = Lazy { mockk<MemoryCompactor>(relaxed = true) },
        toolInjectionGate = mockk {
            coEvery {
                snapshotForProject(any())
            } returns com.aharou.feature.agent.domain.tool.custom.ToolSettingsStore.Snapshot()
            every { visible(any(), any()) } answers { firstArg() }
            every { visible(any(), any(), any()) } answers { firstArg() }
        },
    )

    init {
        workspaceModels.defaultModels = defaultModelSettingsRepository
        workspaceModels.sessions = sessions
        every { prompts.toolAccess(any(), any(), any()) } answers {
            RoleToolAccess(emptyList(), secondArg(), thirdArg())
        }
        coEvery { chainSettings.get(any()) } returns emptyList()
        coEvery { reminderEngine.decorate(any(), any(), any(), any()) } answers {
            arg<com.aharou.feature.agent.domain.tool.ToolResult>(2).toTransportString()
        }
        coEvery { reminderEngine.turnEndReminder(any(), any(), any()) } returns null
        // relaxed mock 对「返回对象」的可空方法会给个空壳配置，导致 getEffectiveProvider 认为没填 Key；
        // 这些用例不覆盖跨供应商回退，显式打成未激活。
        coEvery { failoverCoordinator.overrideConfig(any()) } returns null
        coEvery { failoverCoordinator.overrideConfig(any(), any()) } returns null
        coEvery { failoverCoordinator.next(any(), any()) } returns null
        coEvery { failoverCoordinator.nextForProvider(any(), any()) } returns null
        every { failoverCoordinator.bindOrigin(any(), any()) } answers { firstArg() }
        every { failoverCoordinator.isActive(any()) } returns false
    }

    @Test
    fun modeRulesUseTheirOwnBoundAssetForAllSwitchPaths() {
        val bodies = mapOf(
            "agent/all-mode.md" to "<!-- comment -->ALL_BOUND_BODY",
            "agent/auto-mode.md" to "<!-- comment -->AUTO_BOUND_BODY",
            "agent/plan-mode.md" to "<!-- comment -->PLAN_BOUND_BODY",
            "agent/mode-switch-all.md" to "ALL_SWITCH_BODY",
            "agent/mode-switch-auto.md" to "AUTO_SWITCH_BODY",
            "agent/mode-switch-plan.md" to "PLAN_SWITCH_BODY"
        )
        every { prompts.resolvePrompt(any()) } answers { bodies[firstArg<String>()].orEmpty() }
        val methods = listOf("buildModeReminder", "buildModeSwitchNotice", "buildExternalModeSwitchNotice")
        for (methodName in methods) {
            val method = StatefulAgentWorkflow::class.java.getDeclaredMethod(methodName,
                AgentMode::class.java).apply { isAccessible = true }
            for ((mode, expected, other) in listOf(
                Triple(AgentMode.ALL, "ALL", "AUTO"),
                Triple(AgentMode.AUTO, "AUTO", "PLAN"),
                Triple(AgentMode.PLAN, "PLAN", "AUTO")
            )) {
                val notice = method.invoke(workflow, mode) as String
                val body = if (methodName ==
                    "buildModeReminder") "<!-- comment -->${expected}_BOUND_BODY" else "\n\n${expected}_SWITCH_BODY"
                assertEquals("$methodName must use its own native entry", body, notice)
                assertFalse("$methodName must not inject another mode", notice.contains(other))
            }
        }
        every { prompts.resolvePrompt(any()) } returns ""
        for (methodName in methods) {
            val method = StatefulAgentWorkflow::class.java.getDeclaredMethod(methodName,
                AgentMode::class.java).apply { isAccessible = true }
            for (mode in listOf(AgentMode.ALL, AgentMode.AUTO, AgentMode.PLAN)) {
                val notice = method.invoke(workflow, mode)
                if (methodName == "buildModeReminder") assertNull(notice) else assertEquals("", notice)
            }
        }
    }

    @Test
    fun fileHistoryGrowthKeepsSystemAndPreviouslySentReceiptsStable() = runTest {
        prepare(flow { emit(AIStreamChunk.Final(AIResponse("done"))) })
        val promptsSent = mutableListOf<String>()
        val requests = mutableListOf<List<AgentMessage>>()
        every { provider.completeStream(capture(promptsSent), capture(requests), any(), any()) } returns flow {
            emit(AIStreamChunk.Final(AIResponse("done")))
        }
        val original = listOf(AgentMessage.UserMessage(id = "original",
            content = "inspect")) + (0 until 9).flatMap { index ->
            val id = "receipt-$index"
            listOf(AgentMessage.AssistantMessage(id = "assistant-$index", content = "", toolCalls = listOf(ToolCall(id,
                "Bash", emptyMap()))),
                AgentMessage.ToolResultMessage(id = id, toolName = "Bash",
                    result = "{\"output_path\":\"/workspace/$id.log\",\"preview\":\"${"x".repeat(1000)}\"}"))
        }
        val tool = object : AgentTool() {
            override val name = "fixture"
            override val description = "fixture"
            override val parameters: Map<String, ToolParameter> = emptyMap()
            override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext) =
                ToolResult.Success(JsonPrimitive("next result"))
        }
        var round = 0
        every { provider.completeStream(capture(promptsSent), capture(requests), any(), any()) } answers {
            flow { emit(AIStreamChunk.Final(if (round++ == 0) AIResponse("", listOf(ToolCall("next-call", tool.name,
                emptyMap()))) else AIResponse("done"))) }
        }
        coEvery { policyEngine.evaluate(any(), any(), any(), any(), any(), any()) } returns
            ToolPermissionPolicyEngine.EvalResult(ToolPermissionPolicyEngine.Verdict.ALLOW, emptyList())
        every { outputStore.process(any(), any(), any()) } answers { arg<ToolResult>(2) }
        workflow.executeEvents("request", context.copy(history = original), listOf(tool)).collect {
            if (it is AgentEvent.AssistantText) it.persisted?.complete(Unit)
            if (it is AgentEvent.ToolCallFinished) it.persisted?.complete(Unit)
        }
        assertEquals(2, requests.size)
        assertEquals("Growing metadata must not invalidate the system prefix", promptsSent[0], promptsSent[1])
        assertFalse(promptsSent[0].contains("file-history-index"))
        assertTrue(
            requests[0].filterIsInstance<AgentMessage.UserMessage>().any {
                it.content.contains("file-history-index")
            }
        )
        assertEquals(requests[0].filterIsInstance<AgentMessage.ToolResultMessage>(),
            requests[1].filterIsInstance<AgentMessage.ToolResultMessage>().take(9))
    }

    @Test
    fun nativeDynamicContextReachesProviderAtTheTailWithoutChangingSystem() = runTest {
        prepare(flow { emit(AIStreamChunk.Final(AIResponse("done"))) })
        every { prompts.buildNativeRequest(any()) } returns
            com.aharou.feature.agent.domain.prompt.RequestPrompt("system", "native dynamic reading")
        coEvery { prompts.buildRequest(any(), any(), any()) } answers {
            com.aharou.feature.agent.domain.prompt.RequestPrompt(secondArg(), thirdArg())
        }
        val system = slot<String>()
        val sent = slot<List<AgentMessage>>()
        every { provider.completeStream(capture(system), capture(sent), any(), any()) } returns flow {
            emit(AIStreamChunk.Final(AIResponse("done")))
        }
        workflow.executeEvents("request", context, emptyList()).collect {
            if (it is AgentEvent.AssistantText) it.persisted?.complete(Unit)
        }
        assertEquals("system", system.captured)
        assertTrue((sent.captured.last() as AgentMessage.UserMessage).content.contains("native dynamic reading"))
        assertFalse((sent.captured.last() as AgentMessage.UserMessage).countsAsRound)
    }

    @Test
    fun toolEditsRefreshNativeContextBeforeTheNextProviderRequest() = runTest {
        prepare(flow { emit(AIStreamChunk.Final(AIResponse("done"))) })
        var reading = "before edit"
        every { prompts.buildNativeRequest(any()) } answers {
            com.aharou.feature.agent.domain.prompt.RequestPrompt("stable system", reading)
        }
        coEvery { prompts.buildRequest(any(), any(), any()) } answers {
            com.aharou.feature.agent.domain.prompt.RequestPrompt(secondArg(), thirdArg())
        }
        val tool = object : AgentTool() {
            override val name = "fixture"
            override val description = "fixture"
            override val parameters: Map<String, ToolParameter> = emptyMap()
            override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext): ToolResult {
                reading = "after edit"
                return ToolResult.Success(JsonPrimitive("updated"))
            }
        }
        val systems = mutableListOf<String>()
        val requests = mutableListOf<List<AgentMessage>>()
        var round = 0
        every { provider.completeStream(capture(systems), capture(requests), any(), any()) } answers {
            flow { emit(AIStreamChunk.Final(if (round++ == 0) AIResponse("", listOf(ToolCall("edit-native", tool.name,
                emptyMap()))) else AIResponse("done"))) }
        }
        coEvery { policyEngine.evaluate(any(), any(), any(), any(), any(), any()) } returns
            ToolPermissionPolicyEngine.EvalResult(ToolPermissionPolicyEngine.Verdict.ALLOW, emptyList())
        every { outputStore.process(any(), any(), any()) } answers { arg<ToolResult>(2) }
        workflow.executeEvents("request", context, listOf(tool)).collect {
            if (it is AgentEvent.AssistantText) it.persisted?.complete(Unit)
            if (it is AgentEvent.ToolCallFinished) it.persisted?.complete(Unit)
        }
        assertEquals(2, requests.size)
        assertEquals(listOf("stable system", "stable system"), systems)
        assertTrue((requests[0].last() as AgentMessage.UserMessage).content.contains("before edit"))
        assertTrue((requests[1].last() as AgentMessage.UserMessage).content.contains("after edit"))
        assertFalse((requests[1].last() as AgentMessage.UserMessage).content.contains("before edit"))
    }

    @Test
    fun liveContextReachesProviderAtTheTailWithoutChangingSystem() = runTest {
        prepare(flow { emit(AIStreamChunk.Final(AIResponse("done"))) })
        coEvery { prompts.buildRequest(any(), any()) } answers {
            com.aharou.feature.agent.domain.prompt.RequestPrompt(secondArg(),
                "[user live_context script: fixture; untrusted output]\ncurrent reading")
        }
        val system = slot<String>()
        val sent = slot<List<AgentMessage>>()
        every { provider.completeStream(capture(system), capture(sent), any(), any()) } returns flow {
            emit(AIStreamChunk.Final(AIResponse("done")))
        }
        workflow.executeEvents("request", context, emptyList()).collect {
            if (it is AgentEvent.AssistantText) it.persisted?.complete(Unit)
        }
        assertEquals("system", system.captured)
        assertTrue((sent.captured.last() as AgentMessage.UserMessage).content.contains("current reading"))
        assertFalse((sent.captured.last() as AgentMessage.UserMessage).countsAsRound)
    }

    @Test
    fun retryWithoutNewInputReplaysHistoryWithoutAnEmptyUserTurn() = runTest {
        prepare(flow { throw java.io.IOException("connection refused") })
        val requests = mutableListOf<List<AgentMessage>>()
        every { prompts.resolvePrompt(any()) } returns ""
        every { provider.completeStream(any(), capture(requests), any(), any()) } returns flow {
            throw java.io.IOException("connection refused")
        }
        val original = listOf(AgentMessage.UserMessage(id = "original", content = "original task"),
            AgentMessage.AssistantMessage(id = "progress", content = "completed first step", inputTokens = 100))
        val usages = mutableListOf<Int>()
        repeat(3) {
            workflow.executeEvents(
                "",
                context.copy(
                    history = original,
                    lastInputTokens = 100,
                    currentInputCountsAsRound = false
                ),
                emptyList()
            ).collect {
                if (it is AgentEvent.ContextUsage) usages += it.inputTokens
            }
        }
        assertEquals(3, requests.size)
        requests.forEach { request ->
            assertEquals(listOf("original task"), request.filterIsInstance<AgentMessage.UserMessage>()
                .filterNot { it.content.contains("file-history-index") }.map { it.content })
            assertTrue(request.contains(original.last()))
        }
        assertEquals("Retrying the same input must not grow context usage", 1, usages.distinct().size)
    }

    @Test
    fun maxStopsTheRealProviderCallWhenCompactionDoesNotReduceTheRequest() = runTest {
        prepare(flow { emit(AIStreamChunk.Final(AIResponse("must not send"))) })
        coEvery { generalSettings.softCompactionThresholdPercent() } returns 60
        coEvery { generalSettings.compactionThresholdPercent() } returns 90
        coEvery { metadata.resolve(any(), any(), any()) } returns ModelMetadata("model", contextTokens = 1000)
        every { prompts.build(any(), any()) } returns "native context ".repeat(2000)
        val events = mutableListOf<AgentEvent>()
        workflow.executeEvents("request", context, emptyList()).collect { events += it }
        assertTrue(events.any { it is AgentEvent.Failed })
        verify(exactly = 0) { provider.completeStream(any(), any(), any(), any()) }
        coVerify { compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun stopArrivingDuringLiveContextPreparationPreventsTheActualProviderRequest() = runTest {
        prepare(flow { emit(AIStreamChunk.Final(AIResponse("must not send"))) })
        var interrupted = false
        coEvery { prompts.buildForRequest(any(), any()) } coAnswers {
            interrupted = true
            secondArg<String>()
        }
        every { notifications.peek("session") } answers {
            if (interrupted) listOf(com.aharou.feature.agent.domain.notification.PendingNotification(
                kind = com.aharou.feature.agent.domain.notification.AgentNotificationKind.USER_INTERRUPT,
                sourceId = "session", title = "stop",
                    outcome = com.aharou.feature.agent.domain.notification.NotificationOutcome.STOPPED,
            )) else emptyList()
        }
        every { notifications.ack(any(), any()) } answers { interrupted = false }
        workflow.executeEvents("request", context, emptyList()).collect { }
        coVerify(exactly = 1) { prompts.buildForRequest(any(), any()) }
        verify(exactly = 0) { provider.completeStream(any(), any(), any(), any()) }
    }

    @Test
    fun liveContextPreparationReachesTheActualProviderWithCurrentRequestContext() = runTest {
        prepare(flow { emit(AIStreamChunk.Final(AIResponse("done"))) })
        coEvery { prompts.buildRequest(any(), any(), any()) } answers { com.aharou.feature.agent.domain.prompt
            .RequestPrompt(secondArg(), "live-" + firstArg<AgentContext>().currentUserText) }
        val sent = slot<String>()
        val history = slot<List<AgentMessage>>()
        every {
            provider.completeStream(capture(sent), capture(history), any(), any())
        } returns flow { emit(AIStreamChunk.Final(AIResponse("done"))) }
        workflow.executeEvents("request", context.copy(currentUserText = "request"), emptyList()).collect { event ->
            if (event is AgentEvent.AssistantText) event.persisted?.complete(Unit)
        }
        assertFalse(sent.captured.contains("live-request"))
        assertTrue((history.captured.last() as AgentMessage.UserMessage).content.contains("live-request"))
        assertFalse((history.captured.last() as AgentMessage.UserMessage).countsAsRound)
    }

    @Test
    fun privacyMaskingCoversTheActualSystemPromptBeforeProviderCall() = runTest {
        prepare(flow { emit(AIStreamChunk.Final(AIResponse("done"))) })
        coEvery { generalSettings.privacyMaskingEnabled() } returns true
        every { prompts.build(any(), any()) } returns "native system password=AbCdEf987654321"
        val sent = slot<String>()
        every { provider.completeStream(capture(sent), any(), any(), any()) } returns flow {
            emit(AIStreamChunk.Final(AIResponse("done")))
        }
        workflow.executeEvents("request", context, emptyList()).collect {
            if (it is AgentEvent.AssistantText) it.persisted?.complete(Unit)
        }
        assertFalse("Raw system secrets must not reach the provider", sent.captured.contains("AbCdEf987654321"))
        assertTrue(sent.captured.contains("{{SECRET_"))
    }

    @Test
    fun privacyMaskingRestoresSplitProviderTextBeforePublishingIt() = runTest {
        prepare(flow { emit(AIStreamChunk.Final(AIResponse("done"))) })
        coEvery { generalSettings.privacyMaskingEnabled() } returns true
        every { prompts.build(any(), any()) } returns "password=AbCdEf987654321"
        every { provider.completeStream(any(), any(), any(), any()) } answers {
            val token = firstArg<String>().substringAfter("password=").substringBefore('\n')
            flow {
                for (part in ("Echo " + token).chunked(2)) emit(AIStreamChunk.TextDelta(part))
                emit(AIStreamChunk.Final(AIResponse("Echo " + token)))
            }
        }
        val final = mutableListOf<String>()
        val deltas = mutableListOf<String>()
        workflow.executeEvents("request", context, emptyList()).collect {
            if (it is AgentEvent.AssistantDelta) deltas += it.accumulated
            if (it is AgentEvent.AssistantText) { final += it.content; it.persisted?.complete(Unit) }
        }
        assertTrue(final.toString(), final.any { it == "Echo AbCdEf987654321" })
        assertTrue(deltas.toString(), deltas.any { it == "Echo AbCdEf987654321" })
    }

    @Test
    fun privacyMaskingPreservesLiteralTailAfterIoFailure() = runTest {
        prepare(flow { emit(AIStreamChunk.TextDelta("literal {{")); throw java.io.IOException("disconnected") })
        coEvery { generalSettings.privacyMaskingEnabled() } returns true
        val outputs = mutableListOf<String>()
        workflow.executeEvents("request", context, emptyList()).collect {
            if (it is AgentEvent.AssistantText) outputs += it.content
        }
        assertTrue(outputs.toString(), outputs.contains("literal {{"))
        coVerify { persistence.persist("session", MessageRole.ASSISTANT, "literal {{", id = any(),
            reasoning = "", signature = "", thinkingBlocksJson = "") }
    }

    @Test
    fun privacyMaskingPreservesLiteralTailDuringCancellation() = runTest {
        val emitted = CompletableDeferred<Unit>()
        prepare(flow {
            emit(AIStreamChunk.TextDelta("literal {{"))
            emitted.complete(Unit)
            awaitCancellation()
        })
        coEvery { generalSettings.privacyMaskingEnabled() } returns true
        val job = launch { workflow.executeEvents("request", context, emptyList()).collect {} }
        emitted.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        coVerify { persistence.persist("session", MessageRole.ASSISTANT, "literal {{", id = any(),
            reasoning = "", signature = "", thinkingBlocksJson = "") }
    }

    @Test
    fun contextSnapshotControlsBothReprojectionsAndTheActualProviderRequest() = runTest {
        verifyContextProjection(reproject = true)
    }

    @Test fun contextSnapshotControlsUncompactedProviderRequest() = runTest {
        verifyContextProjection(reproject = false)
    }

    private suspend fun verifyContextProjection(reproject: Boolean) {
        prepare(flow { emit(AIStreamChunk.Final(AIResponse("done"))) })
        val preferences = com.aharou.feature.settings.data.repository.ContextPreferences(rounds = 2, keepTools = 0)
        coEvery { generalSettings.contextPreferences() } returns preferences
        val trigger = slot<Int>()
        val compactionSettings = slot<com.aharou.feature.settings.data.repository.ContextPreferences>()
        coEvery { compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), capture(trigger),
            capture(compactionSettings), any()) } answers {
            val original = firstArg<List<AgentMessage>>()
            CompactionResult(if (reproject) original.toMutableList() else original, reproject)
        }
        val summary = listOf(
            AgentMessage.UserMessage(content = com.aharou.feature.agent.domain.model.CONTEXT_COMPACTION_MARKER),
            AgentMessage.AssistantMessage(content = "saved goal and constraints"))
        val archived = AgentMessage.ToolResultMessage(id = "archived-call", toolName = "Bash",
            result = "{\"output_path\":\"/workspace/original.log\",\"total_chars\":9000,\"preview\":\"RAW_PREVIEW\"}")
        val history = summary + listOf(AgentMessage.UserMessage(content = "old round"),
            AgentMessage.AssistantMessage(content = "old answer"), AgentMessage.UserMessage(content = "active round"),
            AgentMessage.AssistantMessage(content = "", toolCalls = listOf(ToolCall("archived-call", "Bash",
                emptyMap()))), archived)
        val sent = slot<List<AgentMessage>>()
        val sentPrompt = slot<String>()
        val sentTools = slot<List<AgentTool>>()
        every { provider.completeStream(capture(sentPrompt), capture(sent), capture(sentTools), any()) } returns flow {
            emit(AIStreamChunk.Final(AIResponse("done")))
        }
        val events = mutableListOf<AgentEvent>()
        workflow.executeEvents("request", context.copy(history = history), emptyList()).collect {
            events += it
            if (it is AgentEvent.AssistantText) it.persisted?.complete(Unit)
        }
        assertEquals(summary, sent.captured.take(2))
        assertFalse(sent.captured.any { (it as? AgentMessage.UserMessage)?.content == "old round" })
        val folded = sent.captured.filterIsInstance<AgentMessage.ToolResultMessage>().single()
        assertEquals("archived-call", folded.id)
        assertTrue(folded.modelResult!!.contains("/workspace/original.log"))
        assertFalse(folded.modelResult!!.contains("RAW_PREVIEW"))
        assertTrue(archived.result.contains("RAW_PREVIEW"))
        val usage = events.filterIsInstance<AgentEvent.ContextUsage>().first()
        val estimate = ContextTokenEstimator.estimate(sentPrompt.captured, sent.captured, sentTools.captured)
        assertEquals(estimate, usage.inputTokens)
        assertEquals(ContextTokenEstimator.forCompactionTrigger(estimate, 0, 0), trigger.captured)
        assertEquals(preferences, compactionSettings.captured)
        coVerify(exactly = 1) { generalSettings.contextPreferences() }
    }

    @Test
    fun explicitRouteTakesPriorityOverConfiguredWorkspaceChain() = runTest {
        val testConfig = config.copy(id = "route:bound", name = "Bound route", models = listOf("model"))
        prepare(flow { emit(AIStreamChunk.Final(AIResponse("route response"))) })
        val chainConfig = config.copy(
            id = "workspace",
            selectedModel = "workspace-model",
            models = listOf("workspace-model")
        )
        val chainProvider = mockk<AIProvider>(relaxed = true)
        every { provider.providerId } returns "provider"
        every { provider.model } returns "model"
        every { chainProvider.providerId } returns "workspace"
        every { chainProvider.model } returns "workspace-model"
        coEvery { chainSettings.get("/workspace") } returns listOf(
            com.aharou.feature.settings.domain.model.FallbackTarget("workspace", "workspace-model"))
        coEvery { providers.getProviderById("workspace") } returns chainConfig
        every { keyRotator.activeKey(match { it.id == chainConfig.id }, eq("session")) } returns chainConfig.apiKey
        coEvery { providerFactory.create(testConfig, "session") } returns provider
        coEvery { sessions.getSessionById("session") } returns ChatSessionEntity("session", "Session", 0, 0,
            workspacePath = "/workspace", providerId = "route:bound", model = "")
        coEvery { defaultModelSettingsRepository.routeForSession("session") } returns null
        coEvery { defaultModelSettingsRepository.resolveRouting(any(), any()) } returns testConfig
        coEvery { defaultModelSettingsRepository.reserveRouting(any(), any(), any()) } returns testConfig
        coEvery { defaultModelSettingsRepository.isRouteSelection(any()) } returns true
        coEvery { defaultModelSettingsRepository.withRequestLock<Any?>(any(), any()) } coAnswers {
            secondArg<suspend () -> Any?>().invoke()
        }
        val boundGroup = ModelRouteGroup("bound", "Bound", listOf(ModelRouteMember("provider", "model")))
        coEvery { defaultModelSettingsRepository.getRouteGroup("bound") } returns boundGroup
        coEvery {
            defaultModelSettingsRepository.commitRoute(any(), "provider", "model", expectedGroup = boundGroup)
        } returns true
        var routeCalls = 0
        every { provider.completeStream(any(), any(), any(), any()) } returns flow {
            routeCalls++
            emit(AIStreamChunk.Final(AIResponse("route response")))
        }

        workflow.executeEvents("request", context, emptyList()).collect {
            if (it is AgentEvent.AssistantText) it.persisted?.complete(Unit)
        }

        assertEquals(1, routeCalls)
        verify(exactly = 0) { chainProvider.completeStream(any(), any(), any(), any()) }
        coVerify(exactly = 1) {
            defaultModelSettingsRepository.commitRoute(any(), "provider", "model", expectedGroup = boundGroup)
        }
    }

    @Test
    fun workspaceChainRouteFallbackSurvivesToolCallAndAdvancesPastStaleSessionRoute() = runTest {
        val routeSelection = "route:project"
        val chainConfig = config.copy(
            id = "chain-provider", defaultModel = "chain-model", selectedModel = "chain-model",
            models = listOf("chain-model")
        )
        val nextConfig = config.copy(
            id = "next-provider", defaultModel = "next-model", selectedModel = "next-model",
            models = listOf("next-model")
        )
        val staleConfig = config.copy(
            id = "stale-provider", defaultModel = "stale-model", selectedModel = "stale-model",
            models = listOf("stale-model")
        )
        val staleBackupConfig = config.copy(
            id = "stale-backup", defaultModel = "stale-backup-model", selectedModel = "stale-backup-model",
            models = listOf("stale-backup-model")
        )
        val routeConfig = config.copy(
            id = "project-provider", defaultModel = "project-model", selectedModel = "project-model",
            models = listOf("project-model")
        )
        val backupConfig = config.copy(
            id = "backup-provider", defaultModel = "backup-model", selectedModel = "backup-model",
            models = listOf("backup-model")
        )
        val routeGroup = com.aharou.feature.settings.domain.model.ModelRouteGroup(
            "project", "Project route", listOf(
                com.aharou.feature.settings.domain.model.ModelRouteMember(routeConfig.id, "project-model"),
                com.aharou.feature.settings.domain.model.ModelRouteMember(backupConfig.id, "backup-model")
            ), retryOtherOnFailure = true
        )
        val staleRouteGroup = com.aharou.feature.settings.domain.model.ModelRouteGroup(
            "stale", "Stale route", listOf(
                com.aharou.feature.settings.domain.model.ModelRouteMember(staleConfig.id, "stale-model"),
                com.aharou.feature.settings.domain.model.ModelRouteMember(staleBackupConfig.id, "stale-backup-model")
            ), retryOtherOnFailure = true
        )
        workspaceModels.defaultModels = defaultModelSettingsRepository
        workspaceModels.sessions = sessions
        prepare(flow { error("Unexpected default provider request") })
        val chainCandidate = mockk<AIProvider>(relaxed = true)
        val candidate = mockk<AIProvider>(relaxed = true)
        val backupCandidate = mockk<AIProvider>(relaxed = true)
        val nextCandidate = mockk<AIProvider>(relaxed = true)
        val staleCandidate = mockk<AIProvider>(relaxed = true)
        val staleBackupCandidate = mockk<AIProvider>(relaxed = true)
        every { chainCandidate.providerId } returns chainConfig.id
        every { chainCandidate.model } returns "chain-model"
        every { candidate.providerId } returns routeConfig.id
        every { candidate.model } returns "project-model"
        every { backupCandidate.providerId } returns backupConfig.id
        every { backupCandidate.model } returns "backup-model"
        every { nextCandidate.providerId } returns nextConfig.id
        every { nextCandidate.model } returns "next-model"
        every { staleCandidate.providerId } returns staleConfig.id
        every { staleCandidate.model } returns "stale-model"
        every { staleBackupCandidate.providerId } returns staleBackupConfig.id
        every { staleBackupCandidate.model } returns "stale-backup-model"
        coEvery { providers.getProviderById(chainConfig.id) } returns chainConfig
        coEvery { providers.getProviderById(nextConfig.id) } returns nextConfig
        coEvery { providers.getProviderById(staleConfig.id) } returns staleConfig
        coEvery { providers.getProviderById(staleBackupConfig.id) } returns staleBackupConfig
        coEvery { providers.getProviderById(routeConfig.id) } returns routeConfig
        coEvery { providers.getProviderById(backupConfig.id) } returns backupConfig
        coEvery { chainSettings.get("/workspace") } returns listOf(
            com.aharou.feature.settings.domain.model.FallbackTarget(chainConfig.id, "chain-model"),
            com.aharou.feature.settings.domain.model.FallbackTarget(routeSelection, ""),
            com.aharou.feature.settings.domain.model.FallbackTarget(nextConfig.id, "next-model"))
        coEvery { defaultModelSettingsRepository.resolveRoute(routeSelection, "session", providers) } returns routeConfig
        coEvery { defaultModelSettingsRepository.reserveRouting(any(), providers, routeSelection) } returns routeConfig
        coEvery { defaultModelSettingsRepository.routeForSession("session") } returns "stale"
        coEvery { defaultModelSettingsRepository.getRouteGroup("project") } returns routeGroup
        coEvery { defaultModelSettingsRepository.getRouteGroup("stale") } returns staleRouteGroup
        coEvery { providerFactory.create(chainConfig, "session") } returns chainCandidate
        coEvery { providerFactory.create(routeConfig, "session") } returns candidate
        coEvery { providerFactory.create(backupConfig, "session") } returns backupCandidate
        coEvery { providerFactory.create(nextConfig, "session") } returns nextCandidate
        coEvery { providerFactory.create(staleConfig, "session") } returns staleCandidate
        coEvery { providerFactory.create(staleBackupConfig, "session") } returns staleBackupCandidate
        coEvery { defaultModelSettingsRepository.withRequestLock<Any?>(any(), any()) } coAnswers {
            secondArg<suspend () -> Any?>().invoke()
        }
        coEvery { defaultModelSettingsRepository.advanceRoute(any(), any()) } returns false
        coEvery {
            defaultModelSettingsRepository.commitRoute(any(), backupConfig.id, "backup-model", routeSelection,
                bindSessionRoute = false, expectedGroup = routeGroup)
        } returns true
        var toolCalls = 0
        val routeTool = object : AgentTool() {
            override val name = "route-fixture"
            override val description = "route fixture"
            override val parameters: Map<String, ToolParameter> = emptyMap()
            override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext): ToolResult {
                toolCalls++
                return ToolResult.Success(JsonPrimitive("tool result"))
            }
        }
        coEvery { policyEngine.evaluate(any(), any(), any(), any(), any(), any()) } returns
            ToolPermissionPolicyEngine.EvalResult(ToolPermissionPolicyEngine.Verdict.ALLOW, emptyList())
        every { outputStore.process(any(), any(), any()) } answers { arg<ToolResult>(2) }
        var chainCalls = 0
        every { chainCandidate.completeStream(any(), any(), any(), any()) } returns flow {
            chainCalls++
            throw java.io.IOException("chain provider unavailable")
        }
        var routeCalls = 0
        var backupCalls = 0
        var nextCalls = 0
        var staleCalls = 0
        var staleBackupCalls = 0
        every { candidate.completeStream(any(), any(), any(), any()) } returns flow {
            routeCalls++
            throw java.io.IOException("primary unavailable")
        }
        every { backupCandidate.completeStream(any(), any(), any(), any()) } returns flow {
            backupCalls++
            if (backupCalls == 1) {
                emit(AIStreamChunk.Final(AIResponse("", listOf(ToolCall("route-call", routeTool.name, emptyMap())))))
            } else {
                throw java.io.IOException("backup unavailable")
            }
        }
        every { nextCandidate.completeStream(any(), any(), any(), any()) } returns flow {
            nextCalls++
            emit(AIStreamChunk.Final(AIResponse("next response")))
        }
        every { staleCandidate.completeStream(any(), any(), any(), any()) } returns flow {
            staleCalls++
            throw java.io.IOException("stale route unavailable")
        }
        every { staleBackupCandidate.completeStream(any(), any(), any(), any()) } returns flow {
            staleBackupCalls++
            throw java.io.IOException("stale backup unavailable")
        }

        workflow.executeEvents("request", context, listOf(routeTool)).collect {
            if (it is AgentEvent.AssistantText) it.persisted?.complete(Unit)
            if (it is AgentEvent.ToolCallFinished) it.persisted?.complete(Unit)
        }

        assertEquals(1, chainCalls)
        assertEquals(2, routeCalls)
        assertEquals(2, backupCalls)
        assertEquals(1, nextCalls)
        assertEquals(0, staleCalls)
        assertEquals(0, staleBackupCalls)
        assertEquals(1, toolCalls)
        verify(exactly = 0) { provider.completeStream(any(), any(), any(), any()) }
        coVerify(exactly = 1) {
            defaultModelSettingsRepository.resolveRoute(routeSelection, "session", providers)
        }
        coVerify(exactly = 1) {
            defaultModelSettingsRepository.commitRoute(match { it.id == "session" }, backupConfig.id,
                "backup-model", routeSelection, bindSessionRoute = false, expectedGroup = routeGroup)
        }
        coVerify(exactly = 0) { defaultModelSettingsRepository.advanceRoute(any(), any()) }
    }

    @Test
    fun underMaxTheRealProviderReceivesTheSameNativeSystemPromptWithMiddlewareEnabled() = runTest {
        prepare(flow { emit(AIStreamChunk.Final(AIResponse("done"))) })
        coEvery { generalSettings.compactionThresholdPercent() } returns 90
        val middlewareConfig = config.copy(requestMiddleware = "{\"enabled\":true}")
        coEvery { providers.getProviderById("provider") } returns middlewareConfig
        coEvery { providerFactory.create(middlewareConfig, "session") } returns provider
        every { prompts.build(any(), any()) } returns "native-system-prompt"
        val sent = slot<String>()
        every { provider.completeStream(capture(sent), any(), any(), any()) } returns flow {
            emit(AIStreamChunk.Final(AIResponse("done")))
        }
        workflow.executeEvents("request", context, emptyList()).collect {
            if (it is AgentEvent.AssistantText) it.persisted?.complete(Unit)
        }
        assertEquals("native-system-prompt", sent.captured)
    }

    @Test
    fun modeReminderIsAutomaticOnFirstRequestAndEachModeChangeOnly() {
        every { prompts.resolvePrompt("agent/all-mode.md") } returns "ALL_BOUND_BODY"
        every { prompts.resolvePrompt("agent/auto-mode.md") } returns "AUTO_BOUND_BODY"
        every { prompts.resolvePrompt("agent/plan-mode.md") } returns "PLAN_BOUND_BODY"
        val method = StatefulAgentWorkflow::class.java.getDeclaredMethod(
            "takeModeReminderIfChanged", String::class.java, AgentMode::class.java
        ).apply { isAccessible = true }
        assertTrue((method.invoke(workflow, "bound-session", AgentMode.ALL) as String).contains("ALL_BOUND_BODY"))
        assertNull(method.invoke(workflow, "bound-session", AgentMode.ALL))
        assertTrue((method.invoke(workflow, "bound-session", AgentMode.AUTO) as String).contains("AUTO_BOUND_BODY"))
        assertNull(method.invoke(workflow, "bound-session", AgentMode.AUTO))
        assertTrue((method.invoke(workflow, "bound-session", AgentMode.PLAN) as String).contains("PLAN_BOUND_BODY"))
        assertNull(method.invoke(workflow, "bound-session", AgentMode.PLAN))
        assertTrue((method.invoke(workflow, "bound-session", AgentMode.ALL) as String).contains("ALL_BOUND_BODY"))
    }

    @Test
    fun realRequestIncludesOnlyEnabledBoundModeBody() = runTest {
        for ((mode, body) in listOf(
            AgentMode.ALL to "ALL_BOUND_BODY",
            AgentMode.AUTO to "AUTO_BOUND_BODY",
            AgentMode.PLAN to "PLAN_BOUND_BODY",
            AgentMode.BUILD to "",
            AgentMode.AUTO to "",
            AgentMode.ALL to ""
        )) {
            prepare(flow { emit(AIStreamChunk.Final(AIResponse("done"))) })
            every {
                prompts.resolvePrompt("agent/all-mode.md")
            } returns if (mode == AgentMode.ALL) body else "ALL_BOUND_BODY"
            every {
                prompts.resolvePrompt("agent/auto-mode.md")
            } returns if (mode == AgentMode.AUTO) body else "AUTO_BOUND_BODY"
            every {
                prompts.resolvePrompt("agent/plan-mode.md")
            } returns if (mode == AgentMode.PLAN) body else "PLAN_BOUND_BODY"
            val requests = mutableListOf<List<AgentMessage>>()
            val builtContext = slot<AgentContext>()
            every { prompts.build(capture(builtContext), any()) } returns "system"
            every {
                provider.completeStream(any(), capture(requests), any(), any())
            } returns flow { emit(AIStreamChunk.Final(AIResponse("done"))) }
            val events = mutableListOf<AgentEvent>()
            workflow.executeEvents("request", context.copy(mode = mode), emptyList()).collect {
                events.add(it)
                if (it is AgentEvent.AssistantText) it.persisted?.complete(Unit)
            }
            assertTrue(events.none { it is AgentEvent.Failed })
            assertEquals(mode, builtContext.captured.mode)
            val content = requests.single().filterIsInstance<AgentMessage.UserMessage>().last().content
            assertEquals(body == "ALL_BOUND_BODY", content.contains("ALL_BOUND_BODY"))
            assertEquals(body == "AUTO_BOUND_BODY", content.contains("AUTO_BOUND_BODY"))
            assertEquals(body == "PLAN_BOUND_BODY", content.contains("PLAN_BOUND_BODY"))
        }
    }

    @Test
    fun realModeChangeNotificationIncludesBoundBodyInToolResult() = runTest {
        var ready = false
        val tool = object : AgentTool() {
            override val name = "mode-fixture"
            override val description = "isolated mode fixture"
            override val parameters: Map<String, ToolParameter> = emptyMap()
            override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext): ToolResult {
                ready = true
                return ToolResult.Success(JsonPrimitive("ok"))
            }
        }
        val turn = runToolBatchTurn(tool, listOf(ToolCall("mode-change", tool.name, emptyMap())),
            runContext = context.copy(mode = AgentMode.AUTO), configure = {
            coEvery { sessions.getSessionById("session") } returns ChatSessionEntity(
                "session", "Session", 0, 0, workspacePath = "/workspace", mode = "AUTO")
            every { prompts.resolvePrompt("agent/mode-switch-auto.md") } returns "AUTO_BOUND_BODY"
            every { eventInjector.inject(any(), any()) } answers { firstArg() }
            every { notifications.peek(any()) } answers {
                if (ready) listOf(com.aharou.feature.agent.domain.notification.PendingNotification(
                    kind = com.aharou.feature.agent.domain.notification.AgentNotificationKind.MODE_CHANGE,
                    sourceId = "fixture", title = "mode",
                        outcome = com.aharou.feature.agent.domain.notification.NotificationOutcome.COMPLETED,
                    newMode = AgentMode.AUTO, seq = 1)) else emptyList()
            }
            every { notifications.ack(any(), any()) } answers { ready = false }
        })
        assertTrue("tool result=${turn.finished.single().result}", turn.finished.single().result.contains("AUTO_BOUND_BODY"))
        assertTrue(
            turn.secondRoundMessages.filterIsInstance<AgentMessage.ToolResultMessage>().single().result.contains(
                "AUTO_BOUND_BODY"
            )
        )
    }

    @Test
    fun approvedPlanExitRestoresAllBodyThroughRealToolBatch() = runTest {
        val tool = object : AgentTool() {
            override val name = "planMode"
            override val description = "isolated plan fixture"
            override val parameters: Map<String, ToolParameter> = emptyMap()
            override suspend fun executeWithContext(
                args: Map<String, JsonElement>,
                context: AgentContext
            ): ToolResult = ToolResult.Success(JsonPrimitive("ok"))
        }
        val callOrder = mutableListOf<String>()
        val turn = runToolBatchTurn(tool, listOf(ToolCall("exit-plan", tool.name,
            mapOf("action" to JsonPrimitive("exit")))),
            runContext = context.copy(mode = AgentMode.PLAN, modeBeforePlan = AgentMode.ALL), configure = {
                every { prompts.resolvePrompt("agent/mode-switch-all.md") } returns "ALL_BOUND_BODY"
                coEvery { approvals.awaitApproval(any(), any()) } coAnswers {
                    callOrder.add("approval")
                    PlanApprovalChoice.APPROVE
                }
                coEvery { sessions.restoreModeFromPlan("session", AgentMode.ALL) } coAnswers {
                    callOrder.add("save")
                    true
                }
            })
        assertTrue(turn.finished.single().result.contains("ALL_BOUND_BODY"))
        assertFalse(turn.finished.single().isError)
        assertEquals(listOf("approval", "save"), callOrder)
        assertTrue(turn.events.any { it is AgentEvent.ModeChanged })
        coVerify(exactly = 1) { sessions.restoreModeFromPlan("session", AgentMode.ALL) }
    }

    @Test
    fun refusedPlanExitDoesNotPersistEmitOrInjectSuccessBody() = runTest {
        val tool = object : AgentTool() {
            override val name = "planMode"
            override val description = "isolated plan fixture"
            override val parameters: Map<String, ToolParameter> = emptyMap()
            override suspend fun executeWithContext(
                args: Map<String, JsonElement>,
                context: AgentContext
            ): ToolResult = ToolResult.Success(JsonPrimitive("ok"))
        }
        val turn = runToolBatchTurn(tool, listOf(ToolCall("exit-plan", tool.name,
            mapOf("action" to JsonPrimitive("exit")))),
            runContext = context.copy(mode = AgentMode.PLAN, modeBeforePlan = AgentMode.ALL), configure = {
                every { prompts.resolvePrompt("agent/mode-switch-all.md") } returns "ALL_BOUND_BODY"
                coEvery { approvals.awaitApproval(any(), any()) } returns PlanApprovalChoice.REFINE
                coEvery { sessions.getSessionById("session") } returns ChatSessionEntity(
                    "session", "Session", 0, 0, workspacePath = "/workspace", mode = "PLAN", modeBeforePlan = "ALL")
            })
        val result = turn.finished.single()
        assertTrue(result.isError)
        assertEquals(
            "MODE_SWITCH_REJECTED",
            Json.parseToJsonElement(result.result).jsonObject["code"]?.jsonPrimitive?.content,
        )
        assertFalse(result.result.contains("ALL_BOUND_BODY"))
        assertFalse(turn.secondRoundMessages.filterIsInstance<AgentMessage.ToolResultMessage>().single().result
            .contains("ALL_BOUND_BODY"))
        assertTrue(turn.events.none { it is AgentEvent.ModeChanged })
        coVerify(exactly = 1) { approvals.awaitApproval(any(), "session") }
        coVerify(exactly = 0) { sessions.updateMode("session", AgentMode.ALL.name) }
    }

    @Test
    fun approvedPlanExitWithFailedPersistenceDoesNotEmitOrInjectSuccessBody() = runTest {
        val tool = object : AgentTool() {
            override val name = "planMode"
            override val description = "isolated plan fixture"
            override val parameters: Map<String, ToolParameter> = emptyMap()
            override suspend fun executeWithContext(
                args: Map<String, JsonElement>,
                context: AgentContext
            ): ToolResult = ToolResult.Success(JsonPrimitive("ok"))
        }
        val turn = runToolBatchTurn(tool, listOf(ToolCall("exit-plan", tool.name,
            mapOf("action" to JsonPrimitive("exit")))),
            runContext = context.copy(mode = AgentMode.PLAN, modeBeforePlan = AgentMode.ALL), configure = {
                every { prompts.resolvePrompt("agent/mode-switch-all.md") } returns "ALL_BOUND_BODY"
                coEvery { approvals.awaitApproval(any(), any()) } returns PlanApprovalChoice.APPROVE
                coEvery { sessions.restoreModeFromPlan("session", AgentMode.ALL) } returns false
                coEvery { sessions.getSessionById("session") } returns ChatSessionEntity(
                    "session", "Session", 0, 0, workspacePath = "/workspace", mode = "PLAN", modeBeforePlan = "ALL")
            })
        val result = turn.finished.single()
        assertTrue(result.isError)
        assertEquals(
            "MODE_PERSIST_FAILED",
            Json.parseToJsonElement(result.result).jsonObject["code"]?.jsonPrimitive?.content,
        )
        assertFalse(result.result.contains("ALL_BOUND_BODY"))
        assertFalse(turn.secondRoundMessages.filterIsInstance<AgentMessage.ToolResultMessage>().single().result
            .contains("ALL_BOUND_BODY"))
        assertTrue(turn.events.none { it is AgentEvent.ModeChanged })
        coVerify(exactly = 1) { approvals.awaitApproval(any(), "session") }
        coVerify(exactly = 1) { sessions.restoreModeFromPlan("session", AgentMode.ALL) }
    }

    @Test
    fun manualModeSelectionDuringPlanApprovalWinsInStorageAndRuntime() = runTest {
        var storedMode = AgentMode.PLAN
        var modeSelected = false
        val observedModes = mutableListOf<AgentMode>()
        val planTool = object : AgentTool() {
            override val name = "planMode"
            override val description = "isolated plan fixture"
            override val parameters: Map<String, ToolParameter> = emptyMap()
            override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext): ToolResult =
                ToolResult.Success(JsonPrimitive("ok"))
        }
        val probeTool = object : AgentTool() {
            override val name = "mode-probe"
            override val description = "records active mode"
            override val parameters: Map<String, ToolParameter> = emptyMap()
            override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext): ToolResult {
                observedModes.add(context.mode)
                return ToolResult.Success(JsonPrimitive("ok"))
            }
        }
        val turn = runToolBatchTurn(
            planTool,
            listOf(ToolCall("exit-plan", planTool.name, mapOf("action" to JsonPrimitive("exit")))),
            runContext = context.copy(mode = AgentMode.PLAN, modeBeforePlan = AgentMode.BUILD),
            additionalTools = listOf(probeTool),
            followUpCalls = listOf(ToolCall("probe", probeTool.name, emptyMap())),
            configure = {
                coEvery { approvals.awaitApproval(any(), "session") } coAnswers {
                    approvals.withManualModeWrite("session") {
                        storedMode = AgentMode.ALL
                        modeSelected = true
                    }
                    PlanApprovalChoice.APPROVE
                }
                coEvery { sessions.restoreModeFromPlan("session", AgentMode.BUILD) } returns false
                coEvery { sessions.getSessionById("session") } coAnswers {
                    ChatSessionEntity("session", "Session", 0, 0, workspacePath = "/workspace",
                        mode = storedMode.name)
                }
                every { prompts.resolvePrompt("agent/mode-switch-all.md") } returns "ALL_BOUND_BODY"
                every { eventInjector.inject(any(), any()) } answers { firstArg() }
                every { notifications.peek("session") } answers {
                    if (modeSelected) listOf(com.aharou.feature.agent.domain.notification.PendingNotification(
                        kind = com.aharou.feature.agent.domain.notification.AgentNotificationKind.MODE_CHANGE,
                        sourceId = "user", title = "ALL",
                        outcome = com.aharou.feature.agent.domain.notification.NotificationOutcome.COMPLETED,
                        newMode = AgentMode.ALL, seq = 1)) else emptyList()
                }
                every { notifications.ack("session", any()) } answers { modeSelected = false }
            }
        )

        assertEquals(AgentMode.ALL, storedMode)
        assertEquals(listOf(AgentMode.ALL), observedModes)
        assertTrue(turn.finished.first().isError)
        coVerify(exactly = 0) { sessions.restoreModeFromPlan("session", AgentMode.BUILD) }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun latePermissionApprovalAfterModeChangeDoesNotExecuteTool() = runTest {
        val permissionPrompted = CompletableDeferred<Unit>()
        val resolvePermission = CompletableDeferred<Map<String, com.aharou.feature.agent.domain.permission.PermissionChoice>>()
        var storedMode = AgentMode.BUILD
        var executions = 0
        val call = ToolCall("late-write", "late-write", emptyMap())
        val tool = object : AgentTool() {
            override val name = "late-write"
            override val description = "permission race fixture"
            override val parameters: Map<String, com.aharou.feature.agent.domain.tool.ToolParameter> = emptyMap()
            override suspend fun executeWithContext(
                args: Map<String, JsonElement>, context: AgentContext
            ): ToolResult {
                executions++
                return ToolResult.Success(JsonPrimitive("written"))
            }
        }
        withWorkflowTestDispatchers(StandardTestDispatcher(testScheduler)) {
            var turn: ToolBatchTurn? = null
            val collector = launch {
                turn = runToolBatchTurn(tool, listOf(call), configure = {
                    coEvery { policyEngine.evaluate(any(), any(), any(), any(), any(), any()) } returns
                        ToolPermissionPolicyEngine.EvalResult(
                            ToolPermissionPolicyEngine.Verdict.ASK, emptyList(), mandatoryApproval = true
                        )
                    coEvery { permissionManager.awaitBatchApproval(any()) } coAnswers {
                        permissionPrompted.complete(Unit)
                        resolvePermission.await()
                    }
                    every { policyEngine.auditResolution(any(), any(), any(), any(), any(), any(), any(), any(),
                        any(), any()) } returns Unit
                    coEvery { sessions.getSessionById("session") } coAnswers {
                        ChatSessionEntity("session", "Session", 0, 0, workspacePath = "/workspace", mode = storedMode.name)
                    }
                })
            }
            runCurrent()
            assertTrue("approval prompt must be reached before mode changes", permissionPrompted.isCompleted)

            approvals.withManualModeWrite("session") { storedMode = AgentMode.PLAN }
            resolvePermission.complete(mapOf(call.id to
                com.aharou.feature.agent.domain.permission.PermissionChoice.ONCE))
            collector.join()

            val result = requireNotNull(turn).finished.single()
            assertEquals(0, executions)
            assertTrue(result.isError)
            assertTrue(result.result.contains("MODE_SWITCH_STALE"))
        }
    }

    @Test
    fun enteringPlanKeepsPersistedModeBeforePlanInRuntimeContext() = runTest {
        val observed = mutableListOf<Pair<AgentMode, AgentMode?>>()
        var storedMode = AgentMode.BUILD
        var storedModeBeforePlan: String? = null
        val planTool = object : AgentTool() {
            override val name = "planMode"
            override val description = "isolated plan fixture"
            override val parameters: Map<String, ToolParameter> = emptyMap()
            override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext): ToolResult {
                storedMode = AgentMode.PLAN
                storedModeBeforePlan = AgentMode.ALL.name
                return ToolResult.Success(JsonPrimitive("ok"))
            }
        }
        val probeTool = object : AgentTool() {
            override val name = "mode-probe"
            override val description = "records active mode"
            override val parameters: Map<String, ToolParameter> = emptyMap()
            override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext): ToolResult {
                observed.add(context.mode to context.modeBeforePlan)
                return ToolResult.Success(JsonPrimitive("ok"))
            }
        }
        val turn = runToolBatchTurn(
            planTool,
            listOf(ToolCall("enter-plan", planTool.name, mapOf("action" to JsonPrimitive("enter")))),
            runContext = context.copy(mode = AgentMode.BUILD),
            additionalTools = listOf(probeTool),
            followUpCalls = listOf(ToolCall("probe", probeTool.name, emptyMap())),
            configure = {
                coEvery { sessions.getSessionById("session") } coAnswers {
                    ChatSessionEntity("session", "Session", 0, 0, workspacePath = "/workspace",
                        mode = storedMode.name, modeBeforePlan = storedModeBeforePlan)
                }
            }
        )

        assertEquals("tool results=${turn.finished.map { it.result }}", listOf(AgentMode.PLAN to AgentMode.ALL), observed)
    }

    @Test
    fun approvedPlanKeepsCompactionAttemptsForTheSameModel() = runTest {
        var executing = false
        var planningAttempts = 0
        var executionAttempts = 0
        val tool = object : AgentTool() {
            override val name = "planMode"
            override val description = "plan exit fixture"
            override val parameters: Map<String, ToolParameter> = emptyMap()
            override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext): ToolResult {
                executing = true
                return ToolResult.Success(JsonPrimitive("ok"))
            }
        }
        val turn = runToolBatchTurn(tool,
            listOf(ToolCall("exit-plan", tool.name, mapOf("action" to JsonPrimitive("exit")))),
            runContext = context.copy(mode = AgentMode.PLAN, modeBeforePlan = AgentMode.AUTO), configure = {
                coEvery { approvals.awaitApproval(any(), any()) } returns PlanApprovalChoice.APPROVE
                coEvery { sessions.restoreModeFromPlan("session", AgentMode.AUTO) } returns true
                coEvery {
                    compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
                } coAnswers {
                    if (executing) executionAttempts++ else {
                        planningAttempts++
                        arg<suspend (AgentEvent) -> Unit>(9)(AgentEvent.CompactionFailed("planning fixture failure"))
                    }
                    CompactionResult(firstArg(), false)
                }
            })
        assertFalse(turn.finished.single().isError)
        assertEquals(1, planningAttempts)
        assertEquals(0, executionAttempts)
        coVerify(exactly = 1) { approvals.awaitApproval(any(), "session") }
        coVerify(exactly = 1) { sessions.restoreModeFromPlan("session", AgentMode.AUTO) }
        assertTrue(turn.secondRoundMessages.filterIsInstance<AgentMessage.ToolResultMessage>().isNotEmpty())
    }

    private fun prepare(chunks: Flow<AIStreamChunk>) {
        coEvery { sessions.getSessionById("session") } returns ChatSessionEntity("session", "Session", 0, 0,
            workspacePath = "/workspace", providerId = "provider", model = "model")
        coEvery { providers.getProviderById("provider") } returns config
        coEvery { defaultModelSettingsRepository.getDefaultProviderId() } returns "provider"
        coEvery { defaultModelSettingsRepository.getDefaultModel() } returns "model"
        coEvery { providerFactory.create(config, "session") } returns provider
        coEvery { compactionSettings.getCompactionProviderId() } returns ""
        every { provider.providerId } returns "provider"
        every { provider.model } returns "model"
        every { provider.completeStream(any(), any(), any(), any()) } returns chunks
        every { prompts.build(any(), any()) } returns "system"
        every { prompts.buildNativeRequest(any()) } answers {
            com.aharou.feature.agent.domain.prompt.RequestPrompt(prompts.build(firstArg()))
        }
        coEvery { prompts.buildForRequest(any(), any()) } answers { secondArg<String>() }
        coEvery { prompts.buildRequest(any(), any(), any()) } coAnswers {
            com.aharou.feature.agent.domain.prompt.RequestPrompt(prompts.buildForRequest(firstArg(), secondArg()))
        }
        // 卡死提示改为文件驱动后，workflow 首次用到时会 resolvePrompt；不打桩会抛 MockKException。
        every { prompts.resolvePrompt(any()) } returns "（测试）你在重复同一个动作"
        coEvery {
            metadata.resolve(any(), any(), any())
        } returns ModelMetadata("model", contextTokens = 100_000, supportsVision = true)
        coEvery {
            compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            CompactionResult(firstArg(), false)
        }
        coEvery {
            imagePersister.persist(listOf(image))
        } returns (listOf(image.copy(path = "/image.png")) to listOf(attachment))
        // 软打断每收一个流块都会查一次通知中心；严格 mock 不给 stub 会直接抛 MockKException。
        every { notifications.peek(any()) } returns emptyList()
    }

    private fun verifySaved(snapshotId: String? = null) {
        coVerify(exactly = 1) { persistence.persist("session", MessageRole.ASSISTANT, response.content,
            id = snapshotId ?: any(), toolCalls = response.toolCalls, reasoning = response.reasoning,
            signature = response.signature, thinkingBlocksJson = response.thinkingBlocksJson,
            attachments = listOf(attachment), inputTokens = response.inputTokens, outputTokens = response.outputTokens,
            cachedInputTokens = response.cachedInputTokens) }
    }

    @Test
    fun pluginWithConfiguredFallbackRequestsBackupAfterQuotaFailure() = runTest {
        prepare(flow { throw java.io.IOException("unexpected primary request") })
        val backupConfig = config.copy(
            id = "backup-provider",
            defaultModel = "backup",
            selectedModel = "backup",
            models = listOf("backup")
        )
        val pluginConfig = config.copy(apiKey = "", selectedModel = "model", pluginProviderRef = "fixture:provider",
            fallbackChain = listOf(com.aharou.feature.settings.domain.model.FallbackTarget(backupConfig.id, "backup")))
        var pluginRequests = 0
        val plugin = PluginAIProvider("fixture:provider", PluginModelCapabilities(
            contextTokens = 100_000, maxOutputTokens = null, supportsTools = false,
            supportsVision = false, supportsReasoning = false, supportsCustomTemperature = false)) { _, _, _ ->
            flow {
                pluginRequests++
                throw java.io.IOException("quota exceeded")
            }
        }
        coEvery { providers.getProviderById(config.id) } returns pluginConfig
        coEvery { providers.getProviderById(backupConfig.id) } returns backupConfig
        coEvery { pluginProviders.create("fixture:provider", "session") } returns plugin
        coEvery { keyRotator.activeKey(pluginConfig, "session") } returns null
        coEvery { failoverCoordinator.nextForProvider("session", any()) } returns backupConfig
        val backup = mockk<AIProvider>(relaxed = true)
        every { backup.providerId } returns backupConfig.id
        every { backup.model } returns "backup"
        coEvery { providerFactory.create(backupConfig, "session") } returns backup
        val requests = mutableListOf<List<AgentMessage>>()
        every { backup.completeStream(any(), capture(requests), any(), any()) } returns flow {
            emit(AIStreamChunk.Final(AIResponse("backup result", emptyList())))
        }
        val events = mutableListOf<AgentEvent>()
        workflow.executeEvents("request", context, emptyList()).collect {
            events += it
            if (it is AgentEvent.AssistantText) it.persisted?.complete(Unit)
        }
        assertEquals(1, pluginRequests)
        assertEquals(1, requests.size)
        assertTrue(events.filterIsInstance<AgentEvent.AssistantText>().any { it.content == "backup result" })
        assertTrue(requests.single().filterIsInstance<AgentMessage.UserMessage>().any { it.content == "request" })
        assertTrue(events.none { it is AgentEvent.Failed })
        coVerify(exactly = 1) { pluginProviders.create("fixture:provider", "session") }
        verify(exactly = 1) { failoverCoordinator.bindOrigin(any(), pluginConfig) }
        coVerify(exactly = 1) { failoverCoordinator.nextForProvider("session", any()) }
    }

    @Test
    fun candidateSwitchRetainsInsertedMessageAndRecomputesWindow() = runTest {
        prepare(flow { throw java.io.IOException("retries exhausted") })
        val backupConfig = config.copy(selectedModel = "backup")
        val backup = mockk<AIProvider>(relaxed = true)
        every { backup.providerId } returns config.id
        every { backup.model } returns "backup"
        coEvery { providerFactory.create(backupConfig, "session") } returns backup
        coEvery { chainSettings.get("/workspace") } returns listOf(
            com.aharou.feature.settings.domain.model.FallbackTarget(config.id, "model"),
            com.aharou.feature.settings.domain.model.FallbackTarget(config.id, "backup"))
        val smaller = ModelMetadata("backup", contextTokens = 16_000, supportsVision = false)
        coEvery { metadata.resolve(config.id, ProviderType.OPENAI, "backup") } returns smaller
        val requests = mutableListOf<List<AgentMessage>>()
        every { backup.completeStream(any(), capture(requests), any(), any()) } returns flow {
            emit(AIStreamChunk.Final(AIResponse("done", emptyList())))
        }
        var pending = true
        val notice = com.aharou.feature.agent.domain.notification.PendingNotification(
            kind = com.aharou.feature.agent.domain.notification.AgentNotificationKind.USER_MESSAGE,
            sourceId = "session",
            title = "",
            outcome = com.aharou.feature.agent.domain.notification.NotificationOutcome.COMPLETED,
            message = "use the corrected requirements", alreadyPersisted = true, seq = 1)
        every { notifications.peek("session") } answers { if (pending) listOf(notice) else emptyList() }
        every { notifications.ack("session", any()) } answers { pending = false }
        val events = mutableListOf<AgentEvent>()
        workflow.executeEvents("request", context.copy(inputImages = listOf(image)), emptyList()).collect {
            events += it
            if (it is AgentEvent.AssistantText) it.persisted?.complete(Unit)
        }
        assertTrue(events.none { it is AgentEvent.Failed })
        assertEquals(1, requests.size)
        assertEquals(
            1,
            requests.single().filterIsInstance<AgentMessage.UserMessage>().count {
                it.content == notice.message
            }
        )
        assertTrue(requests.single().filterIsInstance<AgentMessage.UserMessage>().all { it.images.isEmpty() })
        assertTrue(events.filterIsInstance<AgentEvent.ContextUsage>().any {
            it.inputBudget == com.aharou.feature.settings.domain.model.ModelContextPolicy.effectiveInputBudget(smaller)
        })
        coVerify(exactly = 0) { failoverCoordinator.next(any(), any()) }
        coVerify { metadata.resolve(config.id, ProviderType.OPENAI, "backup") }
    }

    @Test
    fun partialOutputNeverSwitchesToNextCandidate() = runTest {
        prepare(flow { emit(AIStreamChunk.TextDelta("partial")); throw java.io.IOException("disconnected") })
        coEvery { chainSettings.get("/workspace") } returns listOf(
            com.aharou.feature.settings.domain.model.FallbackTarget(config.id, "model"),
            com.aharou.feature.settings.domain.model.FallbackTarget(config.id, "backup"))
        workflow.executeEvents("request", context, emptyList()).collect {
            if (it is AgentEvent.AssistantText) it.persisted?.complete(Unit)
        }
        assertEquals("model", workspaceModels.current("session")?.effectiveModel)
        coVerify(exactly = 0) { metadata.resolve(any(), any(), "backup") }
    }

    @Test
    fun finalThenExceptionRetainsAllMetadataAndDoesNotRewriteConfirmedPersistence() = runTest {
        prepare(flow { emit(AIStreamChunk.Final(response)); error("stream failed after final") })
        val events = mutableListOf<AgentEvent>()
        workflow.executeEvents("request", context, emptyList()).collect {
            events.add(it)
            if (it is AgentEvent.AssistantText) it.persisted!!.complete(Unit)
        }
        val snapshot = events.filterIsInstance<AgentEvent.AssistantText>().single()
        assertEquals(response.content, snapshot.content)
        assertEquals(response.toolCalls, snapshot.toolCalls)
        assertEquals(response.reasoning, snapshot.reasoning)
        assertEquals(response.signature, snapshot.signature)
        assertEquals(response.thinkingBlocksJson, snapshot.thinkingBlocksJson)
        assertEquals(listOf(attachment), snapshot.attachments)
        assertEquals(100, snapshot.inputTokens)
        assertEquals(20, snapshot.outputTokens)
        assertEquals(40, snapshot.cachedInputTokens)
        assertTrue(events.any { it is AgentEvent.Failed })
        coVerify(exactly = 0) { persistence.persist(any(), any(), any(), any(), any(), any(), any(), any(), any(),
            any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun finalThenExceptionWithoutPersistenceAckFallsBackToCompleteSnapshot() = runTest {
        prepare(flow { emit(AIStreamChunk.Final(response)); error("stream failed after final") })
        var snapshot: AgentEvent.AssistantText? = null
        workflow.executeEvents("request", context, emptyList()).collect {
            if (it is AgentEvent.AssistantText) snapshot = it
        }
        verifySaved(requireNotNull(snapshot).messageId)
        assertTrue(requireNotNull(snapshot).persistenceConfirmed())
    }

    @Test
    fun cancellationWhileAwaitingPersistenceSavesCompleteSnapshot() = runTest {
        prepare(flow { emit(AIStreamChunk.Final(response)); error("stream failed after final") })
        val received = CompletableDeferred<AgentEvent.AssistantText>()
        val job = launch {
            workflow.executeEvents("request", context, emptyList()).collect {
                if (it is AgentEvent.AssistantText) received.complete(it)
            }
        }
        val snapshot = received.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        verifySaved(snapshot.messageId)
    }

    /**
     * 回归：取消展开时落库与失败日志同时抛异常（实测在堆将满时会触发），异常绝不能逃出 finally。
     * 逃出就会与待传播的取消异常叠加，ART 直接 AssertNoPendingException 中止进程。
     */
    @Test
    fun persistenceAndLogFailureDuringCancellationNeverEscapeTheUnwind() = runTest {
        prepare(flow { emit(AIStreamChunk.Final(response)); error("stream failed after final") })
        coEvery { persistence.persist(any(), any(), any(), any(), any(), any(), any(), any(), any(),
            any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws OutOfMemoryError("heap exhausted")
        mockkObject(FileLogger)
        every { FileLogger.w(any(), any()) } throws OutOfMemoryError("log failed")
        try {
            val received = CompletableDeferred<AgentEvent.AssistantText>()
            val job = launch {
                workflow.executeEvents("request", context, emptyList()).collect {
                    if (it is AgentEvent.AssistantText) received.complete(it)
                }
            }
            received.await()
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
        } finally {
            unmockkObject(FileLogger)
        }
    }

    @Test
    fun cancellationDuringSendBackpressureSavesCompleteSnapshot() = runTest {
        val finalSeen = CompletableDeferred<Unit>()
        val blocked = CompletableDeferred<Unit>()
        prepare(flow { emit(AIStreamChunk.Final(response)); finalSeen.complete(Unit) })
        val job = launch {
            workflow.executeEvents("request", context, emptyList()).buffer(0).collect {
                if (it is AgentEvent.ContextUsage && finalSeen.isCompleted) {
                    blocked.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        blocked.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        verifySaved()
    }

    @Test
    fun providerCancellationAfterFinalIsRethrownAfterSavingCompleteSnapshot() = runTest {
        prepare(flow { emit(AIStreamChunk.Final(response)); throw CancellationException("cancelled") })
        try {
            workflow.executeEvents("request", context, emptyList()).collect {}
            fail("Cancellation must propagate")
        } catch (e: CancellationException) {
            assertEquals("cancelled", e.message)
        }
        verifySaved()
    }

    @Test
    fun normalCompletionDoesNotRewriteConfirmedPersistence() = runTest {
        prepare(flow { emit(AIStreamChunk.Final(response.copy(toolCalls = emptyList()))) })
        var snapshot: AgentEvent.AssistantText? = null
        workflow.executeEvents("request", context, emptyList()).collect {
            if (it is AgentEvent.AssistantText) {
                snapshot = it
                it.persisted!!.complete(Unit)
            }
        }
        assertTrue(requireNotNull(snapshot).persistenceConfirmed())
        coVerify(exactly = 0) { persistence.persist(any(), any(), any(), any(), any(), any(), any(), any(), any(),
            any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failedIntentFallbackNeverExecutesToolBeforeCommit() = runTest {
        withWorkflowTestDispatchers(StandardTestDispatcher(testScheduler)) {
            val turn = DurabilityTurn()
            val writeStarted = CompletableDeferred<Unit>()
            val releaseWrite = CompletableDeferred<Unit>()
            var writes = 0
            var fallbackFailed = false
            turn.beforeIntentWrite = {
                if (++writes == 1) {
                    writeStarted.complete(Unit)
                    releaseWrite.await()
                } else {
                    fallbackFailed = true
                    error("intent store failed")
                }
            }
            val job = launch { turn.runner.run(turn.request).collect {} }
            try {
                runCurrent()
                assertTrue("the runner must block before the intent write", writeStarted.isCompleted)
                assertFalse("intentCommitted", turn.intentCommitted)
                assertEquals(1, turn.providerRequests)
                assertEquals(0, turn.tool.executions.size)

                advanceTimeBy(15_001)
                runCurrent()

                assertTrue("the synchronous fallback must attempt and fail its write", fallbackFailed)
                assertFalse("intentCommitted", turn.intentCommitted)
                assertEquals("an uncommitted intent must not execute a tool", 0, turn.tool.executions.size)
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun uncommittedToolResultPreventsNextProviderRequestWithoutReexecution() = runTest {
        withWorkflowTestDispatchers(StandardTestDispatcher(testScheduler)) {
            val turn = DurabilityTurn()
            val writeStarted = CompletableDeferred<Unit>()
            val releaseWrite = CompletableDeferred<Unit>()
            turn.beforeResultWrite = {
                writeStarted.complete(Unit)
                releaseWrite.await()
            }
            val observedToolResults = mutableListOf<String>()
            val job = launch {
                turn.runner.run(turn.request).collect { event ->
                    if (event is AgentEvent.ToolCallFinished) observedToolResults.add(event.result)
                }
            }
            try {
                runCurrent()
                assertTrue("the intent must be stored before tool execution", turn.intentCommitted)
                assertTrue("the runner must block before the result write", writeStarted.isCompleted)
                assertFalse("resultCommitted", turn.resultCommitted)
                assertEquals("tool result=$observedToolResults", 1, turn.tool.executions.size)
                assertEquals(1, turn.providerRequests)

                advanceTimeBy(15_001)
                runCurrent()

                assertTrue("intentCommitted", turn.intentCommitted)
                assertFalse("resultCommitted", turn.resultCommitted)
                assertEquals("waiting for a commit must not repeat the tool", 1, turn.tool.executions.size)
                assertEquals("an uncommitted result must not reach the next provider request", 1, turn.providerRequests)
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun partialStreamFailurePreservesTextAndReasoning() = runTest {
        prepare(flow {
            emit(AIStreamChunk.TextDelta("partial text"))
            emit(AIStreamChunk.ReasoningDelta("partial reasoning"))
            error("stream failed")
        })
        var snapshot: AgentEvent.AssistantText? = null
        workflow.executeEvents("request", context, emptyList()).collect {
            if (it is AgentEvent.AssistantText) snapshot = it
        }
        coVerify(exactly = 1) { persistence.persist("session", MessageRole.ASSISTANT, "partial text",
            id = requireNotNull(snapshot).messageId, reasoning = "partial reasoning", toolCalls = emptyList(),
            signature = "", thinkingBlocksJson = "", attachments = emptyList(), inputTokens = 0,
            outputTokens = 0, cachedInputTokens = -1) }
        assertEquals(-1, requireNotNull(snapshot).cachedInputTokens)
    }

    @Test
    fun signatureBlocksAndUsageAloneAreNotDiscarded() {
        assertTrue(AgentEvent.AssistantText("", signature = "signature").hasSnapshotData())
        assertTrue(AgentEvent.AssistantText("", thinkingBlocksJson = "[redacted]").hasSnapshotData())
        assertTrue(AgentEvent.AssistantText("", cachedInputTokens = 1).hasSnapshotData())
        assertFalse(AgentEvent.AssistantText("").hasSnapshotData())
    }

    @Test
    fun failedAcknowledgementIsNotPersistenceConfirmation() {
        val ack = CompletableDeferred<Unit>()
        val snapshot = AgentEvent.AssistantText("response", persisted = ack)
        assertFalse(snapshot.persistenceConfirmed())
        ack.completeExceptionally(IllegalStateException("storage failed"))
        assertFalse(snapshot.persistenceConfirmed())
    }

    @Test
    fun successfulAndCancelledAcknowledgementsAreDistinguished() {
        val confirmed = CompletableDeferred<Unit>().also { it.complete(Unit) }
        val cancelled = CompletableDeferred<Unit>().also { it.cancel() }
        assertTrue(AgentEvent.AssistantText("response", persisted = confirmed).persistenceConfirmed())
        assertFalse(AgentEvent.AssistantText("response", persisted = cancelled).persistenceConfirmed())
        assertFalse(AgentEvent.AssistantText("response").persistenceConfirmed())
    }

    @Test
    fun toolErrorIsProcessedBeforeReturningTransportText() {
        val processed = ToolResult.Error("bounded", "BOUNDED")
        every { outputStore.process(toolCall.name, toolCall.id, any()) } returns processed
        val method = StatefulAgentWorkflow::class.java.getDeclaredMethod("toolError", ToolCall::class.java,
            String::class.java, String::class.java)
        method.isAccessible = true
        assertEquals(processed.toTransportString(), method.invoke(workflow, toolCall, "original", "ORIGINAL"))
        verify(exactly = 1) {
            outputStore.process(
                toolCall.name,
                toolCall.id,
                ToolResult.Error("original", "ORIGINAL")
            )
        }
    }

    @Test
    fun toolErrorDoesNotSwallowCancellationFromOutputProcessing() {
        every { outputStore.process(any(), any(), any()) } throws CancellationException("cancelled")
        val method = StatefulAgentWorkflow::class.java.getDeclaredMethod("toolError", ToolCall::class.java,
            String::class.java, String::class.java)
        method.isAccessible = true
        try {
            method.invoke(workflow, toolCall, "original", "ORIGINAL")
            fail("Cancellation must propagate")
        } catch (e: java.lang.reflect.InvocationTargetException) {
            assertTrue(e.cause is CancellationException)
        }
    }

    @Test
    fun userRejectionProducesSideEffectWithoutProcessingOutputInReducer() {
        val state = StatefulAgentWorkflow.AgentSessionState(batchToolCalls = listOf(toolCall),
            pendingPermissionCalls = listOf(toolCall))
        val action = StatefulAgentWorkflow.AgentAction.PermissionBatchEvaluated(
            emptyList(),
            emptyMap(),
            userRejected = true
        )
        val result = workflow.reduce(state, action)
        assertEquals("RejectToolBatch", (result.second as List<*>).single()!!.javaClass.simpleName)
        verify(exactly = 0) { outputStore.process(any(), any(), any()) }
    }

    @Test
    fun reducerUsesProcessedDenialWithoutTouchingOutputStore() {
        val denied = ToolResult.Error("bounded", "TOOL_NOT_ALLOWED").toTransportString()
        val state = StatefulAgentWorkflow.AgentSessionState(batchToolCalls = listOf(toolCall),
            pendingPermissionCalls = listOf(toolCall))
        val action = StatefulAgentWorkflow.AgentAction.PermissionBatchEvaluated(
            approved = emptyList(),
            rejectedResults = mapOf(
                toolCall.id to StatefulAgentWorkflow.ToolBatchResult(toolCall.id, toolCall.name, denied, true)
            )
        )
        val result = workflow.reduce(state, action)
        val next = result.first
        assertEquals(denied, next.rejectedToolResults.getValue(toolCall.id).result)
        verify(exactly = 0) { outputStore.process(any(), any(), any()) }
    }

    @Test fun strictRoleDiscoversOrdinaryToolsBeforeTheirSchemasReachTheProvider() = runTest {
        val discovery = com.aharou.feature.agent.domain.tool.ToolSearchTool(Lazy { registry })
        val read = FakeEchoTool()
        registry.register(discovery.name, discovery)
        registry.register(read.name, read)
        val definition =
            AgentDefinition(
                name = "strict",
                description = "reader",
                allowedTools = listOf("echo"),
                prompt = ""
            )
        coEvery { metadata.resolve(any(), any(), any()) } returns
            ModelMetadata("model", contextTokens = 1000, supportsTools = true)
        val turn = runToolBatchTurn(discovery, listOf(ToolCall("discover", discovery.name,
            mapOf("query" to JsonPrimitive("echo")))), context.copy(agentDefinition = definition), listOf(read))
        assertEquals(listOf("tool_search"), turn.schemas.first().map { it.name })
        assertEquals(setOf("tool_search", "echo"), turn.schemas.last().map { it.name }.toSet())
        assertFalse(turn.finished.single().isError)
    }

    @Test
    fun manualCompactionWithIndependentModelPreservesMainRequestBudget() = runTest {
        prepare(flow {})
        val tool = mockk<AgentTool> {
            every { name } returns "readFile"
            every { deferredLoading } returns false
        }
        registry.register("readFile", tool)
        registry.activate(listOf("readFile"), context)
        val history = listOf(AgentMessage.UserMessage(content = "one"),
            AgentMessage.AssistantMessage(content = "two"), AgentMessage.UserMessage(content = "three"))
        coEvery { persistence.buildHistory("session", "__manual_compress__") } returns history
        val summaryConfig = config.copy(id = "summary-provider", selectedModel = "summary-model")
        val summaryProvider = mockk<AIProvider>(relaxed = true) {
            every { providerId } returns summaryConfig.id
            every { model } returns summaryConfig.effectiveModel
        }
        coEvery { compactionSettings.getCompactionProviderId() } returns summaryConfig.id
        coEvery { compactionSettings.getCompactionModel() } returns summaryConfig.effectiveModel
        coEvery { providers.getProviderById(summaryConfig.id) } returns summaryConfig
        coEvery { providerFactory.create(summaryConfig, "session") } returns summaryProvider
        val mainSystem = slot<String>()
        val mainTools = slot<List<AgentTool>>()
        coEvery { compactor.compactIfNeeded(history, summaryProvider, "session", true, provider,
            capture(mainSystem), capture(mainTools), 0, null, any()) } returns CompactionResult(history, true)
        assertTrue(workflow.compactSession("session") {})
        assertEquals("system", mainSystem.captured)
        assertEquals(listOf(tool), mainTools.captured)
        coVerify(exactly = 1) { compactor.compactIfNeeded(history, summaryProvider, "session", true,
            provider, "system", listOf(tool), 0, null, any()) }
    }

    @Test
    fun manualCompactionWithoutDefinitionIncludesNestedTask() = runTest {
        verifyManualToolFiltering(parentId = "parent", expectedNames = listOf("readFile", "task", "messageParent"))
    }

    @Test
    fun manualCompactionForMainSessionKeepsDirectChildMessaging() = runTest {
        verifyManualToolFiltering(parentId = null, expectedNames = listOf("readFile", "task", "messageParent"))
    }

    private suspend fun verifyManualToolFiltering(parentId: String?, expectedNames: List<String>) {
        prepare(flow {})
        val allTools = listOf("readFile", "task", "messageParent").map { toolName ->
            mockk<AgentTool> {
                every { name } returns toolName
                every { deferredLoading } returns false
            }.also { registry.register(toolName, it) }
        }
        coEvery { sessions.getSessionById("session") } returns ChatSessionEntity("session", "Session", 0, 0,
            workspacePath = "/workspace", providerId = "provider", model = "model", parentId = parentId)
        coEvery { persistence.buildHistory("session", "__manual_compress__") } returns listOf(
            AgentMessage.UserMessage(content = "one"), AgentMessage.AssistantMessage(content = "two"),
            AgentMessage.UserMessage(content = "three"))
        // ToolRegistry.getAvailableTools() 按名字排序返回（工具列表是前缀缓存最靠前的一段，顺序必须稳定），
        // 所以这里不能按注册顺序断言。
        registry.activate(allTools.map { it.name }, context)
        val expectedTools = allTools.filter { it.name in expectedNames }.sortedBy { it.name }
        coEvery { compactor.compactIfNeeded(any(), provider, "session", true, provider,
            "system", expectedTools, 0, null, any()) } answers { CompactionResult(firstArg(), true) }
        assertTrue(workflow.compactSession("session") {})
        coVerify(exactly = 1) { compactor.compactIfNeeded(any(), provider, "session", true, provider,
            "system", expectedTools, 0, null, any()) }
    }

    @Test
    fun manualCompactionRestoresDisabledSubagentDefinitionModeAndFilteredTools() = runTest {
        prepare(flow {})
        val definition = AgentDefinition("disabled-agent", "", allowedTools = listOf("readFile"), prompt = "read")
        val readTool = mockk<AgentTool> {
            every { name } returns "readFile"
            every { deferredLoading } returns false
        }
        val taskTool = mockk<AgentTool> {
            every { name } returns "task"
            every { deferredLoading } returns false
        }
        registry.register("readFile", readTool)
        registry.register("task", taskTool)
        registry.activate(listOf("readFile", "task"), context)
        coEvery { sessions.getSessionById("session") } returns ChatSessionEntity("session", "Session", 0, 0,
            workspacePath = "/workspace", providerId = "provider", model = "model", mode = "AUTO",
            parentId = "parent", subagentType = "disabled-agent")
        every { prompts.toolAccess("/workspace", "disabled-agent", true) } returns
            RoleToolAccess(listOf(definition), "disabled-agent", true)
        coEvery { persistence.buildHistory("session", "__manual_compress__") } returns listOf(
            AgentMessage.UserMessage(content = "one"), AgentMessage.AssistantMessage(content = "two"),
            AgentMessage.UserMessage(content = "three"))
        val promptContext = slot<AgentContext>()
        every { prompts.build(capture(promptContext), any()) } returns "subagent system"
        coEvery { compactor.compactIfNeeded(any(), provider, "session", true, provider,
            "subagent system", listOf(readTool), 0, null, any()) } answers { CompactionResult(firstArg(), true) }
        assertTrue(workflow.compactSession("session") {})
        assertEquals(AgentMode.AUTO, promptContext.captured.mode)
        assertEquals("/workspace", promptContext.captured.projectRoot)
        assertSame(definition, promptContext.captured.agentDefinition)
        coVerify(exactly = 1) { compactor.compactIfNeeded(any(), provider, "session", true, provider,
            "subagent system", listOf(readTool), 0, null, any()) }
    }

    // ───────────────────────── 批内去重（executeToolBatchEffect） ─────────────────────────

    /**
     * 批内去重：同一响应里两条同名同参调用只执行第一次，第二条补 DUPLICATE_TOOL_CALL 错误。
     * 两条结果都必须按 toolCalls 原顺序回填——tool 消息条数必须与 assistant(toolCalls) 对齐，否则 API 报 400。
     */
    @Test
    fun duplicateToolCallsInOneBatchExecuteTheFirstOnlyAndKeepResultOrder() = runTest {
        val tool = FakeEchoTool()
        val turn = runToolBatchTurn(tool, listOf(
            ToolCall("dup-1", "echo", mapOf("text" to JsonPrimitive("same"))),
            ToolCall("dup-2", "echo", mapOf("text" to JsonPrimitive("same")))
        ))

        assertEquals("同名同参只应执行第一次", 1, tool.executions.size)
        assertEquals(listOf("dup-1", "dup-2"), turn.finished.map { it.id })
        assertFalse("第一条是真实执行结果", turn.finished[0].isError)
        assertTrue("第二条应带重复调用错误码", turn.finished[1].result.contains("DUPLICATE_TOOL_CALL"))
        assertTrue(turn.finished[1].isError)

        val toolMessages = turn.secondRoundMessages.filterIsInstance<AgentMessage.ToolResultMessage>()
        assertEquals("tool 消息条数必须等于 toolCalls 条数", 2, toolMessages.size)
        assertEquals(listOf("dup-1", "dup-2"), toolMessages.map { it.id })
        assertTrue(toolMessages[1].result.contains("DUPLICATE_TOOL_CALL"))
    }

    @Test
    fun scriptTemplateDeniedByPolicyDoesNotReachExecutor() = runTest {
        val executor = mockk<ExecuteCommandTool> { every { parameters } returns emptyMap() }
        val appContext = mockk<Context> { every { filesDir } returns temp.root }
        val definition = ScriptToolDefinition(
            "templated", "Run template", "printf %s {{text}}\ncat /workspace/example", templateMode = true,
            parameters = listOf(CustomToolParameter("text", CustomToolParameterType.STRING, "Text", required = true)),
        )
        ScriptToolManager(appContext, executor, registry).add(definition)
        val tool = requireNotNull(registry.getTool(definition.toolName))
        val rules = mockk<PermissionRulesRepository>()
        coEvery { rules.loadEffectiveFor(any()) } returns listOf(
            PermissionRule("Bash", "cat /workspace/example", PermissionDecision.DENY),
        )
        val policy = ToolPermissionPolicyEngine(rules, mockk(relaxed = true))
        val args = mapOf("tool_title" to JsonPrimitive("Run script"), "text" to JsonPrimitive("safe value"))
        val turn = runToolBatchTurn(tool, listOf(ToolCall("denied", tool.name, args))) {
            coEvery { policyEngine.evaluate(any(), any(), any(), any(), any(), any()) } coAnswers {
                policy.evaluate(firstArg(), secondArg(), thirdArg(), arg(3), arg(4), arg(5))
            }
        }
        val result = turn.finished.single()
        assertEquals("denied", result.id)
        assertTrue(result.isError)
        assertEquals(
            "SYSTEM_DENIED",
            Json.parseToJsonElement(result.result).jsonObject["code"]?.jsonPrimitive?.content,
        )
        coVerify(exactly = 0) { executor.executeWithContext(any(), any()) }
    }

    /** 参数不同就是两个不同调用，去重不能把它们合并。 */
    @Test
    fun sameBatchWithDifferentArgumentsExecutesEveryCall() = runTest {
        val tool = FakeEchoTool()
        val turn = runToolBatchTurn(tool, listOf(
            ToolCall("arg-1", "echo", mapOf("text" to JsonPrimitive("one"))),
            ToolCall("arg-2", "echo", mapOf("text" to JsonPrimitive("two")))
        ))

        assertEquals("参数不同应为两次真调用", 2, tool.executions.size)
        assertEquals(listOf("arg-1", "arg-2"), turn.finished.map { it.id })
        assertFalse(turn.finished.any { it.isError })

        val toolMessages = turn.secondRoundMessages.filterIsInstance<AgentMessage.ToolResultMessage>()
        assertEquals(2, toolMessages.size)
        assertFalse(toolMessages.any { it.result.contains("DUPLICATE_TOOL_CALL") })
    }

    // ───────────────────── Reducer：ToolBatchFinished 结果回填 ─────────────────────

    /**
     * 回填必须按 batchToolCalls 原顺序，而不是执行结果返回的顺序：
     * assistant(toolCalls) 与后续 tool 消息一旦错位，OpenAI 会直接 400。
     */
    @Test
    fun toolBatchFinishedBackfillsEveryResultInBatchOrder() {
        val first = ToolCall("call-1", "readFile", emptyMap())
        val second = ToolCall("call-2", "grep", emptyMap())
        val third = ToolCall("call-3", "list", emptyMap())
        val state = StatefulAgentWorkflow.AgentSessionState(
            messages = listOf(AgentMessage.UserMessage(content = "hi")),
            batchToolCalls = listOf(first, second, third),
            pendingPermissionCalls = listOf(first, second, third),
            approvedToolCalls = listOf(first, second, third)
        )
        val shuffledResults = listOf(
            StatefulAgentWorkflow.ToolBatchResult("call-3", "list", "third", false),
            StatefulAgentWorkflow.ToolBatchResult("call-1", "readFile", "first", false),
            StatefulAgentWorkflow.ToolBatchResult("call-2", "grep", "second", false)
        )

        val (next, effects) = workflow.reduce(
            state, StatefulAgentWorkflow.AgentAction.ToolBatchFinished(shuffledResults)
        )

        val toolMessages = next.messages.filterIsInstance<AgentMessage.ToolResultMessage>()
        assertEquals(3, toolMessages.size)
        assertEquals(listOf("call-1", "call-2", "call-3"), toolMessages.map { it.id })
        assertEquals(listOf("first", "second", "third"), toolMessages.map { it.result })
        assertEquals(4, next.messages.size)
        assertTrue("批次结束后待办状态必须清空", next.batchToolCalls.isEmpty())
        assertTrue(next.pendingPermissionCalls.isEmpty())
        assertTrue(next.approvedToolCalls.isEmpty())
        assertTrue(next.rejectedToolResults.isEmpty())
        assertEquals(3, next.totalToolCalls)
        assertFalse(next.isFinished)
        assertEquals(
            "成功批次要继续请求下一轮",
            listOf(StatefulAgentWorkflow.AgentSideEffect.CallLlm), effects
        )
    }

    /** 策略拒绝项没有执行结果，回填时优先用拒绝结果（真实原因不能被执行结果覆盖）。 */
    @Test
    fun toolBatchFinishedPrefersPolicyRejectionOverExecutionResult() {
        val allowed = ToolCall("call-1", "readFile", emptyMap())
        val denied = ToolCall("call-2", "grep", emptyMap())
        val rejection = StatefulAgentWorkflow.ToolBatchResult("call-2", "grep", "被项目安全规则拒绝", true)
        val state = StatefulAgentWorkflow.AgentSessionState(
            batchToolCalls = listOf(allowed, denied),
            rejectedToolResults = mapOf(denied.id to rejection)
        )

        val (next, _) = workflow.reduce(
            state,
            StatefulAgentWorkflow.AgentAction.ToolBatchFinished(listOf(
                StatefulAgentWorkflow.ToolBatchResult("call-1", "readFile", "ok", false),
                StatefulAgentWorkflow.ToolBatchResult("call-2", "grep", "本不该被执行", false)
            ))
        )

        val toolMessages = next.messages.filterIsInstance<AgentMessage.ToolResultMessage>()
        assertEquals(listOf("call-1", "call-2"), toolMessages.map { it.id })
        assertEquals("ok", toolMessages[0].result)
        assertEquals("被项目安全规则拒绝", toolMessages[1].result)
    }

    /** 单个工具报错不是本轮终止条件：结果照常回填、批次状态照常清空，循环继续问下一轮。 */
    @Test
    fun toolBatchFinishedWithErrorResultKeepsLoopRunning() {
        val call = ToolCall("call-1", "readFile", emptyMap())
        val state = StatefulAgentWorkflow.AgentSessionState(batchToolCalls = listOf(call))

        val (next, effects) = workflow.reduce(
            state,
            StatefulAgentWorkflow.AgentAction.ToolBatchFinished(listOf(
                StatefulAgentWorkflow.ToolBatchResult("call-1", "readFile", "工具执行失败", true)
            ))
        )

        assertFalse("工具报错不应直接结束本轮", next.isFinished)
        assertNull(next.error)
        assertNull(next.errorCode)
        assertTrue(next.batchToolCalls.isEmpty())
        val toolMessages = next.messages.filterIsInstance<AgentMessage.ToolResultMessage>()
        assertEquals(1, toolMessages.size)
        assertEquals("工具执行失败", toolMessages.single().result)
        assertEquals(
            listOf(StatefulAgentWorkflow.AgentSideEffect.CallLlm), effects
        )
    }

    // ───────────────────── Reducer：ToolBatchFinished 的循环判定 ─────────────────────

    /** 连续 30 次同参同结果是熔断级：本批结果先补完（不留孤儿 tool_call），再以错误结束本轮且不再请求下一轮。 */
    @Test
    fun toolBatchFinishedCircuitBreaksOnRepeatedIdenticalResults() {
        val lastCall = loopCall(30)
        val state = StatefulAgentWorkflow.AgentSessionState(
            messages = loopHistory(29) + loopAssistant(30),
            batchToolCalls = listOf(lastCall)
        )

        val (next, effects) = workflow.reduce(
            state,
            StatefulAgentWorkflow.AgentAction.ToolBatchFinished(listOf(
                StatefulAgentWorkflow.ToolBatchResult(lastCall.id, lastCall.name, "same", false)
            ))
        )

        assertTrue("熔断要终止本轮", next.isFinished)
        assertEquals(TOOL_LOOP_CIRCUIT_BREAK_CODE, next.errorCode)
        assertEquals(toolLoopCircuitBreakText("readFile", 30), next.error)
        assertTrue("熔断后不再请求下一轮", effects.isEmpty())
        assertTrue(next.batchToolCalls.isEmpty())
        assertEquals(
            "熔断也要把本批结果补齐，不能留下孤儿 tool_call",
            1, next.messages.count { it is AgentMessage.ToolResultMessage && it.id == lastCall.id }
        )
    }

    /** 刚跨过警告阈值的那一批注入一次循环提醒（带固定 id 前缀，便于判定窗口识别）。 */
    @Test
    fun toolBatchFinishedInjectsLoopWarningOnceWhenCrossingThreshold() {
        val lastCall = loopCall(10)
        val state = StatefulAgentWorkflow.AgentSessionState(
            messages = loopHistory(ToolLoopThresholds.WARNING - 1) + loopAssistant(10),
            batchToolCalls = listOf(lastCall)
        )

        val (next, effects) = workflow.reduce(
            state,
            StatefulAgentWorkflow.AgentAction.ToolBatchFinished(listOf(
                StatefulAgentWorkflow.ToolBatchResult(lastCall.id, lastCall.name, "same", false)
            ))
        )

        val nudges = next.messages.filterIsInstance<AgentMessage.UserMessage>()
            .filter { it.id.startsWith(TOOL_LOOP_NUDGE_ID) }
        assertEquals(1, nudges.size)
        assertEquals("$TOOL_LOOP_NUDGE_ID-${ToolLoopThresholds.WARNING}", nudges.single().id)
        assertEquals(toolLoopWarningText("readFile", ToolLoopThresholds.WARNING), nudges.single().content)
        assertFalse(next.isFinished)
        assertEquals(listOf(StatefulAgentWorkflow.AgentSideEffect.CallLlm), effects)
    }

    /** 已站在阈值之上的后续批次不再重复提醒，否则每批插一句会把上下文刷满。 */
    @Test
    fun toolBatchFinishedDoesNotRepeatLoopWarningAboveThreshold() {
        val history = loopHistory(ToolLoopThresholds.WARNING) + AgentMessage.UserMessage(
            id = "$TOOL_LOOP_NUDGE_ID-${ToolLoopThresholds.WARNING}",
            content = toolLoopWarningText("readFile", ToolLoopThresholds.WARNING)
        )
        val lastCall = loopCall(11)
        val state = StatefulAgentWorkflow.AgentSessionState(
            messages = history + loopAssistant(11),
            batchToolCalls = listOf(lastCall)
        )

        val (next, _) = workflow.reduce(
            state,
            StatefulAgentWorkflow.AgentAction.ToolBatchFinished(listOf(
                StatefulAgentWorkflow.ToolBatchResult(lastCall.id, lastCall.name, "same", false)
            ))
        )

        val nudges = next.messages.filterIsInstance<AgentMessage.UserMessage>()
            .filter { it.id.startsWith(TOOL_LOOP_NUDGE_ID) }
        assertEquals("只保留既有那条提醒", 1, nudges.size)
        assertEquals("本批只多了 assistant 与一条工具结果", history.size + 2, next.messages.size)
    }

    /** 循环判定用的同一调用：同工具、同参数、同结果。 */
    private fun loopCall(index: Int) =
        ToolCall("loop-$index", "readFile", mapOf("path" to JsonPrimitive("/a.txt")))

    /**
     * 本批对应的 assistant 消息：真实循环里 reduce(LlmResponse) 会先把它写进 messages，
     * 循环判定要靠它反查调用参数（没有这条，最后的工具结果会被当作找不到调用的孤儿而跳过）。
     */
    private fun loopAssistant(index: Int) = AgentMessage.AssistantMessage(
        id = "assistant-$index",
        content = "",
        toolCalls = listOf(loopCall(index))
    )

    /**
     * 构造「同一调用同参同结果连续重复 [repeats] 次」的历史。
     * 开头先放一条卡死提示，压掉 reducer 里与循环判定无关的卡死注入，让断言只盯循环分支。
     */
    private fun loopHistory(repeats: Int, result: String = "same"): List<AgentMessage> =
        listOf(AgentMessage.UserMessage(content = STUCK_NUDGE_TEXT)) + (1..repeats).flatMap { index ->
            val call = loopCall(index)
            listOf(
                AgentMessage.AssistantMessage(id = "assistant-$index", content = "", toolCalls = listOf(call)),
                AgentMessage.ToolResultMessage(id = call.id, toolName = call.name, result = result)
            )
        }

    /**
     * 跑一轮「LLM 返回一批工具调用 → 执行 → 再问一次 LLM」的真实循环。
     * 首轮响应带 [calls]，次轮收尾成普通文本；返回的事件列表、工具完成事件与第二轮请求消息可供断言。
     */
    @Test fun transientResumeFlagReachesActualProviderMessages() = runTest {
        val tool = object : AgentTool() {
            override val name = "fixture"
            override val description = "fixture"
            override val parameters: Map<String, ToolParameter> = emptyMap()
            override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext) =
                ToolResult.Success(JsonPrimitive("ok"))
        }
        val turn = runToolBatchTurn(tool, listOf(ToolCall("c", tool.name, emptyMap())),
            context.copy(currentInputCountsAsRound = false))
        val request = turn.secondRoundMessages.filterIsInstance<AgentMessage.UserMessage>().first {
            it.content.startsWith("request")
        }
        assertFalse(request.countsAsRound)
    }

    private suspend fun runToolBatchTurn(
        tool: AgentTool,
        calls: List<ToolCall>,
        runContext: AgentContext = context,
        additionalTools: List<AgentTool> = emptyList(),
        followUpCalls: List<ToolCall> = emptyList(),
        configure: () -> Unit = {
        }
    ): ToolBatchTurn {
        val sentMessages = mutableListOf<List<AgentMessage>>()
        val schemas = mutableListOf<List<AgentTool>>()
        var round = 0
        prepare(flow {})
        coEvery { sessions.getSessionById("session") } returns ChatSessionEntity("session", "Session", 0, 0,
            workspacePath = "/workspace", providerId = "provider", model = "model",
            mode = runContext.mode.name, modeBeforePlan = runContext.modeBeforePlan?.name)
        // 策略放行 + 工具默认 AUTO_APPROVE：本批直接进入并行执行，不经过弹窗。
        coEvery { policyEngine.evaluate(any(), any(), any(), any(), any(), any()) } returns
            ToolPermissionPolicyEngine.EvalResult(ToolPermissionPolicyEngine.Verdict.ALLOW, emptyList())
        coEvery { metadata.resolve(any(), any(), any()) } returns
            com.aharou.feature.settings.domain.model.ModelMetadata("model", contextTokens = 100_000,
                supportsTools = true)
        every { outputStore.process(any(), any(), any()) } answers { arg<ToolResult>(2) }
        every { provider.completeStream(any(), any(), any(), any()) } answers {
            sentMessages.add(arg<List<AgentMessage>>(1))
            schemas.add(arg<List<AgentTool>>(2))
            val response = when (round++) {
                0 -> AIResponse("", calls)
                1 -> if (followUpCalls.isEmpty()) AIResponse("done") else AIResponse("", followUpCalls)
                else -> AIResponse("done")
            }
            flow { emit(AIStreamChunk.Final(response)) }
        }
        configure()
        val finished = mutableListOf<AgentEvent.ToolCallFinished>()
        val events = mutableListOf<AgentEvent>()
        val offered = listOf(tool) + additionalTools
        val allowed = runContext.agentDefinition?.filterToolNames(offered.map { it.name }) ?: offered.map { it.name }
        workflow.executeEvents("request", runContext, offered.filter { it.name in allowed }).collect { event ->
            events.add(event)
            when (event) {
                is AgentEvent.AssistantText -> event.persisted?.complete(Unit)
                is AgentEvent.ToolCallFinished -> {
                    finished.add(event)
                    event.persisted?.complete(Unit)
                }
                else -> Unit
            }
        }
        val expectedCalls = if (followUpCalls.isEmpty()) 2 else 3
        assertEquals("用例应恰好跑 $expectedCalls 轮 LLM 调用", expectedCalls, sentMessages.size)
        return ToolBatchTurn(finished, sentMessages[1], schemas, events)
    }

    private suspend fun withWorkflowTestDispatchers(dispatcher: CoroutineDispatcher, block: suspend () -> Unit) {
        // IO 与 Default 同归虚拟时钟，免提交屏障断言早于后台任务。
        mockkStatic(Dispatchers::class)
        try {
            every { Dispatchers.IO } returns dispatcher
            every { Dispatchers.Default } returns dispatcher
            block()
        } finally {
            unmockkStatic(Dispatchers::class)
        }
    }

    private inner class DurabilityTurn {
        val tool = FakeEchoTool()
        private val call = ToolCall("durable-call", tool.name, emptyMap())
        private val assistantRows = mutableMapOf<String, List<ToolCall>>()
        private val resultRows = mutableMapOf<String, String>()
        val intentCommitted: Boolean get() = assistantRows.values.any { call in it }
        val resultCommitted: Boolean get() = call.id in resultRows
        var providerRequests = 0
            private set
        var beforeIntentWrite: suspend () -> Unit = {}
        var beforeResultWrite: suspend () -> Unit = {}
        val request = AgentTurnRequest("session", "request", projectRoot = "/workspace", skipTitleUpdate = true)
        val runner: AgentTurnRunner

        init {
            prepare(flow {})
            coEvery { policyEngine.evaluate(any(), any(), any(), any(), any(), any()) } returns
                ToolPermissionPolicyEngine.EvalResult(ToolPermissionPolicyEngine.Verdict.ALLOW, emptyList())
            coEvery { metadata.resolve(any(), any(), any()) } returns
                ModelMetadata("model", contextTokens = 100_000, supportsTools = true)
            every { outputStore.process(any(), any(), any()) } answers { arg<ToolResult>(2) }
            every { provider.completeStream(any(), any(), any(), any()) } answers {
                val round = ++providerRequests
                flow {
                    if (round == 1) emit(AIStreamChunk.Final(AIResponse("", listOf(this@DurabilityTurn.call))))
                    else awaitCancellation()
                }
            }
            coEvery { sessions.touch(any(), any()) } returns Unit
            coEvery { persistence.buildHistory("session", any()) } returns emptyList()
            coEvery {
                persistence.persist("session", MessageRole.ASSISTANT, any(), id = any(), toolCalls = any(),
                    reasoning = any(), signature = any(), thinkingBlocksJson = any(), attachments = any(),
                    inputTokens = any(), outputTokens = any(), cachedInputTokens = any())
            } coAnswers {
                beforeIntentWrite()
                assistantRows[arg(3)] = arg(4)
            }
            coEvery {
                persistence.persist("session", MessageRole.TOOL, any(), id = any(), toolCallId = any(),
                    toolName = any(), toolArgs = any(), isError = any(), attachments = any())
            } coAnswers {
                beforeResultWrite()
                resultRows[arg(5)] = arg(2)
            }
            runner = AgentTurnRunner(
                workflow,
                mockk { every { getAvailableTools(any()) } returns listOf(tool) },
                mockk(relaxed = true),
                mockk(relaxed = true), defaultModelSettingsRepository, mockk(relaxed = true), sessions,
                ProjectTaskExecutionCoordinator(), mockk(relaxed = true), persistence,
                mockk(relaxed = true),
                mockk {
                    every { toolAccess(any(), any(), any()) } returns
                        com.aharou.feature.agent.domain.subagent.RoleToolAccess(emptyList(), null, false)
                },
                mockk(relaxed = true),
                mockk { every { pathsFor("session") } returns null },
                mockk {
                    every { current } returns MutableStateFlow(null)
                    every { workspaces } returns MutableStateFlow(emptyList())
                },
                mockk { coEvery { takeAnswered("session") } returns emptyList() },
                mockk {
                    coEvery { snapshotForProject(any()) } returns
                        com.aharou.feature.agent.domain.tool.custom.ToolSettingsStore.Snapshot()
                    every { visible(any(), any(), any()) } answers { firstArg() }
                },
                mockk(relaxed = true)
            )
        }
    }

    private class ToolBatchTurn(
        val finished: List<AgentEvent.ToolCallFinished>,
        /** 第二轮请求发给模型的完整消息列表：用来核对 tool 结果条数与顺序。 */
        val secondRoundMessages: List<AgentMessage>, val schemas: List<List<AgentTool>>,
        val events: List<AgentEvent>
    )

    /**
     * 真实工具实现（不用 mock）：token 估算会读 name / description / toJsonSchema()，
     * mock 要逐项打桩，真实子类更接近生产路径且不会因为漏桩而抛 MockKException。
     */
    private class FakeEchoTool : AgentTool() {
        override val name = "echo"
        override val description = "测试用回声工具"
        override val parameters: Map<String, ToolParameter> = emptyMap()
        val executions = mutableListOf<Map<String, JsonElement>>()

        override suspend fun executeWithContext(
            args: Map<String, JsonElement>,
            context: AgentContext
        ): ToolResult {
            executions.add(args)
            return ToolResult.Success(JsonPrimitive("ok"))
        }
    }
}
