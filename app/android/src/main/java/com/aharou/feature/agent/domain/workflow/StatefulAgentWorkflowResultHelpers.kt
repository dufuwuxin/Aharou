package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.presentation.AgentAttachment
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * 从 sendFile 工具结果的 `files` 数组提取文件卡片元数据（含宿主本地路径，供 UI 打开文件用）。
 * 任一文件缺关键字段则整体返回空（与 sendFile 的原子语义一致）。
 */
internal fun extractAttachments(result: ToolResult): List<AgentAttachment> {
    val data = (result as? ToolResult.Success)?.data as? JsonObject ?: return emptyList()
    val files = data["files"] as? JsonArray ?: return emptyList()
    val attachments = files.mapNotNull { elem ->
        val obj = elem as? JsonObject ?: return@mapNotNull null
        val path = obj["path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val localPath = obj["local_path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: path.substringAfterLast('/')
        val mimeType = obj["mime_type"]?.jsonPrimitive?.contentOrNull ?: "application/octet-stream"
        AgentAttachment(
            fileName = name,
            containerPath = path,
            localPath = localPath,
            mimeType = mimeType,
            sizeBytes = obj["size_bytes"]?.jsonPrimitive?.longOrNull ?: 0L,
            isImage = obj["is_image"]?.jsonPrimitive?.booleanOrNull ?: mimeType.startsWith("image/")
        )
    }
    return if (attachments.size == files.size) attachments else emptyList()
}

/** 从回传给模型的 sendFile 结果中剥离宿主本地路径（模型只应看到容器路径）。 */
internal fun stripAttachments(result: ToolResult): ToolResult {
    val success = result as? ToolResult.Success ?: return result
    val data = success.data as? JsonObject ?: return result
    val strippedFiles = (data["files"] as? JsonArray)?.map { elem ->
        val obj = elem as? JsonObject ?: return@map elem
        JsonObject(obj.toMutableMap().apply { remove("local_path") })
    } ?: return result
    val strippedData = data.toMutableMap().apply {
        this["files"] = JsonArray(strippedFiles)
        this["files_attached"] = JsonPrimitive(true)
    }
    return ToolResult.Success(JsonObject(strippedData))
}
