package com.aharou.feature.agent.domain.provider

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class RequestRoutingAIProviderTest {
    @Test
    fun eachToolContinuationSelectsTheNextReservedProvider() = runBlocking {
        val first = provider("provider-a", "model-a")
        val second = provider("provider-b", "model-b")
        var selections = 0
        val routed = RequestRoutingAIProvider(first) {
            selections++
            if (selections == 1) RequestRoute(first) else RequestRoute(second)
        }

        routed.prepareRequest()
        val firstResponse = routed.completeStream("", emptyList()).toList()
        assertEquals("provider-a", routed.providerId)
        assertEquals("model-a", routed.model)
        assertEquals(1, firstResponse.size)
        assertEquals("answer", (firstResponse.single() as AIStreamChunk.Final).response.content)

        routed.prepareRequest()
        val secondResponse = routed.completeStream("", emptyList()).toList()
        assertEquals("provider-b", routed.providerId)
        assertEquals("model-b", routed.model)
        assertEquals(1, secondResponse.size)
        assertEquals("answer", (secondResponse.single() as AIStreamChunk.Final).response.content)
        assertEquals(2, selections)
        verify(exactly = 1) { first.completeStream(any(), any(), any(), any()) }
        verify(exactly = 1) { second.completeStream(any(), any(), any(), any()) }
    }

    @Test
    fun stalePreparedSelectionIsConsumedOnlyOnce() = runBlocking {
        val first = provider("provider-a", "model-a")
        val second = provider("provider-b", "model-b")
        var selections = 0
        val routed = RequestRoutingAIProvider(first) {
            selections++
            if (selections == 1) RequestRoute(first) else RequestRoute(second)
        }

        routed.prepareRequest()
        routed.completeStream("", emptyList()).toList()
        routed.completeStream("", emptyList()).toList()

        assertEquals(2, selections)
        verify(exactly = 1) { first.completeStream(any(), any(), any(), any()) }
        verify(exactly = 1) { second.completeStream(any(), any(), any(), any()) }
    }

    private fun provider(id: String, modelName: String): AIProvider = mockk(relaxed = true) {
        every { providerId } returns id
        every { model } returns modelName
        every { completeStream(any(), any(), any(), any()) } returns flowOf(AIStreamChunk.Final(AIResponse("answer")))
    }
}
