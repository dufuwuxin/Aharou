package com.aharou.feature.settings.data.remote

import androidx.test.core.app.ApplicationProvider
import com.aharou.feature.agent.domain.provider.ProviderRequestLimiter
import com.aharou.feature.localmodel.domain.LocalModelManager
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderType
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import io.mockk.mockk

@RunWith(RobolectricTestRunner::class)
class ModelApiServiceTest {
    @Test
    fun connectivityDiagnosticsRedactQueryKeyCustomHeaderAndEchoedResponseSecret() = runBlocking {
        MockWebServer().use { server ->
            val apiKey = "provider-key-secret-123456"
            val querySecret = "query-token-secret-987654"
            val customSecret = "custom-header-secret-456789"
            val cookieSecret = "cookie-secret-234567"
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"message":"echo $apiKey $customSecret"}""")
                    .addHeader("Set-Cookie", "session=$cookieSecret")
            )
            server.start()

            val provider = AIProviderConfig(
                id = "test-provider",
                name = "Test",
                type = ProviderType.OPENAI,
                apiKey = apiKey,
                baseUrl = server.url("/probe?token=$querySecret").toString(),
                defaultModel = "test-model",
                useFullUrl = true,
                customHeaders = mapOf("X-Trace-Value" to customSecret)
            )
            val service = ModelApiService(
                client = OkHttpClient(),
                localModelManager = mockk<LocalModelManager>(relaxed = true),
                requestLimiter = ProviderRequestLimiter(),
                context = ApplicationProvider.getApplicationContext()
            )

            val result = service.testModel(provider, "test-model")
            val diagnosticText = listOf(
                result.message,
                result.requestUrl,
                result.requestHeaders.toString(),
                result.requestBody,
                result.responseHeaders.toString(),
                result.responseBody,
                result.errorDetail
            ).joinToString("\n")

            listOf(apiKey, querySecret, customSecret, cookieSecret).forEach { secret ->
                assertFalse("diagnostics exposed a credential", diagnosticText.contains(secret))
            }
        }
    }

    @Test
    fun modelFetchFailureRedactsCredentialsFromDebugDetails() = runBlocking {
        MockWebServer().use { server ->
            val apiKey = "provider-key-secret-123456"
            val querySecret = "query-token-secret-987654"
            server.enqueue(
                MockResponse()
                    .setResponseCode(401)
                    .setBody("""{"error":"invalid $apiKey"}""")
                    .addHeader("Set-Cookie", "session=$querySecret")
            )
            server.start()

            val provider = AIProviderConfig(
                id = "test-provider",
                name = "Test",
                type = ProviderType.OPENAI,
                apiKey = apiKey,
                baseUrl = server.url("/models?api_key=$querySecret").toString(),
                defaultModel = "test-model",
                useFullUrl = true
            )
            val service = ModelApiService(
                client = OkHttpClient(),
                localModelManager = mockk<LocalModelManager>(relaxed = true),
                requestLimiter = ProviderRequestLimiter(),
                context = ApplicationProvider.getApplicationContext()
            )

            val failure = service.fetchModels(provider).exceptionOrNull() as? FetchModelsException
            assertNotNull(failure)
            val debugText = listOfNotNull(
                failure?.message,
                failure?.debugInfo?.message,
                failure?.debugInfo?.requestUrl,
                failure?.debugInfo?.responseHeaders?.toString(),
                failure?.debugInfo?.responseBody,
                failure?.debugInfo?.errorDetail
            ).joinToString("\n")
            listOf(apiKey, querySecret).forEach { secret ->
                assertFalse("fetch diagnostics exposed a credential", debugText.contains(secret))
            }
        }
    }
}
