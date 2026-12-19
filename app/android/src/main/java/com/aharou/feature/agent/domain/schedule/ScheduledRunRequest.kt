package com.aharou.feature.agent.domain.schedule

import org.json.JSONObject

/**
 * 一条待运行的定时任务：认领后交给执行服务，或由服务起不来时落库、等会话层就绪后捡起。
 *
 * @param targetSessionId 目标会话；null 表示按 [workspacePath] 新建一个会话再跑。
 * @param workspacePath 目标会话的工作区；[targetSessionId] 非空时以会话自身的为准。
 */
data class ScheduledRunRequest(
    val taskId: String,
    val taskName: String,
    val prompt: String,
    val targetSessionId: String?,
    val workspacePath: String?,
)

/** 持久化派发快照，避免任务编辑后旧 prompt 走新路由。 */
internal object ScheduledRunSnapshot {
    private const val PREFIX = "aharou-scheduled-run-v1:"

    fun encode(request: ScheduledRunRequest): String = PREFIX + JSONObject().apply {
        put("taskId", request.taskId)
        put("taskName", request.taskName)
        put("prompt", request.prompt)
        put("targetSessionId", request.targetSessionId ?: JSONObject.NULL)
        put("workspacePath", request.workspacePath ?: JSONObject.NULL)
    }.toString()

    fun decode(raw: String): ScheduledRunRequest? {
        if (!raw.startsWith(PREFIX)) return null
        return runCatching {
            val json = JSONObject(raw.removePrefix(PREFIX))
            val taskId = json.optString("taskId")
            val taskName = json.optString("taskName")
            if (taskId.isBlank() || taskName.isBlank() || !json.has("prompt") || json.isNull("prompt")) {
                return null
            }
            ScheduledRunRequest(
                taskId = taskId,
                taskName = taskName,
                prompt = json.optString("prompt"),
                targetSessionId = json.optionalString("targetSessionId"),
                workspacePath = json.optionalString("workspacePath"),
            )
        }.getOrNull()
    }

    private fun JSONObject.optionalString(name: String): String? =
        if (isNull(name)) null else optString(name)
}
