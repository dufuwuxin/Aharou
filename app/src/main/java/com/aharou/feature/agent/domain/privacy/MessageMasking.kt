package com.aharou.feature.agent.domain.privacy

import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import com.aharou.core.privacy.OutboundMasker
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.provider.AIResponse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val UNICODE_ESCAPE_DIGITS = 4

/**
 * 出站脱敏在「消息层」的落地：把将要发出去的历史消息里的文本换成占位符。
 *
 * 只覆盖会进入模型上下文的文本（用户消息、工具结果、助手历史正文与思考、历史工具参数）。
 * 图片/附件不动——脱敏规则是文本正则，碰到 base64 只会白跑一遍。
 */
data class MaskedOutboundRequest(val systemPrompt: String, val messages: List<AgentMessage>)

private enum class JsonPrimitiveType { NUMBER, BOOLEAN }

private data class TypedJsonPrimitiveEvidence(
    val type: JsonPrimitiveType,
    val witness: String,
    val jsonValue: String,
)

private data class MaskerTypeEvidence(
    val nonce: String = UUID.randomUUID().toString(),
    val byPlaceholder: MutableMap<String, TypedJsonPrimitiveEvidence> = mutableMapOf(),
)

private object TypedJsonPrimitiveEvidenceStore {
    private val byMasker = Collections.synchronizedMap(WeakHashMap<OutboundMasker, MaskerTypeEvidence>())

    fun witness(masker: OutboundMasker, type: JsonPrimitiveType, primitive: JsonPrimitive): TypedJsonPrimitiveEvidence =
        synchronized(byMasker) {
            val scope = byMasker.getOrPut(masker) { MaskerTypeEvidence() }
            TypedJsonPrimitiveEvidence(
                type = type,
                witness = "AHAROU_TYPED_JSON_${type.name}_${scope.nonce}:${primitive}",
                jsonValue = primitive.toString(),
            )
        }

    fun register(masker: OutboundMasker, placeholder: String, evidence: TypedJsonPrimitiveEvidence) {
        synchronized(byMasker) {
            byMasker.getOrPut(masker) { MaskerTypeEvidence() }.byPlaceholder[placeholder] = evidence
        }
    }

    fun get(masker: OutboundMasker, placeholder: String): TypedJsonPrimitiveEvidence? = synchronized(byMasker) {
        byMasker[masker]?.byPlaceholder?.get(placeholder)
    }
}

fun maskedOutboundRequest(systemPrompt: String, messages: List<AgentMessage>,
    masker: OutboundMasker?): MaskedOutboundRequest {
    if (masker == null) return MaskedOutboundRequest(systemPrompt, messages)
    maskJsonText(systemPrompt, masker)
    val masked = messages.maskedForOutbound(masker)
    return MaskedOutboundRequest(maskJsonText(systemPrompt, masker), masked)
}

fun List<AgentMessage>.maskedForOutbound(masker: OutboundMasker): List<AgentMessage> {
    forEach { it.maskedForOutbound(masker) }
    return map { it.maskedForOutbound(masker) }
}

private fun AgentMessage.maskedForOutbound(masker: OutboundMasker): AgentMessage {
    val msg = this
    return when (msg) {
        is AgentMessage.UserMessage -> msg.copy(content = maskJsonText(msg.content, masker))
        is AgentMessage.ToolResultMessage -> msg.copy(
            result = maskJsonText(msg.result, masker),
            modelResult = msg.modelResult?.let { maskJsonText(it, masker) }
        )
        is AgentMessage.AssistantMessage -> msg.copy(
            content = maskJsonText(msg.content, masker),
            reasoning = if (msg.signature.isNotBlank() ||
                msg.thinkingBlocksJson.isNotBlank()) msg.reasoning else masker.mask(msg.reasoning),
            toolCalls = msg.toolCalls.map {
                it.copy(arguments = transformArguments(it.arguments, masker, preservePrimitiveTypes = true))
            }
        )
    }
}

/**
 * 回填：把模型回复里的占位符换回真值。
 *
 * 必须作用在**完整文本**上（流式收流结束后的 Final），不能逐 chunk 处理——
 * 占位符可能被切在两个 chunk 之间，逐片替换永远匹配不上。
 */
private fun OutboundMasker.restoreJsonContent(content: String): String {
    if (!content.contains(TYPED_NUMBER_PREFIX) && !content.contains(TYPED_BOOLEAN_PREFIX)) {
        return restoreComplete(content)
    }
    return runCatching { JsonTextMasker(content, this, restoring = true).mask() }
        .getOrElse { restoreComplete(content) }
}

fun AIResponse.restoredFromOutbound(masker: OutboundMasker): AIResponse = copy(
    content = masker.restoreJsonContent(content),
    toolCalls = toolCalls.map { it.copy(arguments = restoreArguments(it.arguments, masker)) }
)

