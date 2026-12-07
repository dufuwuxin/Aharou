package com.aharou.feature.agent.domain.tool.file

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Base64
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.settings.data.remote.ModelMetadataService
import com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository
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

    private fun load(file: File, detail: String): ToolResult = runBlocking {
        val path = file.absolutePath
        every { access.copyToLocal(path) } returns file
        every { access.exists(path) } returns true
        every { access.isFile(path) } returns true
        every { access.fileSize(path) } returns file.length()
        every { access.readBytes(path) } answers { file.readBytes() }
        every { access.toDisplayPath(path) } returns path
        tool.executeWithContext(
            mapOf("images" to buildJsonArray { add(JsonPrimitive(path)) }, "detail" to JsonPrimitive(detail)),
            context
        )
    }

    private fun assertPayload(result: ToolResult, maxEdge: Int, targetBytes: Int) {
        assertTrue("expected an encoded image: $result", result is ToolResult.Success)
        val bytes = Base64.decode((result as ToolResult.Success).images.single().base64Data, Base64.DEFAULT)
        assertTrue("binary payload exceeds $targetBytes bytes: ${bytes.size}", bytes.size <= targetBytes)
        val decoded = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            assertTrue("decoded edge ${decoded.width}x${decoded.height} exceeds $maxEdge", maxOf(decoded.width, decoded.height) <= maxEdge)
        } finally {
            decoded.recycle()
        }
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
