package com.aharou.feature.agent.domain.tool.custom

import com.aharou.core.util.shellQuote

/** 命令模板渲染结果：要么得到一条可执行命令，要么带着明确原因拒绝执行。 */
sealed interface CustomCommandRender {
    data class Success(val command: String) : CustomCommandRender
    data class Failure(val message: String, val code: String) : CustomCommandRender
}

/**
 * 自定义工具的命令模板渲染：按占位符所在 shell 引用上下文转义参数值。
 *
 * 几条硬规则（都是「宁可报错也不执行半条命令」的体现）：
 * - 模板为空 → 拒绝；
 * - 模板引用了未在参数表里声明的占位符 → 拒绝（多半是笔误，例如把 `{{path}}` 写成 `{{pth}}`）；
 * - 必需参数缺失或全是空白 → 拒绝；
 * - 可选参数缺失 → 替换成空字符串字面量 `''`，保持命令结构完整；
 * - 模板里一个占位符都没有 → 允许（固定命令，如 `df -h`，这也是合法工具）。
 *
 * 纯函数，不碰任何 Android / 协程 API，便于单测覆盖转义细节。
 */
object CustomCommandTemplate {

    /** `{{ name }}` 形式（花括号到参数名之间允许空格），参数名与工具名同一套字符集。 */
    val PLACEHOLDER_REGEX = Regex("""\{\{\s*([A-Za-z0-9_-]+)\s*\}\}""")

    const val CODE_EMPTY_TEMPLATE = "CUSTOM_TOOL_EMPTY_COMMAND"
    const val CODE_UNKNOWN_PLACEHOLDER = "CUSTOM_TOOL_UNKNOWN_PLACEHOLDER"
    const val CODE_MISSING_ARGUMENT = "CUSTOM_TOOL_MISSING_ARGUMENT"
    const val CODE_UNSUPPORTED_CONTEXT = "CUSTOM_TOOL_UNSUPPORTED_CONTEXT"
    private data class HereDocBody(
        val range: IntRange,
        val delimiterRange: IntRange,
        val terminatorRange: IntRange,
        val stripsTabs: Boolean,
        val quotedDelimiter: Boolean,
    )
    private data class HereDocHeader(
        val delimiter: String,
        val stripsTabs: Boolean,
        val quotedDelimiter: Boolean,
        val afterDelimiter: Int,
        val delimiterRange: IntRange,
    )


    /** 模板里出现的占位符名（按首次出现顺序去重），供界面做「模板用到了哪些参数」提示。 */
    fun placeholders(template: String): List<String> =
        PLACEHOLDER_REGEX.findAll(template).map { it.groupValues[1] }.distinct().toList()

    /**
     * 渲染命令。[values] 按参数名给字符串值（已由调用方从工具入参里取好）。
     *
     * 只扫描模板，不重新扫描参数：值里的 `{{x}}` 不会二次展开。
     * 无引用时使用 shellQuote；单 / 双引号中只转义该引用上下文的特殊字符。
     */
    fun render(
        template: String,
        parameters: List<CustomToolParameter>,
        values: Map<String, String?>
    ): CustomCommandRender = renderCommand(template, parameters, values, bindArguments = false)

    /**
     * 执行入口：模板作为 sh -c 的脚本，参数通过环境变量绑定，不进入 shell 源码。
     * 审批与执行使用同一份绑定命令。
     */
    fun renderForExecution(
        template: String,
        parameters: List<CustomToolParameter>,
        values: Map<String, String?>
    ): CustomCommandRender = renderCommand(template, parameters, values, bindArguments = true)

    fun renderForPermission(
        template: String,
        parameters: List<CustomToolParameter>,
        values: Map<String, String?>,
    ): CustomCommandRender = renderCommand(template, parameters, values, bindArguments = false, forPermission = true)