/** 工具参数的字符串值递归替换（对象/数组都进去，非字符串原样保留）。 */
internal fun maskJsonText(text: String, masker: OutboundMasker): String =
    runCatching { JsonTextMasker(text, masker).mask() }.getOrElse { maskInvalidJsonText(text, masker) }

private fun OutboundMasker.maskJsonValue(key: String, value: String): String {
    val generic = mask(value)
    val fieldValue = maskField(key, value)
    return if (fieldValue != value) fieldValue else generic
}

private fun transformArguments(
    args: Map<String, JsonElement>,
    masker: OutboundMasker,
    preservePrimitiveTypes: Boolean = false,
): Map<String, JsonElement> = args.mapValues { (key, value) ->
    transformElement(value, key, masker, preservePrimitiveTypes)
}

private fun transformElement(
    element: JsonElement,
    key: String,
    masker: OutboundMasker,
    preservePrimitiveTypes: Boolean = false,
): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.mapValues { (childKey, value) ->
        transformElement(value, childKey, masker, preservePrimitiveTypes)
    })
    is JsonArray -> JsonArray(element.map { transformElement(it, key, masker, preservePrimitiveTypes) })
    is JsonNull -> element
    is JsonPrimitive -> {
        val masked = masker.maskJsonValue(key, element.content)
        if (masked == element.content) element
        else if (preservePrimitiveTypes) typedJsonPrimitive(element, masked, masker)
        else JsonPrimitive(masked)
    }
}

private fun typedJsonPrimitive(primitive: JsonPrimitive, masked: String, masker: OutboundMasker): JsonPrimitive {
    if (primitive.isString) return JsonPrimitive(masked)
    val type = if (primitive.content == "true" || primitive.content == "false") {
        JsonPrimitiveType.BOOLEAN
    } else {
        JsonPrimitiveType.NUMBER
    }
    val evidence = TypedJsonPrimitiveEvidenceStore.witness(masker, type, primitive)
    val placeholder = masker.maskField("password", evidence.witness)
    TypedJsonPrimitiveEvidenceStore.register(masker, placeholder, evidence)
    val prefix = if (type == JsonPrimitiveType.NUMBER) TYPED_NUMBER_PREFIX else TYPED_BOOLEAN_PREFIX
    return JsonPrimitive("$prefix$placeholder}}")
}

private fun restoreArguments(args: Map<String, JsonElement>, masker: OutboundMasker): Map<String, JsonElement> =
    args.mapValues { (_, value) -> restoreElement(value, masker) }

private fun restoreElement(element: JsonElement, masker: OutboundMasker): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.mapValues { (_, value) -> restoreElement(value, masker) })
    is JsonArray -> JsonArray(element.map { restoreElement(it, masker) })
    is JsonNull -> element
    is JsonPrimitive -> if (element.isString) {
        restoreTypedPrimitive(element.content, masker) ?: JsonPrimitive(masker.restoreComplete(element.content))
    } else {
        element
    }
}

private fun restoreTypedPrimitive(value: String, masker: OutboundMasker): JsonPrimitive? {
    val prefix = when {
        value.startsWith(TYPED_NUMBER_PREFIX) -> TYPED_NUMBER_PREFIX
        value.startsWith(TYPED_BOOLEAN_PREFIX) -> TYPED_BOOLEAN_PREFIX
        else -> return null
    }
    if (!value.endsWith("}}") || value.length <= prefix.length + 2) return null
    val masked = value.substring(prefix.length, value.length - 2)
    val restored = masker.restoreComplete(masked)
    if (restored == masked) return null
    val evidence = TypedJsonPrimitiveEvidenceStore.get(masker, masked) ?: return JsonPrimitive(restored)
    return restoreTypedPrimitiveEvidence(prefix, evidence, restored)
}

private fun restoreTypedPrimitiveEvidence(
    prefix: String,
    evidence: TypedJsonPrimitiveEvidence,
    restored: String,
): JsonPrimitive {
    val original = runCatching { Json.parseToJsonElement(evidence.jsonValue) as? JsonPrimitive }.getOrNull()
        ?: return JsonPrimitive(restored)
    val markerType = if (prefix == TYPED_NUMBER_PREFIX) JsonPrimitiveType.NUMBER else JsonPrimitiveType.BOOLEAN
    val originalTypeMatches = when (markerType) {
        JsonPrimitiveType.NUMBER -> !original.isString && original.content != "true" && original.content != "false"
        JsonPrimitiveType.BOOLEAN -> original.content == "true" || original.content == "false"
    }
    return if (evidence.witness != restored || evidence.type != markerType || !originalTypeMatches) {
        JsonPrimitive(original.content)
    } else original
}

