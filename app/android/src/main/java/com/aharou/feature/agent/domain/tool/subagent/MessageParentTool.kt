package com.aharou.feature.agent.domain.tool.subagent

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.subagent.SubAgentEvent
import com.aharou.feature.agent.domain.subagent.SubAgentEventBus
import com.aharou.feature.agent.domain.subagent.SubAgentEventType
import com.aharou.feature.agent.domain.tool.AbstractContextualTool
import com.aharou.feature.agent.domain.tool.ParameterType
import com.aharou.feature.agent.domain.tool.ToolParameter
import com.aharou.feature.agent.domain.tool.ToolResult
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import javax.inject.Inject

/**
 * 父子会话异步消息工具 `messageParent`。
 *
 * 默认子代理 → 父会话；指定 `toSessionId` 时发给自己的活跃直接子会话。消息由 ViewModel 按会话状态分发，
 * 忙碌时搭车送达，空闲时触发后续轮次；结束子会话不被消息重新唤醒。
 */
class MessageParentTool @Inject constructor(
    private val sessionUseCase: SessionUseCase,
    private val eventBus: SubAgentEventBus
) : AbstractContextualTool() {

    private companion object {
        const val TAG = "MessageParentTool"
        const val MESSAGE_MAX = 4000
    }

    override val name = "messageParent"

    override val description =
        "异步发送代理间消息。默认发给当前会话的父会话；指定 toSessionId 时，只能发给当前会话自己的活跃直接子会话。"

    override val parameters: Map<String, ToolParameter> = mapOf(
        "message" to ToolParameter(
            name = "message",
            type = ParameterType.STRING,
            description = "消息正文（进展、问题、需要协调或决策的事项）",
            required = true
        ),
        "toSessionId" to ToolParameter(
            name = "toSessionId",
            type = ParameterType.STRING,
            description = "可选。发给当前会话自己的活跃直接子会话 ID；不给时沿用旧行为发给父会话。",
            required = false
        )
    )

    override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext): ToolResult {
        val sessionId = context.sessionId ?: return ToolResult.Error("缺少会话上下文", "NO_SESSION")
        val toSessionId = args["toSessionId"]?.let { raw ->
            val primitive = raw as? JsonPrimitive
            primitive?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: return ToolResult.Error("参数无效：toSessionId 必须是非空字符串", "INVALID_ARGS")
        }
        val message = (args["message"] as? JsonPrimitive)?.contentOrNull?.trim()
        if (message.isNullOrBlank()) {
            return ToolResult.Error("参数无效：message 不能为空", "INVALID_ARGS")
        }
        if (message.length > MESSAGE_MAX) {
            return ToolResult.Error("消息过长（上限 $MESSAGE_MAX 字）", "INVALID_ARGS")
        }

        val sender = sessionUseCase.getSessionById(sessionId)
        val event = if (toSessionId == null) {
            val parentSessionId = sender?.parentId
                ?: return ToolResult.Error("当前会话不是子代理，无法向主会话发送消息", "NO_PARENT")
            SubAgentEvent(
                subSessionId = sessionId,
                parentSessionId = parentSessionId,
                type = SubAgentEventType.MESSAGE_FROM_SUB,
                detail = message
            )
        } else {
            if (sender == null) return ToolResult.Error("当前会话不存在", "NO_SESSION")
            val child = sessionUseCase.getSessionById(toSessionId)
            if (child?.parentId != sessionId) {
                return ToolResult.Error("目标不是当前会话的直接子代理", "NOT_YOUR_SUBAGENT")
            }
            if (!eventBus.isActiveDirectChild(sessionId, toSessionId)) {
                return ToolResult.Error("目标子代理已结束或不在运行，未唤醒", "INACTIVE_RECIPIENT")
            }
            SubAgentEvent(
                subSessionId = toSessionId,
                parentSessionId = sessionId,
                type = SubAgentEventType.MESSAGE_FROM_PARENT,
                detail = message
            )
        }

        if (!eventBus.tryEmitMessage(event)) {
            return ToolResult.Error("消息队列不可用，未提交", "MESSAGE_UNAVAILABLE")
        }
        FileLogger.i(TAG, "会话发送消息: session=$sessionId recipient=${event.subSessionId}")
        return ToolResult.Success(
            buildJsonObject {
                put("state", "sent")
                put("message", "消息已提交到目标会话的异步通知通道；收件方忙时搭车送达，空闲时触发后续轮次。")
            }
        )
    }
}
