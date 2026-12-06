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
                        if (event.index == 0 && event.chunk is AIStreamChunk.Retrying && retryAlternativesOnRetry && selectedIndex == null) {
                            startNextAlternative()
                        }
                        val selected = selectedIndex
                        if (selected == event.index) {
                            send(event.chunk)
                        } else if (selected == null && event.chunk is AIStreamChunk.Final && event.chunk.response.isAborted) {
                            controlFinals[event.index] = event.chunk
                        } else if (selected == null && event.chunk.isUsableRouteOutput()) {
                            selectedIndex = event.index
                            val selectedProvider = candidates[event.index]
                            winner.set(selectedProvider)
                            jobs.filterKeys { it != event.index }.values.forEach(Job::cancel)
                            onWinner(selectedProvider)
                            send(event.chunk)
                        } else if (selected == null && event.chunk is AIStreamChunk.Final && event.chunk.response.isTruncated) {
                            controlFinals[event.index] = event.chunk
                        }
                    }
                    is CandidateEvent.Ended -> {
                        finished += event.index
                        event.failure?.let { failures[event.index] = it }
                        if (selectedIndex == event.index) {
                            event.failure?.let { throw it }
                            return@channelFlow
                        }
                        if (selectedIndex == null && started.all { it in finished }) {
                            controlFinals.minByOrNull { it.key }?.let { (index, final) ->
                                val selectedProvider = candidates[index]
                                winner.set(selectedProvider)
                                onWinner(selectedProvider)
                                send(final)
                                return@channelFlow
                            }
                            if (failures.isNotEmpty()) {
                                val orderedFailures = failures.toSortedMap().values
                                val first = orderedFailures.first()
                                val detail = orderedFailures.joinToString("; ") { it.message ?: it.javaClass.simpleName }
                                throw RouteCandidatesFailedException(detail, first)
                            }
                            throw IllegalStateException("MODEL_ROUTE_NO_VALID_OUTPUT")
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
