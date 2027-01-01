package com.aharou.feature.settings.presentation

import com.aharou.feature.settings.data.remote.ModelTestResult
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ModelTestStateTest {
    private val original = AIProviderConfig(
        id = "connection-a",
        name = "Fixture",
        type = ProviderType.OPENAI,
        apiKey = "",
        baseUrl = "https://old.example.invalid",
        defaultModel = "shared-model",
    )
    private val model = original.defaultModel
    private val key = original.id to model

    @Test fun duplicateRequestsUseOneTransportCallWhileAnotherProviderCanRun() = runTest {
        val other = original.copy(id = "connection-b")
        val otherKey = other.id to model
        val completed = ModelTestResult(true, 1, "accepted")
        val finish = CompletableDeferred<ModelTestResult>()
        val calls = mutableListOf<String>()
        val tests = ModelTestState(this) { provider, _ ->
            calls += provider.id
            finish.await()
        }

        tests.start(original, model)
        tests.start(original, model)
        tests.start(other, model)
        runCurrent()
        assertEquals(listOf(original.id, other.id), calls)
        assertEquals(setOf(key, otherKey), tests.testing.value)

        finish.complete(completed)
        runCurrent()
        assertTrue(tests.testing.value.isEmpty())
        assertEquals(mapOf(key to completed, otherKey to completed), tests.results.value)
    }

    @Test fun invalidatedRequestCannotPublishOrClearItsSuccessorEvenWhenCancellationIsLate() = runTest {
        val updated = original.copy(baseUrl = "https://new.example.invalid")
        val oldResult = ModelTestResult(true, 1, "old response")
        val newResult = ModelTestResult(false, 2, "new response")
        val finishOld = CompletableDeferred<ModelTestResult>()
        val finishNew = CompletableDeferred<ModelTestResult>()
        val calls = mutableListOf<String>()
        val tests = ModelTestState(this) { provider, _ ->
            calls += provider.baseUrl
            if (provider == original) withContext(NonCancellable) { finishOld.await() } else finishNew.await()
        }

        tests.start(original, model)
        runCurrent()
        tests.clear(original.id)
        assertTrue(tests.testing.value.isEmpty())
        tests.start(updated, model)
        runCurrent()
        tests.clear(original.id)
        tests.start(updated, model)
        runCurrent()
        assertEquals(listOf(original.baseUrl), calls)
        assertEquals(setOf(key), tests.testing.value)

        finishOld.complete(oldResult)
        runCurrent()
        assertEquals(listOf(original.baseUrl, updated.baseUrl), calls)
        assertEquals(setOf(key), tests.testing.value)
        assertTrue(tests.results.value.isEmpty())

        finishNew.complete(newResult)
        runCurrent()
        assertTrue(tests.testing.value.isEmpty())
        assertEquals(mapOf(key to newResult), tests.results.value)
        tests.clear(original.id)
        assertTrue(tests.results.value.isEmpty())
    }

    @Test fun clearPropagatesCancellationWithoutPublishingAResult() = runTest {
        val observed = CompletableDeferred<Boolean>()
        val tests = ModelTestState(this) { _, _ ->
            try {
                awaitCancellation()
            } finally {
                observed.complete(!currentCoroutineContext().isActive)
            }
        }

        tests.start(original, model)
        runCurrent()
        tests.clear(original.id)
        runCurrent()
        assertTrue(observed.await())
        assertTrue(tests.testing.value.isEmpty())
        assertTrue(tests.results.value.isEmpty())
    }

    @Test fun pluginConnectionDoesNotReachDirectTransport() = runTest {
        var calls = 0
        val tests = ModelTestState(this) { _, _ ->
            calls++
            ModelTestResult(true, 1, "wrong transport")
        }

        tests.start(original.copy(pluginProviderRef = "fixture:provider"), model)
        runCurrent()
        assertEquals(0, calls)
        assertTrue(tests.testing.value.isEmpty())
        assertTrue(tests.results.value.isEmpty())
    }
}