    private fun renderCommand(
        template: String,
        parameters: List<CustomToolParameter>,
        values: Map<String, String?>,
        bindArguments: Boolean,
        forPermission: Boolean = false,
    ): CustomCommandRender {
        if (template.isBlank()) {
            return CustomCommandRender.Failure("自定义工具的执行命令为空，无法执行。", CODE_EMPTY_TEMPLATE)
        }

        val used = placeholders(template)
        val declared = parameters.map { it.name }.toSet()
        val heredocs = if ((used.isNotEmpty() || forPermission) && "<<" in template) hereDocBodies(template) else emptyList()
        if (heredocs.isNotEmpty()) {
            val placeholderOffsets = PLACEHOLDER_REGEX.findAll(template).map { it.range.first }.toList()
            if (heredocs.any { doc -> placeholderOffsets.any { it in doc.delimiterRange || it in doc.terminatorRange } }) {
                return CustomCommandRender.Failure(
                    "固定模板的 HereDoc 分隔符不能使用参数占位符。",
                    CODE_UNSUPPORTED_CONTEXT,
                )
            }
            val unsupported = heredocs.firstOrNull { heredoc ->
                (heredoc.stripsTabs || heredoc.quotedDelimiter) && placeholderOffsets.any { it in heredoc.range }
            }
            if (unsupported != null) {
                val message = if (unsupported.stripsTabs) {
                    "固定模板暂不支持在剥离制表符的 HereDoc（<<-）正文中使用参数占位符。"
                } else {
                    "固定模板暂不支持在带引号的 HereDoc 中使用参数占位符。"
                }
                return CustomCommandRender.Failure(message, CODE_UNSUPPORTED_CONTEXT)
            }
        }
        val unknown = used.firstOrNull { it !in declared }
        if (unknown != null) {
            return CustomCommandRender.Failure(
                "执行命令引用了未声明的占位符 {{$unknown}}：请在参数里补上它，或改掉模板里的拼写。",
                CODE_UNKNOWN_PLACEHOLDER
            )
        }

        val missing = parameters.firstOrNull { it.required && values[it.name].isNullOrBlank() }
        if (missing != null) {
            return CustomCommandRender.Failure(
                "缺少必需参数: ${missing.name}（请在调用本工具时提供该参数）",
                CODE_MISSING_ARGUMENT
            )
        }

        if (forPermission) {
            return CustomCommandRender.Success(renderQuoted(template, values, heredocBodies = heredocs))
        }
        if (used.isEmpty()) return CustomCommandRender.Success(template)
        if (!bindArguments && heredocs.isEmpty()) return CustomCommandRender.Success(renderQuoted(template, values))

        val bindings = used.withIndex().associate { it.value to "__AHAROU_TEMPLATE_ARG_${it.index}" }
        val script = renderQuoted(template, emptyMap(), bindings, heredocs)
        val environment = used.joinToString(" ") { name ->
            "${bindings.getValue(name)}=${shellQuote(values[name].orEmpty())}"
        }
        return CustomCommandRender.Success("$environment sh -c ${shellQuote(script)} custom-tool")
    }

    private data class ShellFrame(
        var quote: Char? = null,
        val closing: Char? = null,
        var depth: Int = 0,
        val arithmetic: Boolean = false,
    )

