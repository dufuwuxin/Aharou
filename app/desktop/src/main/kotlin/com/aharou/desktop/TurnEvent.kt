package com.aharou.desktop

import com.aharou.feature.agent.domain.model.AgentMessage

sealed class TurnEvent {
    data class Text(val delta: String) : TurnEvent()
    data class ToolStart(val name: String, val args: String) : TurnEvent()
    data class ToolDone(val name: String, val ok: Boolean, val summary: String) : TurnEvent()
    data class Done(val assistant: AgentMessage.AssistantMessage) : TurnEvent()
    data class Failed(val message: String) : TurnEvent()
}
