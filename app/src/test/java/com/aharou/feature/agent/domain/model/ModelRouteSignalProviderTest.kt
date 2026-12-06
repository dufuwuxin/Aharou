package com.aharou.feature.agent.domain.model

import com.aharou.feature.agent.data.local.dao.LlmCallRecordDao
import com.aharou.feature.settings.data.remote.ModelMetadataService
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertSame
import org.junit.Test

class ModelRouteSignalProviderTest {
    @Test
    fun `price propagates provider lookup cancellation`() = runTest {
        assertCancellationPropagates(metadataLookup = false, price = true)
    }

    @Test
    fun `context window propagates provider lookup cancellation`() = runTest {
        assertCancellationPropagates(metadataLookup = false, price = false)
    }

    @Test
    fun `price propagates metadata lookup cancellation`() = runTest {
        assertCancellationPropagates(metadataLookup = true, price = true)
    }

    @Test
    fun `context window propagates metadata lookup cancellation`() = runTest {
        assertCancellationPropagates(metadataLookup = true, price = false)
    }

    private suspend fun assertCancellationPropagates(metadataLookup: Boolean, price: Boolean) {
        val cancellation = CancellationException("lookup cancelled")
        val providers = mockk<AIProviderRepository>()
        val metadata = mockk<ModelMetadataService>()
        val member = mockk<ModelRouteMember> {
            every { providerId } returns "provider"
            every { model } returns "model"
        }
        val group = mockk<ModelRouteGroup> {
            every { models } returns listOf(member)
        }
        if (metadataLookup) {
            coEvery { providers.getProviderById("provider") } returns mockk(relaxed = true)
            coEvery { metadata.resolve(any(), any(), "model") } throws cancellation
        } else {
            coEvery { providers.getProviderById("provider") } throws cancellation
        }
        val signals = ModelRouteSignalProvider(mockk<LlmCallRecordDao>(), metadata, providers)
        signals.bind(group)

        val thrown = try {
            if (price) signals.pricePerMillion() else signals.contextWindowTokens()
            null
        } catch (error: CancellationException) {
            error
        }

        coVerify(exactly = 1) { providers.getProviderById("provider") }
        if (metadataLookup) {
            coVerify(exactly = 1) { metadata.resolve(any(), any(), "model") }
        }
        assertSame("The original cancellation must propagate", cancellation, thrown)
    }
}
