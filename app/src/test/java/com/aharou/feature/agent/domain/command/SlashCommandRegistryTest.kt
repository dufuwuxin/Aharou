package com.aharou.feature.agent.domain.command

import android.content.Context
import com.aharou.R
import com.aharou.feature.agent.domain.skill.Skill
import com.aharou.feature.agent.domain.skill.SkillRepository
import com.aharou.feature.plugin.runtime.HostPluginRuntime
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 斜杠命令注册表：菜单合并（内置命令在前 + 技能在后，去重排序）、发送时解析（含参数）与技能提示词构造。
 */
class SlashCommandRegistryTest {

    private val context = mockk<Context>()
    private val skillRepository = mockk<SkillRepository>()
    private val hostPlugins = mockk<HostPluginRuntime>()

    init { every { hostPlugins.commands } returns MutableStateFlow(emptyList()) }

    private fun action(cmdName: String, descRes: Int, takesArgs: Boolean = false) =
        object : ActionCommandHandler {
            override val name = cmdName
            override val descriptionRes = descRes
            override val acceptsArgs = takesArgs
            override fun execute(context: SlashCommandContext, args: String) = Unit
        }

    private fun skill(skillName: String, description: String, instructions: String = "body") =
        Skill(name = skillName, description = description, instructions = instructions)

    private val usage = action("usage", R.string.slash_command_usage_desc)
    private val compress = action("compress", R.string.slash_command_compress_desc)
    private val init = action("init", R.string.slash_command_init_desc)

    private fun registry(vararg handlers: ActionCommandHandler): SlashCommandRegistry {
        every { context.getString(R.string.slash_command_usage_desc) } returns "用量"
        every { context.getString(R.string.slash_command_compress_desc) } returns "压缩上下文"
        every { context.getString(R.string.slash_command_init_desc) } returns "初始化项目"
        return SlashCommandRegistry(handlers.toSet(), skillRepository, hostPlugins, context)
    }

    private fun prepare(registry: SlashCommandRegistry, skills: List<Skill>) {
        every { skillRepository.listCommandSkills() } returns skills
        runBlocking { registry.refresh() }
    }

    // ---- 菜单合并 ----

    @Test
    fun commands_includePluginCommandsAndBuiltinsWinNameCollisions() {
        val pluginCommands = MutableStateFlow(listOf(
            HostPluginRuntime.PluginCommand("fixture", "extension", "extension", "Plugin command"),
            HostPluginRuntime.PluginCommand("fixture", "usage", "usage", "Plugin usage")
        ))
        every { hostPlugins.commands } returns pluginCommands
        val registry = registry(usage)
        prepare(registry, listOf(skill("hello", "Same-name skill"), skill("report", "Report")))
        assertEquals(listOf("usage", "hello", "report", "extension"), registry.commands.value.map { it.name })
        assertEquals(SlashCommandKind.ACTION, registry.commands.value.first().kind)
        assertTrue(registry.resolve("/hello one two") is SlashCommandRegistry.ResolvedCommand.SkillCommand)
        val command = registry.resolve("/extension one two") as SlashCommandRegistry.ResolvedCommand.PluginCommand
        assertEquals("extension", command.command.id)
        assertEquals("one two", command.args)
        assertTrue(registry.resolve("/usage") is SlashCommandRegistry.ResolvedCommand.Action)
    }

    @Test
    fun commands_pluginCommandsUpdateAutomaticallyWhenAdded() = runBlocking {
        val pluginCommands = MutableStateFlow(emptyList<HostPluginRuntime.PluginCommand>())
        every { hostPlugins.commands } returns pluginCommands
        val registry = registry(usage)
        prepare(registry, emptyList())

        pluginCommands.value = listOf(HostPluginRuntime.PluginCommand("fixture", "new", "new", "New command"))

        withTimeout(2_000) { registry.commands.first { commands -> commands.any { it.name == "new" } } }
        assertEquals(SlashCommandKind.PLUGIN, registry.commands.value.single { it.name == "new" }.kind)
    }

    @Test
    fun commands_pluginCommandsDisappearAutomaticallyWhenRemoved() = runBlocking {
        val plugin = HostPluginRuntime.PluginCommand("fixture", "old", "old", "Old command")
        val pluginCommands = MutableStateFlow(listOf(plugin))
        every { hostPlugins.commands } returns pluginCommands
        val registry = registry(usage)
        prepare(registry, emptyList())
        assertTrue(registry.commands.value.any { it.name == "old" })

        pluginCommands.value = emptyList()

        withTimeout(2_000) {
            registry.commands.first { commands -> commands.none { it.name == "old" } }
        }
        Unit
    }

    @Test
    fun commands_builtinsFirstThenSkills() {
        val registry = registry(usage, compress, init)
        prepare(registry, listOf(skill("pdf-report", "生成 PDF 报告"), skill("aaa", "最前")))

        // 内置命令一组（组内字母序）在前，技能一组（组内字母序）在后，两组不交叉。
        assertEquals(
            listOf("compress", "init", "usage", "aaa", "pdf-report"),
            registry.commands.value.map { it.name }
        )
    }

