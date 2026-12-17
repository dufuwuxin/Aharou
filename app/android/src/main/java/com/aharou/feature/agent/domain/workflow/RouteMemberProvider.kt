package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.tool.AgentTool
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect

internal class RouteMemberProvider(
    primary: AIProvider,
    private val memberProviderId: String,
    private val memberModel: String,
    private val create: suspend () -> AIProvider,
) : AIProvider by primary {
    private var initialized: AIProvider? = null

    override var providerId: String
        get() = memberProviderId
        set(value) { initialized?.providerId = value }

    override var model: String
        get() = memberModel
        set(value) { initialized?.model = value }

    override fun completeStream(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
    ) = channelFlow {
        val candidate = initialized ?: create().also { initialized = it }
        candidate.completeStream(systemPrompt, messages, tools, reasoningEffort).collect { send(it) }
    }
}
