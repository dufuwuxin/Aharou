package com.aharou.feature.agent.domain.subagent

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.common.Frontmatter
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.model.ReasoningEffort
import com.aharou.feature.workspace.domain.FileAccessProvider

/**
 * 解析单个子代理定义文件（`agents/<name>.md`）：YAML frontmatter 为配置，正文为 agent 提示词。
 * 与 [com.aharou.feature.agent.domain.skill.SkillParser] 同一套 frontmatter 约定。
 */
object AgentDefinitionParser {
    private const val TAG = "AgentDefinitionParser"
    private const val MAX_DESC_CHARS = 500

    /** 正文为空视为非法定义（agent 必须有提示词），返回 null。定义文件经 [provider] 以容器路径读取。 */
    fun parse(provider: FileAccessProvider, filePath: String): AgentDefinition? {
        val text = runCatching { provider.readFile(filePath) }.getOrElse {
            FileLogger.w(TAG, "读取子代理定义失败: $filePath", it)
            return null
        }

        return parseText(text, filePath)
    }

    /** Parse a packaged or retained role definition without requiring a writable workspace copy. */
    fun parseText(text: String, filePath: String): AgentDefinition? {
        val (frontmatter, body) = Frontmatter.splitAndParse(text.removePrefix("\uFEFF"), TAG, "解析子代理定义 YAML 失败")
        val prompt = body.trim()
        if (prompt.isEmpty()) return null

        val fileName = filePath.substringAfterLast('/')
        val name = frontmatter["name"]?.toString()?.trim()?.takeIf { it.isNotBlank() }
            ?: fileName.substringBeforeLast('.')
        val description = (frontmatter["description"]?.toString() ?: "").take(MAX_DESC_CHARS)

        val rawTags = frontmatter["tags"]
        val tagStrings = when (rawTags) {
            null -> emptyList()
            is String -> rawTags.split(',')
            is List<*> -> if (rawTags.all { it is String }) rawTags.filterIsInstance<String>() else return null
            else -> return null
        }
        val tags = AgentDefinition.normalizeTags(tagStrings)
        if (!AgentDefinition.validTags(tags)) {
            FileLogger.w(TAG, "Invalid role tags: $filePath")
            return null
        }
        return AgentDefinition(
            name = name,
            description = description,
            providerId = frontmatter["provider"]?.toString()?.trim()?.takeIf { it.isNotBlank() },
            model = frontmatter["model"]?.toString()?.trim()?.takeIf { it.isNotBlank() },
            reasoningEffort = frontmatter["reasoningEffort"]?.toString()?.trim()?.lowercase()
                ?.takeIf { it in VALID_EFFORTS },
            mode = parseMode(frontmatter["mode"]),
            allowedTools = stringList(frontmatter["tools"]),
            disallowedTools = stringList(frontmatter["disallowedTools"]),
            allowedAgents = parseNames(frontmatter["allowedAgents"]) ?: return null,
            privateTools = parseNames(frontmatter["privateTools"]) ?: return null,
            skills = stringList(frontmatter["skills"]),
            inject = parseInject(frontmatter["inject"]),
            keywordInjections = parseKeywordInjections(frontmatter["keywordInjection"]),
            prompt = prompt,
            filePath = filePath,
            tags = tags
        )
    }

    private fun parseNames(raw: Any?): List<String>? = when (raw) {
        null -> emptyList()
        is List<*> -> if (raw.any { it !is String || it.isBlank() }) null
            else raw.filterIsInstance<String>().map { it.trim() }.distinct()
        is String -> raw.split(',').map { it.trim() }
            .takeIf { values -> values.none { it.isBlank() } }?.distinct()
        else -> null
    }

    /** 同时接受 YAML 列表与逗号分隔字符串两种写法。 */
    internal fun stringList(raw: Any?): List<String> = when (raw) {
        null -> emptyList()
        is List<*> -> raw.mapNotNull { it?.toString()?.trim() }.filter { it.isNotEmpty() }
        is String -> raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        else -> emptyList()
    }

    /** 模式取值：忽略大小写与连字符/下划线差异，非法值回退 null（继承父会话）。 */
    internal fun parseMode(raw: Any?): AgentMode? {
        val token = raw?.toString()?.trim()?.uppercase()
            ?.replace("-", "")?.replace("_", "")
            ?.takeIf { it.isNotEmpty() } ?: return null
        return AgentMode.fromStored(token)
    }

