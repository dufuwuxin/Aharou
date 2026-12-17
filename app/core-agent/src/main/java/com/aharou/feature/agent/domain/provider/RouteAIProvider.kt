package com.aharou.feature.agent.domain.provider

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.tool.AgentTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/** Runs an ordered set of route members without mixing their stream events. */
class RouteAIProvider(
    private val primary: AIProvider,
    private val alternatives: List<AIProvider>,
    private val raceAll: Boolean,
    private val retryAlternativesOnRetry: Boolean,
    private val onSuccess: suspend (AIProvider) -> Unit = {},
    private val onWinner: suspend (AIProvider) -> Unit = {},
) : AIProvider by primary {
    private val winner = AtomicReference<AIProvider?>(null)

    override var model: String
        get() = winner.get()?.model ?: primary.model
        set(value) { primary.model = value }

    override var providerId: String
        get() = winner.get()?.providerId ?: primary.providerId
        set(value) { primary.providerId = value }

    override suspend fun complete(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
    ): AIResponse = completeStream(systemPrompt, messages, tools, reasoningEffort)
        .collectFinalResponse()

    override fun completeStream(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
    ): Flow<AIStreamChunk> = channelFlow {
        winner.get()?.let { selected ->
            selected.completeStream(systemPrompt, messages, tools, reasoningEffort).collect { send(it) }
            return@channelFlow
        }
        val candidates = listOf(primary) + alternatives
        val events = Channel<CandidateEvent>(Channel.UNLIMITED)
        val jobs = mutableMapOf<Int, Job>()
        val started = mutableSetOf<Int>()
        val finished = mutableSetOf<Int>()
        val failures = mutableMapOf<Int, Throwable>()
        val controlFinals = mutableMapOf<Int, AIStreamChunk.Final>()
        val completed = mutableSetOf<Int>()
        var selectedIndex: Int? = null

        fun start(index: Int) {
            if (!started.add(index)) return
            val candidate = candidates[index]
            jobs[index] = launch {
                try {
                    candidate.completeStream(systemPrompt, messages, tools, reasoningEffort).collect { chunk ->
                        events.send(CandidateEvent.Chunk(index, chunk))
                    }
                    events.send(CandidateEvent.Ended(index, null))
                } catch (cancelled: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw cancelled
                    events.send(CandidateEvent.Ended(index, cancelled))
                } catch (failure: Throwable) {
                    events.send(CandidateEvent.Ended(index, failure))
                }
            }
        }

        fun startAlternatives() {
            candidates.indices.drop(1).forEach(::start)
        }

        fun startNextAlternative() {
            candidates.indices.drop(1).firstOrNull { it !in started }?.let(::start)
        }

        try {
            start(0)
            if (raceAll) startAlternatives()
            while (true) {
                val event = events.receive()
                when (event) {
                    is CandidateEvent.Chunk -> {
                        if (event.index == 0 && event.chunk is AIStreamChunk.Retrying && retryAlternativesOnRetry &&
                            selectedIndex == null) {
                            startNextAlternative()
                        }
                        val selected = selectedIndex
                        if (selected == event.index) {
                            send(event.chunk)
                            if (event.chunk is AIStreamChunk.Final && !event.chunk.response.isAborted &&
                                !event.chunk.response.isTruncated) {
                                completed += event.index
                            }
                        } else if (selected == null && event.chunk is AIStreamChunk.Final &&
                            event.chunk.response.isAborted) {
                            controlFinals[event.index] = event.chunk
                        } else if (selected == null && event.chunk.isUsableRouteOutput()) {
                            selectedIndex = event.index
                            val selectedProvider = candidates[event.index]
                            winner.set(selectedProvider)
                            jobs.filterKeys { it != event.index }.values.forEach(Job::cancel)
                            onWinner(selectedProvider)
                            send(event.chunk)
                            if (event.chunk is AIStreamChunk.Final && !event.chunk.response.isAborted &&
                                !event.chunk.response.isTruncated) {
                                completed += event.index
                            }
                        } else if (selected == null && event.chunk is AIStreamChunk.Final &&
                            event.chunk.response.isTruncated) {
                            controlFinals[event.index] = event.chunk
                        }
                    }
                    is CandidateEvent.Ended -> {
                        finished += event.index
                        event.failure?.let { failures[event.index] = it }
                        if (selectedIndex == null && retryAlternativesOnRetry) startNextAlternative()
                        if (selectedIndex == event.index) {
                            event.failure?.let { throw it }
                            if (event.index in completed) onSuccess(candidates[event.index])
                            return@channelFlow
                        }
                        if (selectedIndex == null && started.all { it in finished }) {
                            controlFinals.minByOrNull { it.key }?.let { (index, final) ->
                                val selectedProvider = candidates[index]
                                winner.set(selectedProvider)
                                onWinner(selectedProvider)
                                send(final)
                                if (!final.response.isAborted &&
                                    !final.response.isTruncated) onSuccess(selectedProvider)
                                return@channelFlow
                            }
                            if (failures.isNotEmpty()) {
                                val orderedFailures = failures.toSortedMap().values
                                val first = orderedFailures.first()
                                val detail = orderedFailures.joinToString(
                                    "; "
                                ) { it.message ?: it.javaClass.simpleName }
                                throw RouteCandidatesFailedException(detail, first)
                            }
                            error("MODEL_ROUTE_NO_VALID_OUTPUT")
                        }
                    }
                }
            }
        } finally {
            jobs.values.forEach(Job::cancel)
            events.close()
        }
    }

    private sealed interface CandidateEvent {
        data class Chunk(val index: Int, val chunk: AIStreamChunk) : CandidateEvent
        data class Ended(val index: Int, val failure: Throwable?) : CandidateEvent
    }
}