    private fun hereDocBodies(template: String): List<HereDocBody> {
        val bodies = mutableListOf<HereDocBody>()
        val pending = mutableListOf<HereDocHeader>()
        val frames = mutableListOf(ShellFrame())
        var comment = false
        var wordStarted = false
        var index = 0
        while (index < template.length) {
            val char = template[index]
            val frame = frames.last()
            if (comment) {
                if (char == '\n') {
                    comment = false
                    index = addHereDocBodies(template, index + 1, pending, bodies)
                    wordStarted = false
                } else index++
                continue
            }
            if (frame.quote == '\'') {
                if (char == '\'') frame.quote = null
                index++
                continue
            }
            if (frame.quote == '"') {
                when {
                    char == '\\' -> index = (index + 2).coerceAtMost(template.length)
                    char == '"' -> { frame.quote = null; index++ }
                    char == '$' && template.getOrNull(index + 1) == '(' -> {
                        val arithmetic = template.getOrNull(index + 2) == '('
                        frames.add(ShellFrame(closing = ')', depth = if (arithmetic) 1 else 0, arithmetic = arithmetic))
                        wordStarted = false
                        index += if (arithmetic) 3 else 2
                    }
                    char == '`' -> {
                        frames.add(ShellFrame(closing = '`'))
                        wordStarted = false
                        index++
                    }
                    else -> index++
                }
                continue
            }
            when {
                frame.closing == '`' && char == '`' -> {
                    frames.removeAt(frames.lastIndex)
                    wordStarted = true
                    index++
                }
                frame.closing == ')' && frame.arithmetic && char == ')' && frame.depth == 1
                    && template.getOrNull(index + 1) == ')' -> {
                    frames.removeAt(frames.lastIndex)
                    wordStarted = true
                    index += 2
                }
                frame.closing == ')' && char == ')' && frame.depth == 0 -> {
                    frames.removeAt(frames.lastIndex)
                    wordStarted = true
                    index++
                }
                frame.closing == ')' && char == ')' -> { frame.depth--; index++ }
                frame.closing == ')' && char == '(' -> { frame.depth++; index++ }
                char == '\\' -> {
                    wordStarted = true
                    index = (index + 2).coerceAtMost(template.length)
                }
                char == '\'' || char == '"' -> { frame.quote = char; wordStarted = true; index++ }
                char == '$' && template.getOrNull(index + 1) == '(' -> {
                    val arithmetic = template.getOrNull(index + 2) == '('
                    frames.add(ShellFrame(closing = ')', depth = if (arithmetic) 1 else 0, arithmetic = arithmetic))
                    wordStarted = false
                    index += if (arithmetic) 3 else 2
                }
                char == '`' -> {
                    frames.add(ShellFrame(closing = '`'))
                    wordStarted = false
                    index++
                }
                char == '#' && !wordStarted -> { comment = true; index++ }
                frame.arithmetic && template.startsWith("<<", index) -> { wordStarted = true; index += 2 }
                template.startsWith("<<<", index) -> { wordStarted = false; index += 3 }
                template.startsWith("<<", index) -> {
                    val header = parseHereDocHeader(template, index)
                    if (header == null) index += 2 else {
                        pending.add(header)
                        index = header.afterDelimiter
                        wordStarted = true
                    }
                }
                char == '\n' -> {
                    index = addHereDocBodies(template, index + 1, pending, bodies)
                    wordStarted = false
                }
                char.isWhitespace() || char == ';' || char == '|' || char == '&' -> {
                    wordStarted = false
                    index++
                }
                else -> { wordStarted = true; index++ }
            }
        }
        addHereDocBodies(template, template.length, pending, bodies)
        return bodies
    }

    private fun parseHereDocHeader(template: String, operator: Int): HereDocHeader? {
        var index = operator + 2
        val stripsTabs = template.getOrNull(index) == '-'
        if (stripsTabs) index++
        while (template.getOrNull(index)?.let { it == ' ' || it == '\t' } == true) index++
        val delimiterStart = index
        val delimiter = StringBuilder()
        var quote: Char? = null
        var quoted = false
        while (index < template.length) {
            val char = template[index]
            if (quote != null) {
                if (char == quote) quote = null
                else if (char == '\\' && quote == '"' && template.getOrNull(index + 1) in listOf('$', '`', '"', '\\', '\n')) {
                    if (template[index + 1] != '\n') delimiter.append(template[index + 1])
                    index += 2
                    continue
                } else delimiter.append(char)
                index++
                continue
            }
            when {
                char == '\'' || char == '"' -> { quote = char; quoted = true; index++ }
                char == '\\' && index + 1 < template.length -> {
                    if (template[index + 1] != '\n') {
                        delimiter.append(template[index + 1])
                        quoted = true
                    }
                    index += 2
                }
                char.isWhitespace() || char == ';' || char == '|' || char == '&'
                    || char == '<' || char == '>' -> break
                else -> { delimiter.append(char); index++ }
            }
        }
        if (quote != null || (delimiter.isEmpty() && !quoted)) return null
        return HereDocHeader(delimiter.toString(), stripsTabs, quoted, index, delimiterStart until index)
    }

    private fun addHereDocBodies(
        template: String,
        start: Int,
        pending: MutableList<HereDocHeader>,
        bodies: MutableList<HereDocBody>,
    ): Int {
        var bodyStart = start
        for (header in pending) {
            val end = hereDocEnd(template, bodyStart, header)
            val bodyEnd = end?.first ?: template.length
            val afterEnd = end?.second ?: template.length
            bodies.add(
                HereDocBody(
                    bodyStart until bodyEnd,
                    header.delimiterRange,
                    bodyEnd until afterEnd,
                    header.stripsTabs,
                    header.quotedDelimiter,
                )
            )
            bodyStart = afterEnd
        }
        pending.clear()
        return bodyStart
    }

