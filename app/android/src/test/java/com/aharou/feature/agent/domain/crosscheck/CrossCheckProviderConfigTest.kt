package com.aharou.feature.agent.domain.crosscheck

import com.aharou.feature.agent.data.remote.openai.OpenAIApi
import com.aharou.feature.agent.domain.context.ContextCategory
import com.aharou.feature.agent.domain.context.ContextLibraryRepository
import com.aharou.feature.agent.domain.provider.ProviderRequestLimiter
import com.aharou.feature.settings.data.remote.ModelMetadataService
import com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aharou.feature.settings.data.repository.GeneralSettingsRepository
import com.aharou.feature.settings.data.repository.ProviderKeyRotator
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelMetadata
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

class CrossCheckProviderConfigTest {
    @Test
    fun reviewAppliesProviderMiddlewareToActualHttpRequest() = runBlocking {
        val request = reviewRequest(
            (
                """{"modelMap":{"friendly-alias":"actual-model"},""" +
                """"paramOverrides":[{"path":"temperature","op":"SET",""" +
                """"value":0.2},{"path":"max_tokens","op":"SET","value":17}]}"""
            )
        )
        assertEquals(
            "Cross-check HTTP model, temperature and max_tokens must honor the same provider config",
            JsonParser.parseString("""{"model":"actual-model","temperature":0.2,"max_tokens":17}"""),
            request
        )
    }

    @Test
    fun reviewWithoutMiddlewareKeepsOrdinaryHttpRequestUnchanged() = runBlocking {
        assertEquals(
            JsonParser.parseString("""{"model":"friendly-alias"}"""),
            reviewRequest("")
        )
    }

    // Only non-transport dependencies are mocked; review constructs its real adapter and sends HTTP through Retrofit.
    private suspend fun reviewRequest(middleware: String): JsonObject = MockWebServer().use { server ->
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(
            (
                """{"id":"fixture-review","object":"chat.completion","created":0,""" +
                """"model":"actual-model","choices":[{"index":0,""" +
                """"message":{"role":"assistant","content":"Review received."},""" +
                """"finish_reason":"stop"}]}"""
            )
        ))
        val config = AIProviderConfig(
            id = "fixture-provider", name = "Fixture provider", type = ProviderType.OPENAI,
            apiKey = "", baseUrl = server.url("/").toString(), defaultModel = "primary-model",
            models = listOf("primary-model", "friendly-alias"), requestMiddleware = middleware
        )
        val providers = mockk<AIProviderRepository> {
            every { getAllProviders() } returns flowOf(listOf(config))
            coEvery { getProviderById(config.id) } returns config
        }
        val defaults = mockk<DefaultModelSettingsRepository> {
            coEvery { getDefaultProviderId() } returns config.id
            coEvery { getDefaultModel() } returns config.defaultModel
        }
        val settings = mockk<GeneralSettingsRepository> {
            coEvery { privacyMaskingEnabled() } returns false
            coEvery { firstByteTimeoutMs() } returns 3_000L
            coEvery { streamIdleTimeoutMs() } returns 3_000L
            coEvery { maxNetworkRetries() } returns 0
        }
        val metadata = mockk<ModelMetadataService> {
            coEvery { resolve(config.id, ProviderType.OPENAI, "friendly-alias") } returns
                ModelMetadata(id = "friendly-alias", contextTokens = 1_024,
                    outputTokens = null, supportsCustomTemperature = true)
        }
        val context = mockk<ContextLibraryRepository> {
            every { resolvePromptForContext("agent/crosscheck-system.md", null, null,
                "Draft for review.", ContextCategory.MAIN_INJECTED, null, emptyList(),
                    true) } returns "Review the draft."
        }
        val api = Retrofit.Builder().baseUrl(server.url("/"))
            .client(OkHttpClient.Builder().connectionSpecs(listOf(okhttp3.ConnectionSpec.CLEARTEXT)).callTimeout(5,
                TimeUnit.SECONDS).build())
            .addConverterFactory(GsonConverterFactory.create()).build().create(OpenAIApi::class.java)
        val coordinator = CrossCheckCoordinator(
            providerRequestLimiter = ProviderRequestLimiter(), aiProviderRepository = providers,
            defaultModelSettingsRepository = defaults, generalSettingsRepository = settings,
            sessionUseCase = mockk(), providerKeyRotator = ProviderKeyRotator(),
            modelMetadataService = metadata, contextLibrary = context, agentDefinitionRepository = mockk(),
            openAIApi = api, anthropicApi = mockk(), geminiApi = mockk()
        )
        assertEquals(CrossCheckOutcome.Done("Fixture provider / friendly-alias", "Review received."),
            coordinator.review(null, "Draft for review."))
        val sent = server.takeRequest(1, TimeUnit.SECONDS) ?: error("Public review did not send an HTTP request")
        assertEquals("POST", sent.method)
        assertEquals("/v1/chat/completions", sent.path)
        assertNull(sent.getHeader("Authorization"))
        assertEquals(1, server.requestCount)
        val body = JsonParser.parseString(sent.body.readUtf8()).asJsonObject
        assertEquals(JsonParser.parseString(
            (
            """[{"role":"system","content":"Review the draft."},""" +
            """{"role":"user","content":"Draft for review."}]"""
        )),
            body.get("messages"))
        assertEquals(false, body.get("stream").asBoolean)
        JsonObject().apply {
            for (field in listOf("model", "temperature", "max_tokens")) {
                body.get(field)?.let { add(field, it) }
            }
        }
    }
}