    @Test
    fun refreshCannotBeOverwrittenByPluginCollectorBuiltFromOlderSkillSnapshot() = runBlocking {
        val pluginCommands = MutableStateFlow(emptyList<HostPluginRuntime.PluginCommand>())
        every { hostPlugins.commands } returns pluginCommands
        val registry = registry(usage)
        var skillRead = 0
        val refreshRead = CountDownLatch(1)
        every { skillRepository.listCommandSkills() } answers {
            if (skillRead++ == 0) listOf(skill("initial", "Initial")) else {
                refreshRead.countDown()
                listOf(skill("refreshed", "Refreshed"))
            }
        }
        registry.refresh()

        val collectorEntered = CountDownLatch(1)
        val releaseCollector = CountDownLatch(1)
        val blockNextIteration = AtomicBoolean(true)
        pluginCommands.value = object : List<HostPluginRuntime.PluginCommand> by listOf(
            HostPluginRuntime.PluginCommand("fixture", "late", "late", "Late plugin command")
        ) {
            override fun iterator(): Iterator<HostPluginRuntime.PluginCommand> {
                if (blockNextIteration.compareAndSet(true, false)) {
                    collectorEntered.countDown()
                    check(releaseCollector.await(5, TimeUnit.SECONDS))
                }
                return listOf(HostPluginRuntime.PluginCommand("fixture", "late", "late", "Late plugin command")).iterator()
            }
        }
        assertTrue(collectorEntered.await(5, TimeUnit.SECONDS))

        val refreshStarted = CountDownLatch(1)
        val refresh = async(Dispatchers.Default) {
            refreshStarted.countDown()
            registry.refresh()
        }
        assertTrue(refreshStarted.await(5, TimeUnit.SECONDS))
        val refreshedBeforeRelease = try {
            refreshRead.await(200, TimeUnit.MILLISECONDS)
        } finally {
            if (refreshRead.count == 0L) refresh.await()
            releaseCollector.countDown()
        }
        assertFalse(refreshedBeforeRelease)
        assertTrue(refreshRead.await(5, TimeUnit.SECONDS))
        refresh.await()

        assertTrue(registry.commands.value.any { it.name == "refreshed" })
        assertTrue(registry.commands.value.any { it.name == "late" })
    }

    @Test
    fun commands_builtinWinsOverSameNameSkill() {
        val registry = registry(usage)
        prepare(registry, listOf(skill("usage", "同名技能")))

        val matched = registry.commands.value.filter { it.name == "usage" }
        assertEquals(1, matched.size)
        assertEquals(SlashCommandKind.ACTION, matched.single().kind)
    }

    @Test
    fun commands_marksKindsAndArgs() {
        val registry = registry(usage)
        prepare(registry, listOf(skill("pdf-report", "生成 PDF")))

        val builtin = registry.commands.value.first { it.name == "usage" }
        assertEquals(SlashCommandKind.ACTION, builtin.kind)
        assertEquals(false, builtin.acceptsArgs)

        val skillCmd = registry.commands.value.first { it.name == "pdf-report" }
        assertEquals(SlashCommandKind.SKILL, skillCmd.kind)
        assertTrue(skillCmd.acceptsArgs)
    }

    // ---- 解析 ----

    @Test
    fun resolve_builtinExact() {
        val registry = registry(usage)
        prepare(registry, emptyList())

        val resolved = registry.resolve("/usage")
        assertTrue(resolved is SlashCommandRegistry.ResolvedCommand.Action)
        assertEquals("usage", resolved!!.name)
        assertEquals("", resolved.args)
    }

    @Test
    fun resolve_builtinWithArgsRejectedWhenArgsNotAccepted() {
        val registry = registry(usage)
        prepare(registry, emptyList())

        assertNull(registry.resolve("/usage now"))
    }

    @Test
    fun resolve_argAcceptingBuiltinKeepsArgs() {
        val registry = registry(action("echo", R.string.slash_command_usage_desc, takesArgs = true))
        prepare(registry, emptyList())

        val resolved = registry.resolve("/echo  hello world ")
        assertTrue(resolved is SlashCommandRegistry.ResolvedCommand.Action)
        assertEquals("hello world", resolved!!.args)
    }

    @Test
    fun resolve_keywordSkill_matchesCurrentInputWithoutHidingMenuEntry() {
        val registry = registry()
        prepare(registry, listOf(skill("review", "review").copy(keywordEnabled = true, keywords = listOf("Kotlin"))))
        assertEquals(listOf("review"), registry.commands.value.map { it.name })
        assertNull(registry.resolve("/review poetry"))
        assertTrue(registry.resolve("/review Kotlin") is SlashCommandRegistry.ResolvedCommand.SkillCommand)
    }

    @Test
    fun resolve_skillCaseInsensitiveWithArgs() {
        val registry = registry()
        prepare(registry, listOf(skill("pdf-report", "生成 PDF", instructions = "make \$ARGUMENTS")))

        val resolved = registry.resolve("/PDF-Report a4")
        assertTrue(resolved is SlashCommandRegistry.ResolvedCommand.SkillCommand)
        assertEquals("pdf-report", resolved!!.name)
        assertEquals("a4", resolved.args)
    }

    @Test
    fun resolve_unknownOrNonSlash_returnsNull() {
        val registry = registry(usage)
        prepare(registry, listOf(skill("pdf-report", "生成 PDF")))

        assertNull(registry.resolve("/nope"))
        assertNull(registry.resolve("hello"))
        assertNull(registry.resolve("/"))
    }

    // ---- 技能提示词 ----

    @Test
    fun buildSkillPrompt_replacesPlaceholder() {
        val s = skill("x", "d", instructions = "run with \$ARGUMENTS now")
        assertEquals("run with a4 now", SlashCommandRegistry.buildSkillPrompt(s, "a4"))
    }

    @Test
    fun buildSkillPrompt_appendsArgsWhenNoPlaceholder() {
        val s = skill("x", "d", instructions = "do it")
        assertEquals("do it\n\n用户附加输入：a4", SlashCommandRegistry.buildSkillPrompt(s, "a4"))
    }

    @Test
    fun buildSkillPrompt_noArgsKeepsBody() {
        val s = skill("x", "d", instructions = "do it")
        assertEquals("do it", SlashCommandRegistry.buildSkillPrompt(s, ""))
    }
}
