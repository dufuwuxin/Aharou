package com.aharou.feature.settings.presentation

import com.aharou.feature.settings.data.remote.ModelTestResult
import com.aharou.feature.settings.domain.model.AIProviderConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

internal class ModelTestState(
    private val scope: CoroutineScope,
    private val request: suspend (AIProviderConfig, String) -> ModelTestResult,
) {
    private val lock = Any()
    private val owners = mutableMapOf<Pair<String, String>, Job>()
    private val running = mutableMapOf<Pair<String, String>, Job>()
    private val _testing = MutableStateFlow<Set<Pair<String, String>>>(emptySet())
    val testing = _testing.asStateFlow()
    private val _results = MutableStateFlow<Map<Pair<String, String>, ModelTestResult>>(emptyMap())
    val results = _results.asStateFlow()

    fun start(provider: AIProviderConfig, model: String) {
        if (provider.pluginProviderRef != null || model.isBlank()) return
        val key = provider.id to model
        val job = synchronized(lock) {
            if (key in owners) return
            val previous = running[key]
            val next = scope.launch(start = CoroutineStart.LAZY) {
                val owner = coroutineContext.job
                // Cancellation may not interrupt blocking I/O; wait for the old transport before reusing its key.
                previous?.join()
                synchronized(lock) {
                    if (owners[key] !== owner) return@launch
                    owner.ensureActive()
                    running[key] = owner
                }
                val result = request(provider, model)
                synchronized(lock) {
                    owner.ensureActive()
                    if (owners[key] === owner) _results.value = _results.value + (key to result)
                }
            }
            owners[key] = next
            _testing.value = owners.keys.toSet()
            next.invokeOnCompletion {
                synchronized(lock) {
                    if (running[key] === next) running.remove(key)
                    if (owners[key] === next) {
                        owners.remove(key)
                        _testing.value = owners.keys.toSet()
                    }
                }
            }
            next
        }
        job.start()
    }

    fun clear(providerId: String) {
        val invalidated = synchronized(lock) {
            val jobs = owners.filterKeys { it.first == providerId }
            owners.keys.removeAll(jobs.keys)
            _testing.value = owners.keys.toSet()
            _results.value = _results.value.filterKeys { it.first != providerId }
            jobs.values
        }
        invalidated.forEach { it.cancel() }
    }
}
