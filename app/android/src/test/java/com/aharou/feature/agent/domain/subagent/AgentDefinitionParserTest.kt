package com.aharou.feature.agent.domain.subagent

import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.testutil.TestFileAccessProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentDefinitionParserTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val provider = TestFileAccessProvider()

    /**
     * 解析器契约里的路径是**容器路径**（POSIX 分隔符，见 [AgentDefinitionSource] 拼的 `"$base/${entry.name}"`），
     * 名字回退按 `/` 取 basename。Windows 上 `absolutePath` 用反斜杠，直接传进去会取不到文件名，
     * 这里先归一化成容器路径。
     */
    private fun parseFile(file: File): AgentDefinition? =
        AgentDefinitionParser.parse(provider, file.absolutePath.replace(File.separatorChar, '/'))

    private fun write(name: String, content: String): File =
        File(tempFolder.root, name).apply { writeText(content) }

    @Test
    fun utf8BomPreservesOwnershipInEditorAndExecution() {
        val file = write("file.md", "\uFEFF---\r\nname: owner\r\nprivateTools: [readFile]\r\n---\r\nRead")
        val parsed = requireNotNull(parseFile(file))
        assertEquals("owner", parsed.name)
        assertEquals(listOf("readFile"), parsed.privateTools)
        val roles = AgentDefinitionDirectoryScanner.scanForAccess(provider, tempFolder.root.absolutePath)
        assertEquals(listOf(parsed), roles)
        assertEquals(emptyList<String>(), RoleToolAccess(roles, null, false).filterNames(listOf("readFile")))
    }

    @Test
    fun damagedOwnershipMustNotReclassifyPrivateToolsAsPublic() {
        val role = tempFolder.newFile("owner.md")
        for (prefix in listOf("", "\uFEFF")) for (raw in listOf("[readFile", "[null]")) {
            role.writeText("$prefix---\nname: owner\nprivateTools: $raw\n---\nRead")
            val failure = runCatching {
                AgentDefinitionDirectoryScanner.scanForAccess(provider, tempFolder.root.absolutePath)
            }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
        }
    }

    @Test
    fun parse_legacyAllowModeWritesBackAsAuto() {
        val role = requireNotNull(parseFile(write("legacy.md", "---\nmode: allow\n---\nWork")))
        assertEquals(AgentMode.AUTO, role.mode)
        assertEquals(AgentMode.PLAN, role.mode?.limitedBy(AgentMode.PLAN))
        val serialized = AgentDefinitionParser.serialize(
            name = role.name, description = role.description, providerId = role.providerId,
            model = role.model, reasoningEffort = role.reasoningEffort, mode = role.mode,
            allowedTools = role.allowedTools, disallowedTools = role.disallowedTools,
            inject = role.inject, prompt = role.prompt
        )
        assertTrue(serialized.lineSequence().any { it == "mode: auto" })
        assertFalse(serialized.lineSequence().any { it == "mode: allow" })
        assertNull(parseFile(write("unknown.md", "---\nmode: unknown\n---\nWork"))?.mode)
    }

    @Test
    fun parse_fullFrontmatter() {
        val file = write(
            "researcher.md",
            """
            ---
            name: researcher
            description: 只读调研
            provider: DeepSeek
            model: deepseek-reasoner
            reasoningEffort: high
            mode: plan
            tools: [readFile, search]
            disallowedTools: [Bash]
            inject: [skills, memory]
            ---
            你是调研专家。
            """.trimIndent()
        )

        val def = parseFile(file)!!

        assertEquals("researcher", def.name)
        assertEquals("只读调研", def.description)
        assertEquals("DeepSeek", def.providerId)
        assertEquals("deepseek-reasoner", def.model)
        assertEquals("high", def.reasoningEffort)
        assertEquals(AgentMode.PLAN, def.mode)
        assertEquals(listOf("readFile", "search"), def.allowedTools)
        assertEquals(listOf("Bash"), def.disallowedTools)
        assertEquals(setOf(InjectPart.SKILLS, InjectPart.MEMORY), def.inject)
        assertEquals("你是调研专家。", def.prompt)
    }

    @Test
    fun parse_nameFallsBackToFileName() {
        val def = parseFile(write("coder.md", "---\ndescription: 写代码\n---\n正文"))!!

        assertEquals("coder", def.name)
    }

    @Test
    fun parse_defaultsWhenInjectOmitted() {
        val def = parseFile(write("a.md", "---\nname: a\n---\n正文"))!!

        assertEquals(AgentDefinition.DEFAULT_INJECT, def.inject)
        assertTrue(def.allowedTools.isEmpty())
        assertTrue(def.disallowedTools.isEmpty())
        assertTrue(def.allowedAgents.isEmpty())
        assertNull(def.providerId)
        assertNull(def.model)
        assertNull(def.reasoningEffort)
        assertNull(def.mode)
    }

    @Test
    fun parse_injectNoneMeansNoInjection() {
        val def = parseFile(write("a.md", "---\nname: a\ninject: [none]\n---\n正文"))!!

        assertTrue(def.inject.isEmpty())
    }

    /** 未知token不注入；旧静态规则token迁移到原生记忆受众而不丢失成员工作约定。 */
    @Test
    fun parse_legacyStaticMarkersMigrateToNativeMemoryOnly() {
        for (value in listOf("base,projectRules", "mainRules")) {
            val def = parseFile(write("a.md", "---\nname: a\ninject: [$value]\n---\n正文"))!!
            assertEquals(setOf(InjectPart.MEMORY), def.inject)
        }
        val unknown = parseFile(write("unknown.md", "---\nname: unknown\ninject: [bogus]\n---\n正文"))!!
        assertTrue(unknown.inject.isEmpty())
    }

    @Test
    fun parse_explicitEmptyInjectDoesNotEnableDefaults() {
        val def = parseFile(write("a.md", "---\nname: a\ninject: []\n---\n正文"))!!
        assertTrue(def.inject.isEmpty())
    }

    @Test
    fun parse_toolsAcceptsCommaSeparatedString() {
        val def = parseFile(
            write("a.md", "---\nname: a\ntools: readFile, search\n---\n正文")
        )!!

        assertEquals(listOf("readFile", "search"), def.allowedTools)
    }

    @Test
    fun parse_invalidReasoningEffortIgnored() {
        val def = parseFile(
            write("a.md", "---\nname: a\nreasoningEffort: turbo\n---\n正文")
        )!!

        assertNull(def.reasoningEffort)
        assertNull(def.mode)
    }

    @Test
    fun parse_blankPromptReturnsNull() {
        assertNull(parseFile(write("a.md", "---\nname: a\n---\n   \n")))
    }

    @Test
    fun parse_noFrontmatterTreatsWholeFileAsPrompt() {
        val def = parseFile(write("plain.md", "只有正文"))!!

        assertEquals("plain", def.name)
        assertEquals("只有正文", def.prompt)
    }

    @Test
    fun scan_onlyTopLevelMarkdownSortedByName() {
        write("b.md", "---\nname: b\n---\n正文")
        write("a.md", "---\nname: a\n---\n正文")
        write("notes.txt", "不是定义")
        File(tempFolder.root, "nested").mkdirs()
        File(File(tempFolder.root, "nested"), "c.md").writeText("---\nname: c\n---\n正文")

        val defs = AgentDefinitionDirectoryScanner.scan(provider, tempFolder.root.absolutePath)

        assertEquals(listOf("a", "b"), defs.map { it.name })
    }

    @Test
    fun scan_missingRootReturnsEmpty() {
        assertTrue(
            AgentDefinitionDirectoryScanner.scan(
                provider,
                File(tempFolder.root, "not-exists").absolutePath
            ).isEmpty()
        )
    }

    /**
     * 设置页存盘走 serialize，再读回来必须与存进去的完全一致；
     * 描述里的冒号、井号与引号是 YAML 重灾区，专门放进测数据。
     */
    @Test
    fun serialize_roundTripsThroughParse() {
        val text = AgentDefinitionParser.serialize(
            name = "researcher",
            description = "只读调研：先 search 定位，再 readFile 核实 #1 优先，别改文件",
            providerId = "deepseek",
            model = "deepseek-reasoner",
            reasoningEffort = "high",
            mode = AgentMode.PLAN,
            allowedTools = listOf("readFile", "search"),
            disallowedTools = listOf("Bash"),
            inject = setOf(InjectPart.SKILLS, InjectPart.MEMORY),
            prompt = "你是调研专家。\n\n结论要带 文件:行号 引用。",
            privateTools = listOf("script_build", "yes"),
            allowedAgents = listOf("Code Reviewer", "yes", "审阅 #1")
        )

        val def = parseFile(write("researcher.md", text))!!

        assertEquals("researcher", def.name)
        assertEquals("只读调研：先 search 定位，再 readFile 核实 #1 优先，别改文件", def.description)
        assertEquals("deepseek", def.providerId)
        assertEquals("deepseek-reasoner", def.model)
        assertEquals("high", def.reasoningEffort)
        assertEquals(AgentMode.PLAN, def.mode)
        assertEquals(listOf("readFile", "search"), def.allowedTools)
        assertEquals(listOf("Bash"), def.disallowedTools)
        assertEquals(setOf(InjectPart.SKILLS, InjectPart.MEMORY), def.inject)
        assertEquals("你是调研专家。\n\n结论要带 文件:行号 引用。", def.prompt)
        assertEquals(listOf("script_build", "yes"), def.privateTools)
        assertEquals(listOf("Code Reviewer", "yes", "审阅 #1"), def.allowedAgents)
    }

    @Test
    fun delegationPolicyMatchesOnlyExactRoleNamesUnlessListIsEmpty() {
        val legacy = AgentDefinition("delegate", "", prompt = "work")
        assertTrue(legacy.allowsAgent("Unlisted"))
        assertTrue(legacy.allowsAgent(null))
        val restricted = legacy.copy(allowedAgents = listOf("Code Reviewer"))
        assertTrue(restricted.allowsAgent("Code Reviewer"))
        assertFalse(restricted.allowsAgent("code reviewer"))
        assertFalse(restricted.allowsAgent("Reviewer"))
        assertFalse(restricted.allowsAgent(null))
    }

    @Test
    fun invalidDelegationListDoesNotBecomeUnrestricted() {
        val emptyName = AgentDefinitionParser.parseText("""---
name: reviewer
allowedAgents: ["Code Reviewer", " "]
---
Review""", "agents/reviewer.md")
        val wrongType = AgentDefinitionParser.parseText("""---
name: reviewer
allowedAgents: {agent: "Code Reviewer"}
---
Review""", "agents/reviewer.md")
        assertEquals(null, emptyName)
        assertEquals(null, wrongType)
    }

    /** 空注入集必须写成 [none]：省略会被解成默认注入项，恰好与用户的选择相反。 */
    @Test
    fun serialize_emptyInjectStaysEmptyAfterParse() {
        val text = AgentDefinitionParser.serialize(
            name = "bare",
            description = "",
            providerId = null,
            model = null,
            reasoningEffort = null,
            allowedTools = emptyList(),
            disallowedTools = emptyList(),
            inject = emptySet(),
            prompt = "只用自己的提示词。"
        )

        val def = parseFile(write("bare.md", text))!!

        assertTrue(def.inject.isEmpty())
        assertNull(def.providerId)
        assertNull(def.model)
        assertNull(def.reasoningEffort)
        assertNull(def.mode)
        assertTrue(def.allowedTools.isEmpty())
    }

    @Test
    fun isValidName_rejectsPathSeparatorsAndEmpty() {
        assertTrue(AgentDefinitionRepository.isValidName("researcher"))
        assertTrue(AgentDefinitionRepository.isValidName("代码审查"))
        assertFalse(AgentDefinitionRepository.isValidName(""))
        assertFalse(AgentDefinitionRepository.isValidName("  "))
        assertFalse(AgentDefinitionRepository.isValidName(".."))
        assertFalse(AgentDefinitionRepository.isValidName("a/b"))
        assertFalse(AgentDefinitionRepository.isValidName("a:b"))
        assertFalse(AgentDefinitionRepository.isValidName("a".repeat(41)))
    }

    @Test fun parseTextReadsPackagedRolesWithoutFileProvider() {
        val role = AgentDefinitionParser.parseText("""---
name: reviewer
description: verify changes
---
Review only the provided diff.
""", "assets/agents/reviewer.md")
        assertEquals("reviewer", role?.name)
        assertEquals("Review only the provided diff.", role?.prompt)
    }

}
