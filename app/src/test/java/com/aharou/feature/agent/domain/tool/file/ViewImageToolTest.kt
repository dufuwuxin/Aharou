package com.aharou.feature.agent.domain.tool.file

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Base64
import com.aharou.core.util.AILogger
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.data.remote.openai.ChatCompletionRequest
import com.aharou.feature.agent.data.remote.openai.ChatCompletionResponse
import com.aharou.feature.agent.data.remote.openai.Choice
import com.aharou.feature.agent.data.remote.openai.OpenAIApi
import com.aharou.feature.agent.data.remote.openai.OpenAIChatMessage
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.provider.ProviderRequestLimiter
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.settings.data.remote.ModelMetadataService
import com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aharou.feature.settings.data.repository.GeneralSettingsRepository
import com.aharou.feature.settings.data.repository.VisionModelSettingsRepository
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelMetadata
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.workspace.domain.FileAccessProvider
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewImageToolTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val access = mockk<FileAccessProvider>(relaxed = true)
    private val providers = mockk<AIProviderRepository>()
    private val defaults = mockk<DefaultModelSettingsRepository>()
    private val metadata = mockk<ModelMetadataService>()
    private val sessions = mockk<SessionUseCase>()
    private lateinit var tool: ViewImageTool
    private val context = AgentContext(null, null, "/workspace", null, sessionId = "image-test")

    @Before
    fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.d(any(), any()) } returns Unit
        every { FileLogger.e(any(), any(), any()) } returns Unit
        every { access.forWorkspace("/workspace") } returns access
        coEvery { sessions.getSessionById("image-test") } returns ChatSessionEntity(
            id = "image-test", title = "test", createdAt = 0, updatedAt = 0,
            providerId = "provider", model = "vision-model"
        )
        coEvery { providers.getProviderById("provider") } returns AIProviderConfig(
            id = "provider", name = "test", type = ProviderType.OPENAI,
            apiKey = "test-key", baseUrl = "https://example.invalid", defaultModel = "default"
        )
        coEvery { defaults.getDefaultProviderId() } returns ""
        coEvery { defaults.getDefaultModel() } returns ""
        coEvery { metadata.resolve("provider", ProviderType.OPENAI, "vision-model") } returns ModelMetadata(
            id = "vision-model", providerId = "provider", contextTokens = 4096, supportsVision = true
        )
        tool = ViewImageTool(
            access, mockk(), mockk(), providers, defaults, mockk(), mockk(),
            mockk(), metadata, sessions, mockk(), mockk(), mockk(), mockk()
        )
    }

    @After
    fun tearDown() {
        unmockkObject(FileLogger)
    }

    @Test
    fun highBoundsLowByte4096EdgePng() {
        val source = png(4096, 16)
        assertTrue("fixture must exercise the original-byte fast path", source.length() < 512 * 1024)
        assertPayload(load(source, "high"), 1536, 512 * 1024)
    }

    @Test
    fun lowBoundsLowByte4096EdgePng() {
        assertPayload(load(png(4096, 16), "low"), 512, 96 * 1024)
    }

    @Test
    fun originalRejectsUnsupportedBmpMimeWithoutReadingBytes() {
        val source = bmp()
        val result = load(source, "original")

        assertTrue("BMP is not in the supported original MIME set: $result", result is ToolResult.Error)
        assertEquals("UNSUPPORTED_IMAGE", (result as ToolResult.Error).code)
        verify(exactly = 0) { access.readBytes(source.absolutePath) }
    }

    @Test
    fun originalRejectsImageAboveFourMiBWithoutReadingBytes() {
        val source = png(16, 16)
        val result = load(source, "original", reportedSize = 4L * 1024 * 1024 + 1)

        assertTrue("Oversized original must be rejected: $result", result is ToolResult.Error)
        assertEquals("IMAGE_TOO_LARGE", (result as ToolResult.Error).code)
        verify(exactly = 0) { access.readBytes(source.absolutePath) }
    }

    @Test
    fun highAndLowTranscodeBmpMimeToSupportedJpeg() {
        val source = bmp()

        for (detail in listOf("high", "low")) {
            val result = load(source, detail)
            assertTrue("$detail must transcode BMP input: $result", result is ToolResult.Success)
            assertPayload(result, if (detail == "low") 512 else 1536, if (detail == "low") 96 * 1024 else 512 * 1024)
        }
    }

    @Test
    fun originalPreserves4096EdgeAndExactPngBytes() {
        val source = png(4096, 16)
        val result = load(source, "original")
        assertTrue("original must load without compression: $result", result is ToolResult.Success)
        val image = (result as ToolResult.Success).images.single()
        assertEquals("image/png", image.mimeType)
        val bytes = Base64.decode(image.base64Data, Base64.DEFAULT)
        assertArrayEquals(source.readBytes(), bytes)
        val decoded = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            assertEquals(4096, decoded.width)
            assertEquals(16, decoded.height)
        } finally {
            decoded.recycle()
        }
    }

    @Test
    fun highEnforcesBinaryBudgetEvenWhenDimensionsFit() {
        val source = png(768, 768, noise = true)
        assertTrue("fixture must exceed high binary budget", source.length() > 512 * 1024)
        assertTrue("fixture must remain below original fast-path cap", source.length() < 4 * 1024 * 1024)
        assertPayload(load(source, "high"), 1536, 512 * 1024)
    }

    @Test
    fun lowEnforcesBinaryBudgetForHighEntropyPng() {
        assertPayload(load(png(512, 512, noise = true), "low"), 512, 96 * 1024)
    }

    @Test
    fun malformedPngReturnsStructuredError() {
        val source = temporaryFolder.newFile("malformed.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val result = load(source, "high")
        assertTrue("malformed input must not produce an image: $result", result is ToolResult.Error)
        assertEquals("UNSUPPORTED_IMAGE", (result as ToolResult.Error).code)
        assertTrue(result.message.isNotBlank())
    }

    @After
    fun restoreVisionLogger() {
        if (::visionHistory.isInitialized) unmockkObject(AILogger)
    }

    @Test
    fun explicitVisionUsesSelectedMiddlewareAtRealAdapterBoundary() {
        configureVisionCapture(explicit = true)
        val result = load(png(32, 32), "high")
        assertTrue("expected a completed vision call: $result", result is ToolResult.Success)
        val request = visionRequests.single()
        val parts = request.messages.single { it.role == "user" }.content as List<*>
        assertTrue(parts.filterIsInstance<Map<*, *>>().any { it["type"] == "image_url" })
        assertTrue(visionUrls.single().startsWith("https://vision.example.invalid/"))
        assertVisionRequest(request)
    }

    @Test
    fun followChatUsesItsProviderMiddlewareAtRealAdapterBoundary() = runBlocking {
        configureVisionCapture(explicit = false)
        visionHistory.save("follow", listOf(AgentMessage.UserMessage(content = "stored image")))
        val result = tool.executeWithContext(
            mapOf("id" to JsonPrimitive("follow"), "prompt" to JsonPrimitive("next question")), context
        )
        assertTrue("expected a completed vision call: $result", result is ToolResult.Success)
        assertEquals("next question", visionRequests.single().messages.last().content)
        assertVisionRequest(visionRequests.single())
    }

    @Test
    fun continuationProjectsAssistantThinkWithoutRewritingStoredHistory() = runBlocking {
        configureVisionCapture(explicit = true)
        val history = listOf(
            AgentMessage.UserMessage(content = "stored image"),
            AgentMessage.AssistantMessage(content = "<think>hidden</think>ok")
        )
        visionHistory.save("history", history)
        val result = tool.executeWithContext(
            mapOf("id" to JsonPrimitive("history"), "prompt" to JsonPrimitive("next question")), context
        )
        assertTrue("expected a completed vision call: $result", result is ToolResult.Success)
        val stored = requireNotNull(visionHistory.load("history"))
        assertEquals(history, stored.take(history.size))
        assertEquals(4, stored.size)
        assertEquals("<think>hidden</think>ok", (stored[1] as AgentMessage.AssistantMessage).content)
        assertTrue(visionRequests.single().messages.none { it.role == "system" })
        assertEquals("ok", visionRequests.single().messages.single { it.role == "assistant" }.content)
    }

    private lateinit var visionHistory: VisionSessionStore
    private val visionRequests = mutableListOf<ChatCompletionRequest>()
    private val visionUrls = mutableListOf<String>()

    private fun configureVisionCapture(explicit: Boolean) {
        val selected = AIProviderConfig(
            id = "p", name = "vision", type = ProviderType.OPENAI, apiKey = "",
            baseUrl = "https://vision.example.invalid/", defaultModel = "friendly-vision",
            selectedModel = "friendly-vision", models = listOf("friendly-vision"),
            requestMiddleware = VISION_MIDDLEWARE
        )
        val chat = if (explicit) selected.copy(
            id = "main", baseUrl = "https://main.example.invalid/", defaultModel = "main-friendly",
            selectedModel = "main-friendly", models = listOf("main-friendly"),
            requestMiddleware = VISION_MIDDLEWARE.replace("friendly-vision", "main-friendly")
                .replace("actual-vision", "main-actual").replace("\"p\"", "\"main\"")
                .replace("0.2", "0.8").replace("\"value\":17", "\"value\":101")
        ) else selected
        coEvery { sessions.getSessionById("image-test") } returns ChatSessionEntity(
            id = "image-test", title = "test", createdAt = 0, updatedAt = 0,
            providerId = chat.id, model = chat.effectiveModel
        )
        coEvery { providers.getProviderById(chat.id) } returns chat
        coEvery { providers.getProviderById("p") } returns selected
        coEvery { metadata.resolve(any(), any(), any()) } coAnswers {
            ModelMetadata(
                id = thirdArg(), providerId = firstArg(), contextTokens = 8192,
                outputTokens = 4096, supportsVision = firstArg<String>() == "p",
                supportsCustomTemperature = false
            )
        }
        val visionSettings = mockk<VisionModelSettingsRepository>()
        coEvery { visionSettings.getVisionProviderId() } returns if (explicit) "p" else ""
        coEvery { visionSettings.getVisionModel() } returns if (explicit) "friendly-vision" else ""
        val generalSettings = mockk<GeneralSettingsRepository>()
        coEvery { generalSettings.ocrForTextOnlyModels() } returns false
        coEvery { generalSettings.firstByteTimeoutMs() } returns 1000L
        coEvery { generalSettings.streamIdleTimeoutMs() } returns 0L
        coEvery { generalSettings.maxNetworkRetries() } returns 0
        val installer = mockk<ContainerInstaller>()
        every { installer.aharouDir } returns temporaryFolder.newFolder("vision-store")
        visionHistory = VisionSessionStore(installer)
        mockkObject(AILogger)
        every { AILogger.logRequest(any(), any(), any(), any(), any(), any()) } returns 0
        every { AILogger.logResponse(any(), any(), any(), any()) } returns Unit
        every { AILogger.logError(any(), any(), any(), any()) } returns Unit
        val api = mockk<OpenAIApi>()
        coEvery { api.createChatCompletion(any(), any(), any(), any()) } coAnswers {
            visionRequests += arg<ChatCompletionRequest>(3)
            visionUrls += firstArg<String>()
            ChatCompletionResponse(
                id = "vision-response", `object` = "chat.completion", created = 0, model = "actual-vision",
                choices = listOf(Choice(0, OpenAIChatMessage("assistant", "answer"), null, "stop")), usage = null
            )
        }
        tool = ViewImageTool(
            fileAccess = access, providerRequestLimiter = ProviderRequestLimiter(), visionSessionStore = visionHistory,
            aiProviderRepository = providers, defaultModelSettingsRepository = defaults,
            generalSettingsRepository = generalSettings, visionModelSettingsRepository = visionSettings,
            ocrEngine = mockk(), modelMetadataService = metadata, sessionUseCase = sessions,
            llmCallRecordDao = mockk(relaxed = true), openAIApi = api, anthropicApi = mockk(), geminiApi = mockk()
        )
    }

    private fun assertVisionRequest(request: ChatCompletionRequest) {
        assertEquals("actual-vision", request.model)
        assertEquals(0.2f, requireNotNull(request.temperature), 0.00001f)
        assertEquals(17, request.max_tokens)
        assertTrue(request.messages.none { it.role == "system" })
        assertTrue(request.tools.isNullOrEmpty())
        assertTrue(!request.stream)
    }

    private companion object {
        const val VISION_MIDDLEWARE = """{"version":1,"enabled":true,"modelMap":{"friendly-vision":"actual-vision"},"paramOverrides":[{"path":"temperature","op":"SET","value":0.2,"whenModel":"actual-vision","whenProvider":"p"},{"path":"max_tokens","op":"SET","value":17,"whenModel":"actual-vision","whenProvider":"p"}],"sanitizeSystemPrompt":true,"stripAssistantThink":true}"""
    }

    private fun load(file: File, detail: String, reportedSize: Long = file.length()): ToolResult = runBlocking {
        val path = file.absolutePath
        every { access.copyToLocal(path) } returns file
        every { access.exists(path) } returns true
        every { access.isFile(path) } returns true
        every { access.fileSize(path) } returns reportedSize
        every { access.readBytes(path) } answers { file.readBytes() }
        every { access.toDisplayPath(path) } returns path
        tool.executeWithContext(
            mapOf("images" to buildJsonArray { add(JsonPrimitive(path)) }, "detail" to JsonPrimitive(detail)),
            context
        )
    }

    private fun assertPayload(result: ToolResult, maxEdge: Int, targetBytes: Int) {
        assertTrue("expected an encoded image: $result", result is ToolResult.Success)
        val image = (result as ToolResult.Success).images.single()
        assertEquals("image/jpeg", image.mimeType)
        val bytes = Base64.decode(image.base64Data, Base64.DEFAULT)
        assertTrue("binary payload exceeds $targetBytes bytes: ${bytes.size}", bytes.size <= targetBytes)
        val decoded = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            assertTrue("decoded edge ${decoded.width}x${decoded.height} exceeds $maxEdge", maxOf(decoded.width, decoded.height) <= maxEdge)
        } finally {
            decoded.recycle()
        }
    }

    private fun bmp(): File {
        val width = 2
        val height = 2
        val rowBytes = ((width * 3 + 3) / 4) * 4
        val pixelBytes = rowBytes * height
        val bytes = ByteBuffer.allocate(54 + pixelBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x42); put(0x4d)
            putInt(54 + pixelBytes)
            putInt(0)
            putInt(54)
            putInt(40)
            putInt(width)
            putInt(height)
            putShort(1)
            putShort(24)
            putInt(0)
            putInt(pixelBytes)
            putInt(2835)
            putInt(2835)
            putInt(0)
            putInt(0)
            put(ByteArray(pixelBytes))
        }.array()
        return temporaryFolder.newFile("fixture.bmp").apply { writeBytes(bytes) }
    }

    private fun png(width: Int, height: Int, noise: Boolean = false): File {
        val png = temporaryFolder.newFile("fixture.png")
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            if (noise) {
                val random = Random(0)
                val pixels = IntArray(width * height) { random.nextInt() or (0xff shl 24) }
                bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
            } else {
                bitmap.eraseColor(Color.rgb(23, 83, 47))
            }
            png.outputStream().use { assertTrue("native PNG encode failed", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
        val decoded = requireNotNull(BitmapFactory.decodeFile(png.absolutePath))
        try {
            assertEquals(width, decoded.width)
            assertEquals(height, decoded.height)
        } finally {
            decoded.recycle()
        }
        return png
    }
}
