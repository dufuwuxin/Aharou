package com.aharou.feature.agent.presentation

import android.content.Context
import com.aharou.R
import com.aharou.feature.agent.domain.workflow.AgentEvent

/**
 * 失败文案：服务端给了类型码（如拒答/上下文超限）时用本地化说明，
 * 并附上服务端的具体理由（如果有）；无类型码时直接展示原错误文本。
 */
internal fun AgentEvent.Failed.describeFailure(context: Context): String {
    val localized = when (reasonCode) {
        // Gemini 的 finishReason 全大写，这几种与 Anthropic 的 refusal 同义（内容策略拦截）。
        "refusal", "SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST",
            "SPII" -> context.getString(R.string.agent_stop_refusal)
        "model_context_window_exceeded" -> context.getString(R.string.agent_stop_context_exceeded)
        "input_budget_exceeded" -> context.getString(R.string.agent_input_budget_exceeded)
        com.aharou.feature.agent.domain.workflow.LLM_CALL_BUDGET_EXCEEDED_CODE ->
            context.getString(R.string.agent_stop_call_budget)
        "empty_response" -> context.getString(R.string.agent_stop_empty_response)
        else -> null
    } ?: return error
    return if (error.isBlank()) localized else "$localized\n${error}"
}
