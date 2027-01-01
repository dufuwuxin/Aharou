package com.aharou.feature.agent.domain.model

/**
 * Agent 的工作模式。
 */
enum class AgentMode {
    BUILD, // 手动批准模式：未授权操作弹窗确认
    PLAN,  // 计划模式，拦截修改类操作，只读/探索为主
    AUTO,  // 自动批准模式：仍遵守项目 DENY 和系统强制门 —— Aharou 新会话默认
    ALL;   // 全部批准：仅跳过项目 DENY，不跳过系统硬拦截、原生授权、角色限制或构建许可

    companion object {
        fun fromNameOrNull(value: String?): AgentMode? = entries.firstOrNull { it.name == value }

        /** 仅用于读取旧数据；非法值的回退仍由调用方决定。 */
        fun fromStored(value: String?): AgentMode? =
            if (value == "ALLOW") AUTO else fromNameOrNull(value)
    }

    /** ALL may bypass project DENY; every larger value is a stricter child limit. */
    private val strictness: Int
        get() = when (this) {
            ALL -> 0
            AUTO -> 1
            BUILD -> 2
            PLAN -> 3
        }

    /**
     * 子会话模式收敛：取两者中更严的一档。
     * 子代理定义里的 mode 只能把权限收窄，不能放宽——否则父会话 PLAN 时派一个
     * `mode: auto` 的子代理，它就能绕过只读拦截直接改文件。
     */
    fun limitedBy(parent: AgentMode): AgentMode =
        if (strictness > parent.strictness) this else parent
}

/**
 * 一次独立的聊天会话。消息通过 sessionId 归属到会话，切换会话即切换聊天历史。
 */
data class ChatSession(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val workspacePath: String = "",
    val mode: AgentMode = AgentMode.BUILD,
    /** 进入 PLAN 前的模式（如 AUTO/ALL）；退出 PLAN 时恢复，null 视为 BUILD。 */
    val modeBeforePlan: AgentMode? = null,
    val reasoningEffort: ReasoningEffort = ReasoningEffort.DEFAULT,
    val providerId: String? = null,
    val model: String? = null,
    val totalInputTokens: Int = 0,
    val totalOutputTokens: Int = 0,
    val lastInputTokens: Int = 0,
    val isPinned: Boolean = false,
    /** 子代理会话：父会话 id；null 表示普通根会话。 */
    val parentId: String? = null,
    /** 子代理会话：派生子代理的类型（如 coder / researcher）；null 表示普通根会话。 */
    val subagentType: String? = null,
    val forkParentSessionId: String? = null,
    val forkAnchorMessageId: String? = null
)