    /** 只有省略字段时使用默认记忆视图；显式空值、none或旧入口标记均不启用隐式默认项。 */
    internal fun parseInject(raw: Any?): Set<InjectPart> {
        if (raw == null) return AgentDefinition.DEFAULT_INJECT
        val tokens = stringList(raw)
        if (tokens.isEmpty() || tokens.any { it.equals("none", ignoreCase = true) }) return emptySet()
        val parsed = tokens.mapNotNull { InjectPart.fromToken(it) }.toMutableSet()
        if (tokens.any { token ->
                token.trim().lowercase().replace("-", "").replace("_", "") in
                    setOf("base", "mainrules", "projectrules", "projectrule")
            }) parsed += InjectPart.MEMORY
        return parsed
    }

    /** keywordInjection: [{keywords: [a,b], inject: "..."}] 列表。非法子项整体跳过。 */
    private fun parseKeywordInjections(raw: Any?): List<KeywordInjection> {
        val list = raw as? List<*> ?: return emptyList()
        return if (list.isEmpty()) emptyList() else list.mapNotNull { raw ->
            val map = raw as? Map<*, *> ?: return@mapNotNull null
            val keywordsRaw = map["keywords"]
            val injectRaw = map["inject"]?.toString()?.trim()
            if (injectRaw.isNullOrBlank()) return@mapNotNull null
            val keywords = when (keywordsRaw) {
                is List<*> -> keywordsRaw.mapNotNull { it?.toString()?.trim() }.filter { it.isNotEmpty() }
                is String -> keywordsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                else -> emptyList()
            }
            if (keywords.isEmpty()) return@mapNotNull null
            KeywordInjection(keywords, injectRaw)
        }
    }

    private val VALID_EFFORTS = ReasoningEffort.entries.mapNotNull { it.apiValue }.toSet()

    /**
     * 把设置页表单写回定义文件文本（frontmatter + 正文），与 [parse] 成对。
     *
     * `name` 总是写出来并与文件名保持一致，避免出现「文件名一个名、frontmatter 另一个名」。
     * 工具名是标识符，直接进方括号列表；其余文本字段一律加引号，免得描述里的冒号或 # 把 YAML 弄坏。
     */
    fun serialize(
        name: String,
        description: String,
        providerId: String?,
        model: String?,
        reasoningEffort: String?,
        mode: AgentMode? = null,
        allowedTools: List<String>,
        disallowedTools: List<String>,
        skills: List<String> = emptyList(),
        keywordInjections: List<KeywordInjection> = emptyList(),
        inject: Set<InjectPart>,
        prompt: String,
        tags: List<String> = emptyList(),
        allowedAgents: List<String> = emptyList(),
        privateTools: List<String> = emptyList()
    ): String = buildString {
        require(AgentDefinition.validTags(tags)) {
            "Invalid role tags (maximum 24 tags, 64 characters each; no commas or control characters)"
        }
        appendLine("---")
        appendLine("name: ${Frontmatter.quote(name)}")
        appendLine("description: ${Frontmatter.quote(description)}")
        providerId?.takeIf { it.isNotBlank() }?.let { appendLine("provider: ${Frontmatter.quote(it)}") }
        model?.takeIf { it.isNotBlank() }?.let { appendLine("model: ${Frontmatter.quote(it)}") }
        reasoningEffort?.takeIf { it in VALID_EFFORTS }?.let { appendLine("reasoningEffort: $it") }
        mode?.let { appendLine("mode: ${it.name.lowercase()}") }
        if (allowedTools.isNotEmpty()) appendLine("tools: [${allowedTools.joinToString(", ")}]")
        if (disallowedTools.isNotEmpty()) appendLine("disallowedTools: [${disallowedTools.joinToString(", ")}] ")
        if (allowedAgents
            .isNotEmpty()) appendLine("allowedAgents: [${allowedAgents.joinToString(", ") { Frontmatter.quote(it) }}]")
        if (privateTools.isNotEmpty()) {
            appendLine("privateTools: [${privateTools.joinToString(", ") { Frontmatter.quote(it) }}]")
        }
        if (skills.isNotEmpty()) appendLine("skills: [${skills.joinToString(", ") { Frontmatter.quote(it) }}]")
        if (tags.isNotEmpty())
            appendLine("tags: [${AgentDefinition.normalizeTags(tags).joinToString(", ") { Frontmatter.quote(it) }}]")
        if (keywordInjections.isNotEmpty()) {
            appendLine("keywordInjection:")
            for (k in keywordInjections) {
                appendLine("  - keywords: [${k.keywords.joinToString(", ") { Frontmatter.quote(it) }}]")
                appendLine("    inject: |-")
                k.injectContent.trim().lineSequence().forEach { appendLine("      $it") }
            }
        }
        val injectTokens = if (inject.isEmpty()) {
            "none"
        } else {
            InjectPart.entries.filter { it in inject }.joinToString(", ") { it.token }
        }
        appendLine("inject: [$injectTokens]")
        appendLine("---")
        appendLine(prompt.trim())
    }
}
