package com.aharou.feature.agent.domain.provider

/**
 * OpenAI chat completion 返回的 content 可能是字符串或数组（多模态/生图模型）。
 * 数组元素里可能含 image_url 的 base64 data URL（几 MB），直接 toString() 会把整段 base64
 * 当成 assistant 文本落库，撑爆 SQLite CursorWindow 导致启动崩溃。这里只提取文本部分，
 * 图片只保留说明/远程 URL 引用，绝不把 base64 写进 content。
 */
internal fun Any?.asOpenAITextContent(): String = when (this) {
    null -> ""
    is String -> this
    is List<*> -> extractTextFromContentParts(this)
    else -> toString()
}

private const val INLINE_IMAGE_NOTICE = "\n[图片已省略：内嵌图片数据过大]"

private fun extractTextFromContentParts(parts: List<*>): String = buildString {
    for (part in parts) {
        when (part) {
            is Map<*, *> -> append(contentPartText(part))
            is String -> append(part)
        }
    }
}

private fun contentPartText(part: Map<*, *>): String = when (part["type"] as? String) {
    "text", "input_text", "output_text" -> (part["text"] as? String).orEmpty()
    "image_url" -> imageDescription(part["image_url"])
    "input_image" -> INLINE_IMAGE_NOTICE
    else -> ""
}

private fun imageDescription(image: Any?): String {
    val url = when (image) {
        is String -> image
        is Map<*, *> -> image["url"] as? String
        else -> null
    }
    return when {
        url.isNullOrBlank() -> ""
        url.startsWith("data:image", ignoreCase = true) -> INLINE_IMAGE_NOTICE
        else -> "\n[图片：$url]"
    }
}