private class JsonTextMasker(
    private val text: String,
    private val masker: OutboundMasker,
    private val restoring: Boolean = false,
) {
    private var cursor = 0
    private val replacements = mutableListOf<SourceReplacement>()

    fun mask(rootKey: String = ""): String {
        skipWhitespace()
        parseValue(rootKey)
        skipWhitespace()
        require(cursor == text.length)
        return applyReplacements(text, replacements)
    }

    private fun parseValue(key: String) {
        skipWhitespace()
        require(cursor < text.length)
        when (text[cursor]) {
            '{' -> parseObject()
            '[' -> parseArray(key)
            '"' -> parseStringValue(key)
            't' -> parseLiteral("true", key)
            'f' -> parseLiteral("false", key)
            'n' -> parseLiteral("null", key)
            '-', in '0'..'9' -> parseNumber(key)
            else -> error("Invalid JSON value")
        }
    }

    private fun parseObject() {
        cursor++
        skipWhitespace()
        if (take('}')) return
        while (true) {
            skipWhitespace()
            val (key, end) = readJsonString(text, cursor)
            val maskedKey = if (restoring) masker.restoreComplete(key) else masker.mask(key)
            if (maskedKey != key) replacements += SourceReplacement(cursor, end, JsonPrimitive(maskedKey).toString())
            cursor = end
            skipWhitespace()
            expect(':')
            parseValue(key)
            skipWhitespace()
            if (take('}')) return
            expect(',')
        }
    }

    private fun parseArray(key: String) {
        cursor++
        skipWhitespace()
        if (take(']')) return
        while (true) {
            parseValue(key)
            skipWhitespace()
            if (take(']')) return
            expect(',')
        }
    }

    private fun parseStringValue(key: String) {
        val start = cursor
        val (value, end) = readJsonString(text, cursor)
        cursor = end
        replaceValue(key, value, start, end)
    }

    private fun parseLiteral(literal: String, key: String) {
        val start = cursor
        require(text.startsWith(literal, cursor))
        cursor += literal.length
        if (literal != "null") replaceValue(key, literal, start, cursor)
    }

    private fun parseNumber(key: String) {
        val start = cursor
        take('-')
        require(cursor < text.length)
        if (take('0')) {
            require(cursor == text.length || !isJsonDigit(text[cursor]))
        } else {
            require(cursor < text.length && text[cursor] in '1'..'9')
            cursor++
            while (cursor < text.length && isJsonDigit(text[cursor])) cursor++
        }
        parseNumberSuffix()
        replaceValue(key, text.substring(start, cursor), start, cursor)
    }

    private fun parseNumberSuffix() {
        if (take('.')) {
            require(cursor < text.length && isJsonDigit(text[cursor]))
            while (cursor < text.length && isJsonDigit(text[cursor])) cursor++
        }
        if (cursor < text.length && (text[cursor] == 'e' || text[cursor] == 'E')) {
            cursor++
            if (!take('+')) take('-')
            require(cursor < text.length && isJsonDigit(text[cursor]))
            while (cursor < text.length && isJsonDigit(text[cursor])) cursor++
        }
    }

    private fun replaceValue(key: String, value: String, start: Int, end: Int) {
        if (restoring) {
            val restored = restoreTypedPrimitive(value, masker) ?: JsonPrimitive(masker.restoreComplete(value))
            if (restored != JsonPrimitive(value)) {
                replacements += SourceReplacement(start, end, restored.toString())
            }
            return
        }
        val masked = masker.maskJsonValue(key, value)
        if (masked != value) {
            val primitive = Json.parseToJsonElement(text.substring(start, end)) as? JsonPrimitive
            val replacement = when {
                primitive == null || primitive.isString -> JsonPrimitive(masked)
                else -> typedJsonPrimitive(primitive, masked, masker)
            }.toString()
            replacements += SourceReplacement(start, end, replacement)
        }
    }

    private fun skipWhitespace() {
        while (cursor < text.length && text[cursor] in JSON_WHITESPACE) cursor++
    }

    private fun take(char: Char): Boolean {
        if (cursor >= text.length || text[cursor] != char) return false
        cursor++
        return true
    }

    private fun expect(char: Char) {
        require(take(char))
    }
}

