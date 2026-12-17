package com.aharou.feature.agent.domain.mobileagent

import android.app.Application
import com.aharou.core.util.AILogger
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.data.remote.openai.ChatCompletionRequest
import com.aharou.feature.agent.data.remote.openai.ChatCompletionResponse
import com.aharou.feature.agent.data.remote.openai.Choice
import com.aharou.feature.agent.data.remote.openai.OpenAIApi
import com.aharou.feature.agent.data.remote.openai.OpenAIChatMessage
import com.aharou.feature.agent.domain.context.ContextLibraryRepository
import com.aharou.feature.agent.domain.provider.ProviderRequestLimiter
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.settings.data.remote.ModelMetadataService
import com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aharou.feature.settings.data.repository.GeneralSettingsRepository
import com.aharou.feature.settings.data.repository.ProviderKeyRotator
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelMetadata
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class MobileOperatorProviderConfigTest {
    private val api = mockk<OpenAIApi>()
    private val providers = mockk<AIProviderRepository>()
    private val defaults = mockk<DefaultModelSettingsRepository>()
    private val metadata = mockk<ModelMetadataService>()
    private val settings = mockk<GeneralSettingsRepository>()
    private val keys = mockk<ProviderKeyRotator>()
    private val sessions = mockk<SessionUseCase>()
    private val prompts = mockk<ContextLibraryRepository>()
    private val requests = mutableListOf<ChatCompletionRequest>()
    private val urls = mutableListOf<String>()
    private val selected = AIProviderConfig(
        id = "p", name = "vision", type = ProviderType.OPENAI,
        apiKey = "", baseUrl = "https://vision.example.invalid/", defaultModel = "friendly-vision",
        selectedModel = "friendly-vision", models = listOf("friendly-vision"), requestMiddleware = MIDDLEWARE
    )
    private val malformed = ChatCompletionResponse(
        id = "parse-retry", `object` = "chat.completion", created = 0, model = "actual-vision",
        choices = listOf(Choice(0, OpenAIChatMessage("assistant", "<think>hidden</think>ok"), null, "stop")),
        usage = null
    )
    private val hand = object : MobileHand {
        override suspend fun prepare(component: String?): String? {
            check(component == null) { "test must not launch an app" }
            return null
        }

        override suspend fun observe() = HandObservation(
            caption = "fixture screen", image = null, width = 1080, height = 1920
        )

        override suspend fun act(args: Map<String, JsonElement>): HandActResult =
            error("test must stop at the API boundary before any action")
    }

    @Before
    fun setUp() {
        mockkObject(FileLogger, AILogger)
        every { FileLogger.w(any(), any()) } returns Unit
        every { AILogger.logRequest(any(), any(), any(), any(), any(), any()) } returns 0
        every { AILogger.logResponse(any(), any(), any(), any()) } returns Unit
        every { AILogger.logError(any(), any(), any(), any()) } returns Unit
        coEvery { metadata.resolve(any(), any(), any()) } coAnswers {
            ModelMetadata(
                id = thirdArg(), providerId = firstArg(), contextTokens = 8192,
                outputTokens = 4096, supportsVision = true, supportsCustomTemperature = false
            )
        }
        coEvery { settings.privacyMaskingEnabled() } returns false
        coEvery { settings.firstByteTimeoutMs() } returns 1000L
        coEvery { settings.streamIdleTimeoutMs() } returns 0L
        coEvery { settings.maxNetworkRetries() } returns 0
        coEvery { keys.activeKey(any(), any()) } returns ""
        every { prompts.resolvePromptForContext(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            when (firstArg<String>()) {
                "agent/mobile-operator-system.md" -> "A\u200BB"
                "agent/mobile-operator-input.md" -> "fixture observation"
                "agent/mobile-operator-format-retry.md" -> "return a valid action"
                else -> error("unexpected prompt")
            }
        }
    }

    @After
    fun tearDown() {
        unmockkObject(FileLogger, AILogger)
    }

    @Test
    fun firstRequestUsesSelectedMiddlewareAtRealAdapterBoundary() = runBlocking {
        capture(createOperator())
        assertSelectedRequest(requests.single())
        assertEquals("AB", requests.single().messages.single { it.role == "system" }.content)
        assertEquals("friendly-vision", selected.effectiveModel)
        assertEquals(MIDDLEWARE, selected.requestMiddleware)
    }

    @Test
    fun parseRetryStripsAssistantThinkOnlyOnOutboundCopy() = runBlocking {
        capture(createOperator(malformedFirst = true))
        assertEquals(2, requests.size)
        assertEquals("ok", requests[1].messages.single { it.role == "assistant" }.content)
        assertEquals("<think>hidden</think>ok", malformed.choices.single().message?.content)
        assertEquals("return a valid action", requests[1].messages.last().content)
    }

    @Test
    fun modelOverrideUsesItsOwnProviderMiddlewareInsteadOfMainConfig() = runBlocking {
        val main = selected.copy(
            id = "main", baseUrl = "https://main.example.invalid/", defaultModel = "main-friendly",
            selectedModel = "main-friendly", models = listOf("main-friendly"),
            requestMiddleware = MIDDLEWARE.replace("friendly-vision", "main-friendly")
                .replace("actual-vision", "main-actual").replace("\"p\"", "\"main\"")
                .replace("0.2", "0.8").replace("\"value\":17", "\"value\":101")
        )
        capture(createOperator(main = main), modelOverride = "friendly-vision")
        assertTrue(urls.single().startsWith(selected.baseUrl))
        assertSelectedRequest(requests.single())
        assertEquals("AB", requests.single().messages.single { it.role == "system" }.content)
        coVerify(exactly = 1) { keys.activeKey(match { it.id == "p" }, "mobile-test") }
    }

    private fun createOperator(main: AIProviderConfig = selected, malformedFirst: Boolean = false): MobileOperator {
        coEvery { sessions.getSessionById("mobile-test") } returns ChatSessionEntity(
            id = "mobile-test", title = "test", createdAt = 0, updatedAt = 0,
            providerId = main.id, model = main.effectiveModel
        )
        coEvery { providers.getProviderById(main.id) } returns main
        coEvery { providers.getProviderById("p") } returns selected
        every { providers.getAllProviders() } returns flowOf(listOf(main, selected).distinctBy { it.id })
        coEvery { defaults.getDefaultProviderId() } returns main.id
        coEvery { defaults.getDefaultModel() } returns main.effectiveModel
        coEvery { api.createChatCompletion(any(), any(), any(), any()) } coAnswers {
            requests += arg<ChatCompletionRequest>(3)
            urls += firstArg<String>()
            if (malformedFirst && requests.size == 1) malformed else throw CapturedRequest()
        }
        val trace = mockk<MobileTrace>(relaxed = true)
        every { trace.id } returns "provider-config-test"
        val traceStore = mockk<MobileTraceStore>()
        every { traceStore.start(any(), any(), any()) } returns trace
        return MobileOperator(
            context = mockk(), traceStore = traceStore, aiProviderRepository = providers,
            providerRequestLimiter = ProviderRequestLimiter(), openAIApi = api,
            anthropicApi = mockk(), geminiApi = mockk(), modelMetadataService = metadata,
            generalSettingsRepository = settings, defaultModelSettingsRepository = defaults,
            providerKeyRotator = keys, contextLibrary = prompts, sessionUseCase = sessions,
            agentDefinitionRepository = mockk(), llmCallRecordDao = mockk(relaxed = true)
        )
    }

    private suspend fun capture(operator: MobileOperator, modelOverride: String? = null) {
        val outcome = operator.run(
            hand = hand, goal = "read fixture", app = null, maxSteps = 1,
            modelOverride = modelOverride, sessionId = "mobile-test"
        )
        assertTrue("expected API capture stop, got $outcome", outcome is OperatorOutcome.Failed)
        assertTrue((outcome as OperatorOutcome.Failed).message.contains("captured request"))
    }

    private fun assertSelectedRequest(request: ChatCompletionRequest) {
        assertEquals("actual-vision", request.model)
        assertEquals(0.2f, requireNotNull(request.temperature), 0.00001f)
        assertEquals(17, request.maxTokens)
        assertTrue(request.tools.isNullOrEmpty())
        assertTrue(!request.stream)
    }

    private class CapturedRequest : RuntimeException("captured request")

    private companion object {
        const val MIDDLEWARE =
            (
            """{"version":1,"enabled":true,""" +
            """"modelMap":{"friendly-vision":"actual-vision"},""" +
            """"paramOverrides":[{"path":"temperature","op":"SET",""" +
            """"value":0.2,"whenModel":"actual-vision","whenProvider":"p"},""" +
            """{"path":"max_tokens","op":"SET","value":17,""" +
            """"whenModel":"actual-vision","whenProvider":"p"}],""" +
            """"sanitizeSystemPrompt":true,"stripAssistantThink":true}"""
        )
    }
}