class RouteCandidatesFailedException(message: String, cause: Throwable) :
    IllegalStateException("MODEL_ROUTE_ALL_CANDIDATES_FAILED: $message", cause)

private fun AIStreamChunk.isUsableRouteOutput(): Boolean = when (this) {
    is AIStreamChunk.TextDelta -> text.isNotBlank()
    is AIStreamChunk.ReasoningDelta -> text.isNotBlank()
    is AIStreamChunk.Final -> response.content.isNotBlank() || response.reasoning.orEmpty().isNotBlank() ||
        response.toolCalls.any { it.id.isNotBlank() && it.name.isNotBlank() } || response.images.isNotEmpty()
    is AIStreamChunk.ToolCallDeclared,
    is AIStreamChunk.Retrying,
    is AIStreamChunk.KeySwitched -> false
}

data class RequestRoute(
    val provider: AIProvider,
    val onSuccess: suspend (AIProvider) -> Unit = {},
)

/** Select a provider per request; commit route state only after a complete response. */
class RequestRoutingAIProvider(
    private val primary: AIProvider,
    private val resolve: suspend () -> RequestRoute,
) : AIProvider by primary {
    private val prepared = AtomicReference<RequestRoute?>(null)
    private val active = AtomicReference(primary)

    override var model: String
        get() = active.get().model
        set(value) { active.get().model = value }

    override var providerId: String
        get() = active.get().providerId
        set(value) { active.get().providerId = value }

    override var maxOutputTokens: Int?
        get() = active.get().maxOutputTokens
        set(value) { active.get().maxOutputTokens = value }

    override var temperature: Float?
        get() = active.get().temperature
        set(value) { active.get().temperature = value }

    override var topP: Float?
        get() = active.get().topP
        set(value) { active.get().topP = value }

    override var firstByteTimeoutMs: Long
        get() = active.get().firstByteTimeoutMs
        set(value) { active.get().firstByteTimeoutMs = value }

    override var streamIdleTimeoutMs: Long
        get() = active.get().streamIdleTimeoutMs
        set(value) { active.get().streamIdleTimeoutMs = value }

    override var maxNetworkRetries: Int
        get() = active.get().maxNetworkRetries
        set(value) { active.get().maxNetworkRetries = value }

    suspend fun prepareRequest() {
        resolve().also { prepared.set(it); active.set(it.provider) }
    }

    override suspend fun complete(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
    ): AIResponse = completeStream(systemPrompt, messages, tools, reasoningEffort).collectFinalResponse()

    override fun completeStream(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
    ): Flow<AIStreamChunk> = channelFlow {
        val route = prepared.getAndSet(null) ?: resolve()
        active.set(route.provider)
        var completed = false
        route.provider.completeStream(systemPrompt, messages, tools, reasoningEffort).collect { chunk ->
            send(chunk)
            if (chunk is AIStreamChunk.Final && !chunk.response.isAborted && !chunk.response.isTruncated) completed =
                true
        }
        if (completed) route.onSuccess(route.provider)
    }
}

private suspend fun Flow<AIStreamChunk>.collectFinalResponse(): AIResponse {
    var final: AIResponse? = null
    val content = StringBuilder()
    val reasoning = StringBuilder()
    collect { chunk ->
        when (chunk) {
            is AIStreamChunk.Final -> final = chunk.response
            is AIStreamChunk.TextDelta -> content.append(chunk.text)
            is AIStreamChunk.ReasoningDelta -> reasoning.append(chunk.text)
            else -> Unit
        }
    }
    return final ?: AIResponse(content.toString(), reasoning = reasoning.toString().takeIf(String::isNotEmpty))
}