    private fun hereDocEnd(template: String, start: Int, header: HereDocHeader): Pair<Int, Int>? {
        var lineStart = start
        while (lineStart <= template.length) {
            val newline = template.indexOf('\n', lineStart).takeIf { it >= 0 } ?: template.length
            val line = template.substring(lineStart, newline).removeSuffix("\r")
            val delimiterLine = if (header.stripsTabs) line.dropWhile { it == '\t' } else line
            if (delimiterLine == header.delimiter) return lineStart to (newline + 1).coerceAtMost(template.length)
            if (newline == template.length) break
            lineStart = newline + 1
        }
        return null
    }

    /**
     * POSIX shell 的单引号中只需处理单引号；双引号中必须处理 $、反引号、双引号与反斜线。
     * $() / 反引号内部是新的命令引用域，不能沿用外层双引号状态。
     * 旧式反引号先进行一次反斜线处理，故其内的替换还需逐层保护 $、`、\。
     */
    private fun renderQuoted(
        template: String,
        values: Map<String, String?>,
        bindings: Map<String, String>? = null,
        heredocBodies: List<HereDocBody> = emptyList(),
    ): String {
        val frames = mutableListOf(ShellFrame())
        val result = StringBuilder()
        var index = 0
        while (index < template.length) {
            val frame = frames.last()
            val match = PLACEHOLDER_REGEX.find(template, index)?.takeIf { it.range.first == index }
            val char = template[index]
            if (heredocBodies.any { index in it.terminatorRange }) {
                result.append(char)
                index++
                continue
            }
            if (heredocBodies.any { index in it.range }) {
                if (char == '\\' && bindings != null) {
                    if (template.getOrNull(index + 1) == '\\') {
                        result.append("\\\\")
                        index += 2
                        continue
                    }
                    if (PLACEHOLDER_REGEX.find(template, index + 1)?.range?.first == index + 1) {
                        index++
                        continue
                    }
                }
                if (match != null) {
                    // Keep the template text in the permission projection without inserting HereDoc data.
                    val reference = bindings?.getValue(match.groupValues[1])?.let { "\${$it}" }
                    result.append(reference ?: match.value)
                    index = match.range.last + 1
                    continue
                }
                result.append(char)
                index++
                continue
            }
            if (match != null) {
                val value = values[match.groupValues[1]].orEmpty()
                val reference = bindings?.get(match.groupValues[1])?.let { "\${${it}}" }
                var literal = if (reference != null) when (frame.quote) {
                    '\'' -> "'\"$reference\"'"
                    '"' -> reference
                    else -> "\"$reference\""
                } else when (frame.quote) {
                    '\'' -> value.replace("'", "'\"'\"'")
                    '"' -> value.replace("\\", "\\\\").replace("$", "\\$")
                        .replace("`", "\\`").replace("\"", "\\\"")
                    else -> shellQuote(value)
                }
                repeat(frames.count { it.closing == '`' }) {
                    literal = literal.replace("\\", "\\\\").replace("$", "\\$").replace("`", "\\`")
                }
                result.append(literal)
                index = match.range.last + 1
                continue
            }
            if (char == '\\' && frame.quote != '\'' && index + 1 < template.length) {
                // A backslash before a placeholder escapes its opening brace, not the quoted value.
                if (PLACEHOLDER_REGEX.find(template, index + 1)?.range?.first == index + 1) {
                    index++
                } else {
                    result.append(char).append(template[index + 1])
                    index += 2
                }
                continue
            }
            when {
                frame.quote == '\'' -> if (char == '\'') frame.quote = null
                char == '\'' && frame.quote == null -> frame.quote = '\''
                char == '"' -> frame.quote = if (frame.quote == '"') null else '"'
                char == '$' && template.getOrNull(index + 1) == '(' -> {
                    result.append("$(")
                    frames.add(ShellFrame(closing = ')'))
                    index += 2
                    continue
                }
                char == '`' && frame.closing == '`' -> frames.removeAt(frames.lastIndex)
                char == '`' -> frames.add(ShellFrame(closing = '`'))
                char == '(' && frame.quote == null && frame.closing == ')' -> frame.depth++
                char == ')' && frame.quote == null && frame.closing == ')' -> {
                    if (frame.depth == 0) frames.removeAt(frames.lastIndex) else frame.depth--
                }
            }
            result.append(char)
            index++
        }
        return result.toString()
    }
}