private fun maskInvalidJsonText(text: String, masker: OutboundMasker): String {
    val replacements = mutableListOf<SourceReplacement>()
    var cursor = 0
    while (cursor < text.length) {
        if (text[cursor] != '"') {
            cursor++
            continue
        }
        val key = runCatching { readJsonString(text, cursor) }.getOrNull()
        if (key == null) {
            cursor++
            continue
        }
        val maskedKey = masker.mask(key.first)
        if (maskedKey != key.first) {
            replacements += SourceReplacement(cursor, key.second, JsonPrimitive(maskedKey).toString())
        }
        val valueStart = readInvalidJsonValueStart(text, key.second)
        if (valueStart == null) {
            cursor = key.second
            continue
        }
        when (text.getOrNull(valueStart)) {
            '[', '{' -> {
                cursor = maskInvalidJsonCompound(text, valueStart, key.first, masker, replacements)
                continue
            }
        }
        val value = runCatching { readJsonScalar(text, valueStart) }.getOrNull()
        if (value == null) {
            cursor = key.second
            continue
        }
        val masked = masker.maskJsonValue(key.first, value.value)
        if (masked != value.value) {
            replacements += SourceReplacement(value.start, value.end, JsonPrimitive(masked).toString())
        }
        cursor = value.end
    }
    return masker.mask(applyReplacements(text, replacements))
}

private fun readInvalidJsonValueStart(text: String, keyEnd: Int): Int? {
    var valueStart = keyEnd
    while (valueStart < text.length && text[valueStart] in JSON_WHITESPACE) valueStart++
    if (valueStart >= text.length || text[valueStart] != ':') return null
    valueStart++
    while (valueStart < text.length && text[valueStart] in JSON_WHITESPACE) valueStart++
    return valueStart
}

private fun maskInvalidJsonCompound(
    text: String,
    valueStart: Int,
    key: String,
    masker: OutboundMasker,
    replacements: MutableList<SourceReplacement>,
): Int {
    val compoundEnd = readJsonCompoundEnd(text, valueStart) ?: return valueStart + 1
    val original = text.substring(valueStart, compoundEnd)
    val masked = runCatching { JsonTextMasker(original, masker).mask(key) }.getOrNull() ?: return valueStart + 1
    if (masked != original) replacements += SourceReplacement(valueStart, compoundEnd, masked)
    return compoundEnd
}

private fun readJsonCompoundEnd(text: String, start: Int): Int? {
    var cursor = start
    var depth = 0
    while (cursor < text.length) {
        when (text[cursor]) {
            '"' -> cursor = runCatching { readJsonString(text, cursor).second }.getOrNull() ?: return null
            '{', '[' -> {
                depth++
                cursor++
            }
            '}', ']' -> {
                depth--
                cursor++
                if (depth == 0) return cursor
                if (depth < 0) return null
            }
            else -> cursor++
        }
    }
    return null
}

private fun readJsonScalar(text: String, start: Int): JsonScalar? {
    if (start >= text.length) return null
    if (text[start] == '"') {
        val (value, end) = readJsonString(text, start)
        return JsonScalar(value, start, end)
    }
    var end = start
    while (end < text.length && text[end] !in JSON_WHITESPACE && text[end] !in ",]}") end++
    if (end == start) return null
    val primitive = runCatching { Json.parseToJsonElement(text.substring(start, end)) as? JsonPrimitive }.getOrNull()
        ?: return null
    if (primitive is JsonNull) return null
    return JsonScalar(primitive.content, start, end)
}

private fun readJsonString(text: String, start: Int): Pair<String, Int> {
    require(text.getOrNull(start) == '"')
    var cursor = start + 1
    while (cursor < text.length) {
        when (val char = text[cursor++]) {
            '"' -> {
                val primitive = Json.parseToJsonElement(text.substring(start, cursor)) as? JsonPrimitive
                    ?: error("Invalid JSON string")
                require(primitive.isString)
                return primitive.content to cursor
            }
            '\\' -> {
                require(cursor < text.length)
                if (text[cursor++] == 'u') {
                    require(cursor + UNICODE_ESCAPE_DIGITS <= text.length)
                    cursor += UNICODE_ESCAPE_DIGITS
                }
            }
            else -> require(char >= ' ')
        }
    }
    error("Unterminated JSON string")
}

private fun applyReplacements(text: String, replacements: List<SourceReplacement>): String {
    if (replacements.isEmpty()) return text
    return buildString {
        var cursor = 0
        replacements.sortedBy { it.start }.forEach { replacement ->
            append(text.substring(cursor, replacement.start))
            append(replacement.value)
            cursor = replacement.end
        }
        append(text.substring(cursor))
    }
}

private fun isJsonDigit(char: Char): Boolean = char in '0'..'9'

private data class SourceReplacement(val start: Int, val end: Int, val value: String)
private data class JsonScalar(val value: String, val start: Int, val end: Int)
private val JSON_WHITESPACE = setOf(' ', '\t', '\r', '\n')
private const val TYPED_NUMBER_PREFIX = "{{SECRET_NUMBER:"
private const val TYPED_BOOLEAN_PREFIX = "{{SECRET_BOOLEAN:"
