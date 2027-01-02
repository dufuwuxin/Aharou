package com.aharou.feature.agent.domain.context

import com.aharou.core.memory.AharouMemoryStore
import com.aharou.core.memory.MemoryUsageStore
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.memory.GlobalMemorySource
import com.aharou.feature.agent.domain.memory.MemoryCompactor
import com.aharou.feature.agent.domain.memory.Memory
import com.aharou.feature.agent.domain.memory.MemoryParser
import com.aharou.feature.agent.domain.memory.MemoryRepository
import com.aharou.feature.agent.domain.memory.MemoryScope
import com.aharou.feature.agent.domain.prompt.PromptFileResolver
import com.aharou.feature.agent.domain.workflow.AgentWorkflow
import com.aharou.feature.settings.data.repository.ExecutionModeHolder
import com.aharou.feature.workspace.domain.ProjectAharouRoot
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BuiltinContextEntriesTest {
    @get:Rule val temp = TemporaryFolder()

    private val asset: File get() = listOf(File("src/main/assets/context-library/builtin.json"),
        File("app/src/main/assets/context-library/builtin.json")).first { it.isFile }
    private val nodeAuditId = "aharou-ai-node-audit"
    private val nodeAuditTitle = "AI 节点审计流程"
    private val auditIds = setOf("aharou-public-asset-review", "aharou-asset-relations", nodeAuditId)
    private val auditTitles = setOf("Aharou 公开资产核对", "Aharou 资产关系整理", nodeAuditTitle)
    private val promptDesignIds = setOf("oh-my-pi-prompt-design", "oh-my-pi-semantic-compression")
    private val promptDesignTitles = setOf("提示词与工具描述设计", "提示词语义压缩保真检查")
    private val omiMemoryId = "oh-my-pi-memory-evidence"
    private val modePromptIds = setOf("all-mode", "switch-all")
    private val executionIds = setOf("main-execution-contract", "member-execution-contract", "execution-source-map",
        "archive-execution-supplement", "crosscheck-system-request", "steward-judge-system-request",
        "steward-judge-input-request", "mobile-operator-system-request",
        "mobile-operator-format-retry-request", "mobile-operator-input-request",
        "project-task-context-rules-request", "project-task-context-slot") + promptDesignIds + setOf(omiMemoryId) + modePromptIds
    private val auxiliaryPromptIds = listOf("crosscheck-system-request", "steward-judge-system-request",
        "steward-judge-input-request", "mobile-operator-system-request",
        "mobile-operator-format-retry-request", "mobile-operator-input-request")
    private val changedSeedOrder = listOf("archive-execution-supplement") + auxiliaryPromptIds + listOf(
        "project-task-context-rules-request", "project-task-context-slot"
    ) + auditIds + promptDesignIds + listOf(omiMemoryId)
    private val legacyRecordedIds = setOf("main-foundation", "member-foundation", "title-request",
        "main-tool-directory", "member-tool-directory")
    private fun seeds() = BuiltinContextEntries(File(temp.root, ".context-defaults-v1")) { asset.readText() }
    private fun legacyReceipt() = File(temp.root, ".context-defaults-v1").apply {
        writeText("version=1-legacy\n" + legacyRecordedIds.joinToString("\n") + "\n")
    }
    private fun memories(): MemoryRepository {
        val store = mockk<AharouMemoryStore>()
        every { store.dir } returns temp.root
        return MemoryRepository(GlobalMemorySource(store), ExecutionModeHolder(), mockk<ContainerInstaller>(),
            mockk<ProjectAharouRoot>(), mockk<MemoryUsageStore>(relaxed = true))
    }

    @Test fun manifestUsesNativeCategoriesAndFitsFullBodyBudgets() {
        val defaults = seeds().defaults()
        assertTrue(defaults.isNotEmpty())
        assertTrue(defaults.filter { it.loading == ContextLoad.FULL }.all {
            (it.category.isInjection || it.id == "project-task-context-slot" || it.worldbook.triggers.isNotEmpty()) &&
                it.content.length <= ContextLibraryPlanner.FULL_ENTRY_CHARS
        })
        assertEquals(31, defaults.count { it.requestKey != null })
        val promptDesignEntries = defaults.filter { it.id in promptDesignIds }
        assertEquals(promptDesignIds, promptDesignEntries.map { it.id }.toSet())
        assertEquals(promptDesignTitles, promptDesignEntries.map { it.title }.toSet())
        assertTrue(promptDesignEntries.all {
            it.category == ContextCategory.RULE && it.loading == ContextLoad.SEARCH &&
                it.requestKey == null && it.folder == "执行机制" && it.worldbook.priority == -1
        })
        assertTrue(
            promptDesignEntries.all {
                it.content.contains("oh-my-pi main@4df653426f40ee1eb78ef408528eb9e6a5275b9d")
            }
        )
        val omiMemory = defaults.single { it.id == omiMemoryId }
        assertEquals("记忆是线索，不是当前事实", omiMemory.title)
        assertTrue(omiMemory.category == ContextCategory.RULE && omiMemory.loading == ContextLoad.SEARCH)
        assertTrue(omiMemory.content.contains("oh-my-pi docs/memory.md"))
        assertEquals(auxiliaryPromptIds, defaults.filter { it.id in auxiliaryPromptIds }.map { it.id })
        assertEquals(changedSeedOrder, defaults.filter { it.id in changedSeedOrder }.map { it.id })
        defaults.filter { it.id in changedSeedOrder }.forEach {
            assertEquals(if (it.id == nodeAuditId) 100 else -1, it.worldbook.priority)
        }
        defaults.filter { it.id !in changedSeedOrder }.forEach { assertEquals(0, it.worldbook.priority) }
        assertTrue(
            defaults.filter {
                it.requestKey != null
            }.all { it.folder == "辅助请求" && it.loading == ContextLoad.SEARCH }
        )
        assertFalse(defaults.any { it.folder == "内置默认" || it.folder.startsWith("requests/") })
        for (category in listOf(ContextCategory.MAIN_INJECTED, ContextCategory.ROLE_INJECTED)) {
            val entries = defaults.filter { it.category == category }.map {
                ContextEntry(it.id, it.title, it.description, it.content, MemoryScope.GLOBAL,
                    ContextKind.INSTRUCTION, it.loading, ContextOrigin.MEMORY, it.id, category = it.category,
                    worldbook = it.worldbook)
            }
            assertEquals(entries.size, ContextLibraryPlanner.plan(entries, injectionCategory = category).full.size)
        }
        val mainAndRules = defaults.filter {
            it.category == ContextCategory.MAIN_INJECTED || it.category == ContextCategory.RULE
        }.map {
            ContextEntry(it.id, it.title, it.description, it.content, MemoryScope.GLOBAL,
                ContextKind.INSTRUCTION, it.loading, ContextOrigin.MEMORY, it.id,
                category = it.category, worldbook = it.worldbook)
        }
        val mainOrder = ContextLibraryPlanner.plan(mainAndRules, injectionCategory = ContextCategory.MAIN_INJECTED)
            .full.map { it.id }
        assertEquals("project-task-context-slot", mainOrder.last())
        assertTrue(mainOrder.dropLast(1).all { id -> defaults.single { it.id == id }.worldbook.priority == 0 })
    }

    @Test fun seedListEditOffRenameAndDeleteSurviveRepositoryRecreation() {
        val memory = memories()
        val first = ContextLibraryRepository(memory, seeds())
        val entry = first.list(null).first { it.category == ContextCategory.MAIN_INJECTED }
        assertTrue(entry.editable)
        assertTrue(entry.version.isNotBlank())
        assertTrue(first.save(entry.copy(content = "用户已改", loading = ContextLoad.OFF), null))
        val second = ContextLibraryRepository(memory, seeds())
        val edited = second.list(null).single { it.id == entry.id }
        assertEquals("用户已改", edited.content)
        assertEquals(ContextLoad.OFF, edited.loading)
        assertTrue(second.save(edited.copy(title = "用户重命名"), null))
        val renamed = second.list(null).single { it.title == "用户重命名" }
        assertTrue(second.delete(renamed, null))
        val third = ContextLibraryRepository(memory, seeds())
        assertFalse(third.list(null).any { it.title == entry.title || it.title == renamed.title })
        assertEquals(seeds().defaults().size - 1, third.list(null).size)
    }

    @Test fun existingNativeUserEntryAlwaysWinsAndStaleVersionCannotOverwriteIt() {
        val memory = memories()
        val plain = ContextLibraryRepository(memory)
        val title = seeds().defaults().first().title
        assertTrue(plain.create(title, "用户说明", "先存在的正文", MemoryScope.GLOBAL,
            ContextKind.INSTRUCTION, ContextLoad.OFF, null, category = ContextCategory.MAIN_INJECTED))
        val seeded = ContextLibraryRepository(memory, seeds())
        val before = seeded.list(null).single { it.title == title }
        assertEquals("先存在的正文", before.content)
        assertEquals(ContextLoad.OFF, before.loading)
        assertTrue(seeded.save(before.copy(content = "新正文"), null))
        assertFalse(seeded.save(before.copy(content = "过期覆盖"), null))
        assertEquals("新正文", seeded.list(null).single { it.title == title }.content)
    }

    @Test fun automaticMaintenanceCannotMergeOrCompressNativeInstructions() = runBlocking {
        val repository = mockk<MemoryRepository>()
        val instruction = Memory("instruction", "description", MemoryScope.GLOBAL,
            content = "instruction body".repeat(65), contextKind = ContextKind.INSTRUCTION,
            contextCategory = ContextCategory.MAIN_INJECTED)
        val request = instruction.copy(name = "request", contextCategory = ContextCategory.RULE,
            contextFolder = "requests/agent/title-generator.md")
        val ordinary = instruction.copy(name = "ordinary", content = "ordinary fact ".repeat(75),
            contextCategory = ContextCategory.LONG_TERM, contextKind = ContextKind.REFERENCE)
        val compressed = "ordinary fact ".repeat(30).trim()
        val resolver = mockk<PromptFileResolver>()
        val workflow = mockk<AgentWorkflow>()
        every { repository.listMemories(null) } returns listOf(instruction, request, ordinary)
        every { resolver.resolve("agent/memory-compress.md") } returns "Compress the memory."
        coEvery { workflow.completeOnce(any(), any(), any()) } returns compressed
        every { repository.archiveContent(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        every { repository.saveMemory(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        val compactor = MemoryCompactor(repository, resolver, mockk(), workflow, mockk(), mockk(), mockk())
        assertEquals(listOf(ordinary), compactor.compactionCandidates(null, MemoryScope.GLOBAL))
        assertEquals(1, compactor.compressOversizedIfDue(null, MemoryScope.GLOBAL))
        coVerify(exactly = 1) {
            workflow.completeOnce("Compress the memory.",
                "name: ordinary\ndescription: description\n${ordinary.content}", null)
        }
        verify(exactly = 2) { repository.listMemories(null) }
        verify(exactly = 1) {
            repository.archiveContent(ordinary.name, ordinary.description, ordinary.content, ordinary.scope,
                null, ordinary.type, ordinary.keywords, ordinary.expiresAt, ordinary.pending)
            repository.saveMemory(ordinary.name, ordinary.description, compressed, ordinary.scope,
                null, ordinary.type, ordinary.expiresAt, ordinary.pending, ordinary.keywords)
            resolver.resolve("agent/memory-compress.md")
        }
        confirmVerified(repository, resolver, workflow)
    }

    @Test fun corruptReceiptNeverReinstallsOrCrashesExistingLibrary() {
        val memory = memories()
        val library = ContextLibraryRepository(memory, seeds())
        val entry = library.list(null).first()
        assertTrue(library.delete(entry, null))
        File(temp.root, ".context-defaults-v1").writeText("corrupt")
        val existing = ContextLibraryRepository(memory, seeds()).list(null)
        assertEquals(seeds().defaults().size - 1, existing.size)
        assertFalse(existing.any { it.id == entry.id })
    }

    @Test fun firstUpgradeAdoptsRenamedAndDeletedLegacyDefaultsWithoutReceipt() {
        val memory = memories()
        val default = seeds().defaults()
        val request = default.single { it.id == "title-request" }
        val removed = default.single { it.id == "main-foundation" }
        File(temp.root, "renamed-request.md").writeText(MemoryParser.format("改名请求", "自定义", "用户正文",
            contextCategory = ContextCategory.RULE, contextLoad = ContextLoad.OFF,
            contextFolder = "requests/${request.requestKey}"))
        val injection = default.single { it.id == "member-foundation" }
        File(temp.root, "renamed-injection.md").writeText(MemoryParser.format("改名注入", "自定义", "保留正文",
            contextCategory = injection.category, contextLoad = ContextLoad.OFF, contextFolder = "内置默认"))
        val entries = ContextLibraryRepository(memory, seeds()).list(null)
        assertFalse(
            entries.any {
                it.title == request.title || it.title == injection.title || it.title == removed.title
            }
        )
        assertEquals(executionIds.size + auditIds.size + 4, entries.size)
        assertEquals(request.requestKey, entries.single { it.title == "改名请求" }.requestKey)
        assertEquals("辅助请求", entries.single { it.title == "改名请求" }.folder)
        assertEquals(ContextLoad.OFF, entries.single { it.title == "改名注入" }.loading)
        assertEquals(setOf(request.id, injection.id, removed.id, "main-tool-directory",
            "member-tool-directory") + executionIds + auditIds,
            File(temp.root, ".context-defaults-v1").readLines().drop(1).toSet())
        val bytes = File(temp.root, "renamed-request.md").readText()
        ContextLibraryRepository(memory, seeds()).list(null)
        assertEquals(bytes, File(temp.root, "renamed-request.md").readText())
    }

    @Test fun ruleOnlyLegacyUpgradeWritesReceiptWithoutReseedingAfterRecreation() {
        val memory = memories()
        val request = seeds().defaults().single { it.id == "title-request" }
        File(temp.root, "rule-only-request.md").writeText(MemoryParser.format("仅存规则", "自定义", "用户正文",
            contextCategory = ContextCategory.RULE, contextLoad = ContextLoad.OFF,
            contextFolder = "requests/${request.requestKey}"))
        val first = ContextLibraryRepository(memory, seeds()).list(null)
        val addedTitles = seeds().defaults().filter { it.id in executionIds || it.id in
            auditIds }.map { it.title }.toSet()
        assertEquals(setOf("仅存规则", "主代理工具目录", "成员工具目录") + addedTitles, first.map { it.title }.toSet())
        assertEquals(5, first.count { it.category.isInjection })
        val second = ContextLibraryRepository(memory, seeds()).list(null)
        assertEquals(first.map { it.title }, second.map { it.title })
        assertEquals(5, second.count { it.category.isInjection })
        assertEquals(legacyRecordedIds + executionIds + auditIds,
            File(temp.root, ".context-defaults-v1").readLines().drop(1).toSet())
    }

    @Test fun legacyLayoutMigrationPreservesCustomBodyOffRenameDeletionAndReceipt() {
        val memory = memories()
        val library = ContextLibraryRepository(memory, seeds())
        val initial = library.list(null)
        val request = initial.first { it.requestKey != null }
        val removed = initial.first { it.category == ContextCategory.MAIN_INJECTED }
        assertTrue(library.delete(removed, null))
        val file = File(request.sourceLabel)
        file.writeText(com.aharou.feature.agent.domain.memory.MemoryParser.format(
            com.aharou.feature.agent.domain.memory.MemoryParser.parse(file, MemoryScope.GLOBAL)!!.copy(
                name = "已改名请求", content = "用户正文\n保持", contextLoad = ContextLoad.OFF,
                contextFolder = "requests/" + request.requestKey, contextRequest = null)))
        val custom = File(temp.root, "custom.md")
        custom.writeText(com.aharou.feature.agent.domain.memory.MemoryParser.format("custom", "自定义", "custom-body",
            contextCategory = ContextCategory.RULE, contextFolder = "requests/agent/custom.md"))
        val receipt = File(temp.root, ".context-defaults-v1").readText()
        val migrated = ContextLibraryRepository(memory, seeds()).list(null)
        val edited = migrated.single { it.title == "已改名请求" }
        assertEquals(request.requestKey, edited.requestKey)
        assertEquals("辅助请求", edited.folder)
        assertEquals("用户正文\n保持", edited.content)
        assertEquals(ContextLoad.OFF, edited.loading)
        assertEquals("agent/custom.md", migrated.single { it.title == "custom" }.requestKey)
        assertFalse(migrated.any { it.title == removed.title })
        assertEquals(receipt, File(temp.root, ".context-defaults-v1").readText())
        val bytes = file.readText()
        ContextLibraryRepository(memory, seeds()).list(null)
        assertEquals(bytes, file.readText())
    }

    @Test fun requestRouteSurvivesFolderMoveRenameAndRepositoryRecreation() {
        val memory = memories()
        val library = ContextLibraryRepository(memory, seeds())
        val request = library.list(null).first { it.requestKey != null }
        assertTrue(library.save(request.copy(title = "改名", folder = "自定义/位置", content = "route-body"), null))
        assertEquals("route-body", ContextLibraryRepository(memory, seeds()).resolvePrompt(request.requestKey!!))
        val edited = library.list(null).single { it.title == "改名" }
        assertTrue(library.save(edited.copy(loading = ContextLoad.OFF), null))
        assertEquals("", library.resolvePrompt(request.requestKey))
    }

    @Test fun legacyToolDirectoryIsAddedOnceWithoutRestoringDeletedOrDisabledEntries() {
        val memory = memories()
        File(
            temp.root,
            ".context-defaults-v1"
        ).writeText("version=1-legacy\nmain-foundation\nmember-foundation\ntitle-request\n")
        val library = ContextLibraryRepository(memory, seeds())
        val first = library.list(null)
        val addedTitles = seeds().defaults().filter { it.id in executionIds || it.id in
            auditIds }.map { it.title }.toSet()
        assertEquals(setOf("主代理工具目录", "成员工具目录") + addedTitles, first.map { it.title }.toSet())
        val entry = first.single { it.title == "主代理工具目录" }
        assertTrue(library.save(entry.copy(content = "用户目录", loading = ContextLoad.OFF), null))
        val other = library.list(null).single { it.title == "成员工具目录" }
        assertTrue(library.delete(other, null))
        val next = ContextLibraryRepository(memory, seeds()).list(null)
        assertEquals(addedTitles.size + 1, next.size)
        assertEquals(addedTitles + entry.title, next.map { it.title }.toSet())
        assertEquals("用户目录", next.single { it.id == entry.id }.content)
        assertEquals(ContextLoad.OFF, next.single { it.id == entry.id }.loading)
        assertEquals("version=1-legacy", File(temp.root, ".context-defaults-v1").readLines().first())
    }

    @Test fun legacyReceiptAddsOnlyExecutionContractsWithoutRefreshingOldBodies() {
        val memory = memories()
        val plain = ContextLibraryRepository(memory)
        val defaults = seeds().defaults()
        val old = defaults.single { it.id == "main-foundation" }
        assertTrue(plain.create(old.title, "用户说明", "旧正文保留", MemoryScope.GLOBAL,
            ContextKind.INSTRUCTION, ContextLoad.OFF, null, category = old.category))
        val file = File(plain.list(null).single().sourceLabel)
        val bytes = file.readText()
        val receipt = legacyReceipt()
        val first = ContextLibraryRepository(memory, seeds()).list(null)
        val additions = defaults.filter { it.id in executionIds || it.id in auditIds }
        assertEquals(setOf(old.title) + additions.map { it.title }, first.map { it.title }.toSet())
        assertEquals(bytes, file.readText())
        assertEquals(ContextLoad.OFF, first.single { it.title == old.title }.loading)
        for (expected in additions) {
            val actual = first.single { it.title == expected.title }
            assertEquals(expected.content, actual.content)
            assertEquals(expected.category, actual.category)
            assertEquals(expected.loading, actual.loading)
            assertEquals(expected.folder, actual.folder)
            assertEquals(expected.requestKey, actual.requestKey)
        }
        val oldIds = defaults.filter { it.id !in changedSeedOrder }.map { it.id }
        assertEquals(oldIds, defaults.take(oldIds.size).map { it.id })
        assertEquals(ContextCategory.MAIN_INJECTED, additions.single { it.id == "main-execution-contract" }.category)
        assertEquals(ContextCategory.ROLE_INJECTED, additions.single { it.id == "member-execution-contract" }.category)
        assertTrue(
            additions.filter {
                it.id in setOf("main-execution-contract", "member-execution-contract")
            }.all { it.loading == ContextLoad.FULL }
        )
        assertTrue(additions.filter { it.id in setOf("execution-source-map", "archive-execution-supplement",
            "project-task-context-rules-request") + auxiliaryPromptIds }.all {
            it.category == ContextCategory.RULE && it.loading == ContextLoad.SEARCH
        })
        assertEquals(ContextCategory.MAIN_INJECTED, additions.single { it.id == "project-task-context-slot" }.category)
        assertEquals(ContextLoad.FULL, additions.single { it.id == "project-task-context-slot" }.loading)
        assertEquals("version=1-legacy", receipt.readLines().first())
        assertEquals(legacyRecordedIds + executionIds + auditIds, receipt.readLines().drop(1).toSet())
        val recorded = receipt.readText()
        assertEquals(first, ContextLibraryRepository(memory, seeds()).list(null))
        assertEquals(recorded, receipt.readText())
    }

    @Test fun mainExecutionContractRequiresTeamPlanningForMultiStageWork() {
        val contract = seeds().defaults().single { it.id == "main-execution-contract" }.content
        assertTrue(contract.contains("task(action=\"teams\")"))
        assertTrue(contract.contains("task(action=\"team_run\""))
        assertTrue(contract.contains("不得跳过团队规划"))
        assertTrue(contract.contains("简单原子任务可直接处理"))
    }

    @Test fun legacyExecutionContractsRespectUserNameOffRenameAndDeletion() {
        val memory = memories()
        val defaults = seeds().defaults()
        val main = defaults.single { it.id == "main-execution-contract" }
        val member = defaults.single { it.id == "member-execution-contract" }
        val sourceMap = defaults.single { it.id == "execution-source-map" }
        val archiveSource = defaults.single { it.id == "archive-execution-supplement" }
        val mobilePrompt = defaults.single { it.id == "mobile-operator-system-request" }
        val projectPromptTitles = defaults.filter { it.id in setOf("project-task-context-rules-request",
            "project-task-context-slot") }.map { it.title }.toSet()
        val modePromptTitles = defaults.filter { it.id in modePromptIds }.map { it.title }.toSet()
        val omiMemoryTitle = defaults.single { it.id == omiMemoryId }.title
        val plain = ContextLibraryRepository(memory)
        assertTrue(plain.create(main.title, "自定义说明", "用户已有契约", MemoryScope.GLOBAL,
            ContextKind.INSTRUCTION, ContextLoad.OFF, null, category = main.category))
        val existing = plain.list(null).single()
        val bytes = File(existing.sourceLabel).readText()
        val receipt = legacyReceipt()
        val library = ContextLibraryRepository(memory, seeds())
        val first = library.list(null)
        val auxiliaryTitles = defaults.filter { it.id in auxiliaryPromptIds }.map { it.title }.toSet()
        assertEquals(setOf(main.title, member.title, sourceMap.title, archiveSource.title) + projectPromptTitles +
            auxiliaryTitles + modePromptTitles + auditTitles + promptDesignTitles + omiMemoryTitle,
            first.map { it.title }.toSet())
        assertEquals(bytes, File(existing.sourceLabel).readText())
        assertEquals(existing, first.single { it.title == main.title })
        assertTrue(library.save(first.single { it.title == member.title }.copy(
            title = "用户改名契约", content = "用户改写正文", loading = ContextLoad.OFF), null))
        assertTrue(library.delete(first.single { it.title == sourceMap.title }, null))
        assertTrue(library.delete(first.single { it.title == mobilePrompt.title }, null))
        val recorded = receipt.readText()
        val next = ContextLibraryRepository(memory, seeds()).list(null)
        assertEquals(setOf(main.title, "用户改名契约", archiveSource.title) + projectPromptTitles + auxiliaryTitles +
            modePromptTitles + auditTitles + promptDesignTitles + omiMemoryTitle - mobilePrompt.title,
            next.map { it.title }.toSet())
        assertEquals("用户已有契约", next.single { it.title == main.title }.content)
        assertEquals("用户改写正文", next.single { it.title == "用户改名契约" }.content)
        assertEquals(ContextLoad.OFF, next.single { it.title == main.title }.loading)
        assertEquals(ContextLoad.OFF, next.single { it.title == "用户改名契约" }.loading)
        assertEquals(ContextLoad.SEARCH, next.single { it.title == archiveSource.title }.loading)
        assertEquals(legacyRecordedIds + executionIds + auditIds, receipt.readLines().drop(1).toSet())
        assertEquals(recorded, receipt.readText())
    }

    @Test fun legacyReceiptInstallsSearchOnlyAttachmentIndexWithoutRewritingPriorDefaults() {
        val memory = memories()
        val original = seeds().defaults().single { it.id == "main-foundation" }
        val plain = ContextLibraryRepository(memory)
        assertTrue(plain.create(original.title, "用户自定义摘要", "旧正文保持", MemoryScope.GLOBAL,
            ContextKind.INSTRUCTION, ContextLoad.OFF, null, category = original.category))
        val existing = plain.list(null).single()
        val bytes = File(existing.sourceLabel).readText()
        val receipt = legacyReceipt()
        val library = ContextLibraryRepository(memory, seeds())
        val first = library.list(null)
        val archiveIndex = first.single { it.title == "附件工程机制补充" }
        assertEquals(ContextCategory.RULE, archiveIndex.category)
        assertEquals(ContextLoad.SEARCH, archiveIndex.loading)
        assertTrue(library.search("附件工程机制补充", null).any { it.title == archiveIndex.title })
        assertEquals(bytes, File(existing.sourceLabel).readText())
        assertEquals("旧正文保持", first.single { it.title == original.title }.content)
        assertEquals(ContextLoad.OFF, first.single { it.title == original.title }.loading)
        assertTrue(receipt.readLines().drop(1).contains("archive-execution-supplement"))
        val receiptBytes = receipt.readText()
        assertEquals(first, ContextLibraryRepository(memory, seeds()).list(null))
        assertEquals(receiptBytes, receipt.readText())
    }

    @Test fun realManifestExecutionContractsReachOnlyTheirAudienceAndRespectOff() {
        val library = ContextLibraryRepository(memories(), seeds())
        val defaults = seeds().defaults()
        val main = defaults.single { it.id == "main-execution-contract" }
        val member = defaults.single { it.id == "member-execution-contract" }
        val sourceMap = defaults.single { it.id == "execution-source-map" }
        val context = com.aharou.feature.agent.domain.model.AgentContext(
            null,
            null,
            temp.root.path,
            null,
            sessionId = "main"
        )
        val mainText = library.withPromptSnapshot(context) {
            library.render(temp.root.path, "main", ContextOrigin.MEMORY)
        }
        assertTrue(mainText.contains(main.content))
        assertFalse(mainText.contains(member.content))
        assertFalse(mainText.contains(sourceMap.content))
        val role = mockk<com.aharou.feature.agent.domain.subagent.AgentDefinition>()
        every { role.name } returns "fixture-member"
        every { role.tags } returns emptyList()
        every { role.inject } returns emptySet()
        val roleContext = context.copy(agentDefinition = role, sessionId = "member")
        val memberText = library.withPromptSnapshot(roleContext) {
            library.render(temp.root.path, "member", ContextOrigin.MEMORY, memberName = role.name)
        }
        assertTrue(memberText.contains(member.content))
        assertFalse(memberText.contains(main.content))
        val installed = library.list(null).single { it.title == main.title }
        assertTrue(library.save(installed.copy(loading = ContextLoad.OFF), null))
        val afterOff = library.withPromptSnapshot(context) {
            library.render(temp.root.path, "main", ContextOrigin.MEMORY)
        }
        assertFalse(afterOff.contains(main.content))
        assertTrue(library.search("执行机制来源与适配", null).any { it.title == sourceMap.title })
        assertTrue(library.search("附件工程机制补充", null).any { it.title == "附件工程机制补充" })
    }

    @Test fun auxiliaryModelPromptsResolveOnlyFromSearchOnlyNativeMemory() {
        val library = ContextLibraryRepository(memories(), seeds())
        val defaults = seeds().defaults().filter { it.id in executionIds }
            .filter { it.requestKey?.startsWith("agent/crosscheck-") == true ||
                it.requestKey?.startsWith("agent/steward-judge-") == true ||
                it.requestKey?.startsWith("agent/mobile-operator-") == true }
        assertEquals(6, defaults.size)
        val system = library.render(temp.root.path, "main", ContextOrigin.MEMORY)
        defaults.forEach { entry ->
            assertEquals(ContextCategory.RULE, entry.category)
            assertEquals(ContextLoad.SEARCH, entry.loading)
            val resolved = library.resolvePrompt(entry.requestKey!!)
            assertEquals(ContextLibraryPlanner.safe(entry.content), resolved)
            assertFalse(system.contains(entry.content))
            val stored = library.list(null).single { it.title == entry.title }
            assertTrue(library.save(stored.copy(loading = ContextLoad.OFF), null))
            assertEquals("", library.resolvePrompt(entry.requestKey))
        }
    }

    @Test fun explicitPromptLookupHonorsAudienceWorldbookAndMemoryOff() {
        val library = ContextLibraryRepository(memories(), seeds())
        val request = seeds().defaults().single { it.id == "mobile-operator-system-request" }
        val entry = library.list(null).single { it.title == request.title }
        assertTrue(library.save(entry.copy(worldbook = WorldbookRules(triggers = listOf("mobile"),
            roles = listOf("mobile-member"), audiences = listOf(WorldbookAudience.ROLE))), null))
        val key = request.requestKey!!
        assertEquals("", library.resolvePromptForContext(key, null, "s", "mobile", ContextCategory.MAIN_INJECTED))
        assertEquals("", library.resolvePromptForContext(key, null, "s", "mobile", ContextCategory.ROLE_INJECTED,
            "other-member"))
        assertEquals("", library.resolvePromptForContext(key, null, "s", "other", ContextCategory.ROLE_INJECTED,
            "mobile-member"))
        assertEquals("", library.resolvePromptForContext(key, null, "s", "mobile", ContextCategory.ROLE_INJECTED,
            "mobile-member", memoryAllowed = false))
        assertEquals(ContextLibraryPlanner.safe(entry.content), library.resolvePromptForContext(key, null, "s",
            "mobile", ContextCategory.ROLE_INJECTED, "mobile-member"))
        assertEquals("", library.resolvePromptForContext(key, null, "s", "unrelated", ContextCategory.ROLE_INJECTED,
            "mobile-member"))
    }

    @Test fun finalSystemPromptExpandsNativeEntriesAndKeepsExecutionAudience() {
        val library = ContextLibraryRepository(memories(), seeds())
        val defaults = seeds().defaults()
        val main = defaults.single { it.id == "main-execution-contract" }
        val member = defaults.single { it.id == "member-execution-contract" }
        val skills = mockk<com.aharou.feature.agent.domain.skill.SkillRepository>(relaxed = true)
        val teams = mockk<com.aharou.feature.agent.domain.subagent.AgentTeamRepository>(relaxed = true)
        val rules = mockk<com.aharou.feature.agent.domain.rule.RuleRepository>(relaxed = true)
        val profiles = mockk<com.aharou.feature.agent.domain.container.ContainerProfileResolver>()
        val profile = mockk<com.aharou.feature.agent.domain.container.ContainerProfile>()
        every { profiles.forWorkspace(any()) } returns profile
        every { profile.mode } returns com.aharou.feature.settings.data.repository.ExecutionMode.LOCAL_PROOT
        val store = mockk<com.aharou.feature.agent.domain.prompt.InjectedContextStore>(relaxed = true)
        val taskContext = mockk<com.aharou.feature.agent.domain.prompt.ProjectTaskContext>()
        every { taskContext.build(any(), any()) } returns null
        val provider = com.aharou.feature.agent.domain.prompt.SystemPromptProvider(
            mockk(), skills, mockk(), mockk(), mockk(), teams, rules, mockk(), mockk(),
            profiles, mockk(), taskContext, store, library)
        val context = com.aharou.feature.agent.domain.model.AgentContext(null, null, temp.root.path, null)
        val request = provider.buildNativeRequest(context)
        val text = request.system
        assertTrue(text.contains(main.content))
        assertFalse(text.contains(member.content))
        assertTrue((text + request.transientContext).contains(temp.root.path))
        assertFalse((text + request.transientContext).contains("{{AICODE_"))
        assertFalse((text + request.transientContext).contains("README SHA-256="))
        verify(exactly = 1) { store.record(null, text) }
        val role = mockk<com.aharou.feature.agent.domain.subagent.AgentDefinition>()
        every { role.name } returns "fixture-member"
        every { role.tags } returns emptyList()
        every { role.inject } returns emptySet()
        val roleText = provider.build(context.copy(agentDefinition = role))
        assertTrue(roleText.contains(member.content))
        assertFalse(roleText.contains(main.content))
        assertFalse(roleText.contains("{{AICODE_"))
        verify(exactly = 1) { store.record(null, roleText) }
    }

    @Test fun promptDesignRulesAreSearchableButNotInjectedAfterLegacyUpgrade() {
        legacyReceipt()
        val memory = memories()
        val library = ContextLibraryRepository(memory, seeds())
        val preview = library.preview(null, promptDesignTitles.joinToString(" "), "prompt-design")
        for (title in promptDesignTitles) {
            val found = library.search(title, null).single { it.title == title }
            assertEquals(ContextCategory.RULE, found.category)
            assertEquals(ContextLoad.SEARCH, found.loading)
            assertNull(found.requestKey)
            assertEquals(found.content, memory.loadContent(title, null, MemoryScope.GLOBAL))
            assertFalse(preview.rendered.contains(title))
            assertTrue(library.delete(found, null))
            assertTrue(ContextLibraryRepository(memory, seeds()).search(title, null).none { it.title == title })
        }
    }

    @Test fun realManifestAuditEntriesUseTriggerAndSearchLoadingOnFreshInstall() {
        assertAuditLifecycle(legacy = false)
    }

    @Test fun realManifestAuditEntriesUseTriggerAndSearchLoadingAfterLegacyUpgrade() {
        assertAuditLifecycle(legacy = true)
    }

    private fun assertAuditLifecycle(legacy: Boolean) {
        val memory = memories()
        if (legacy) legacyReceipt()
        val library = ContextLibraryRepository(memory, seeds())
        val defaults = seeds().defaults().filter { it.id in auditIds }
        assertEquals(auditIds, defaults.map { it.id }.toSet())
        assertEquals(auditTitles, defaults.map { it.title }.toSet())
        val initial = library.list(null)
        for (expected in defaults) {
            val actual = initial.single { it.title == expected.title }
            assertEquals(ContextCategory.RULE, actual.category)
            assertEquals(if (expected.id == nodeAuditId) ContextLoad.FULL else ContextLoad.SEARCH, actual.loading)
            assertEquals("Aharou 资产审计", actual.folder)
            assertEquals(if (expected.id == nodeAuditId) 100 else -1, actual.worldbook.priority)
            assertNull(actual.requestKey)
            if (expected.id == nodeAuditId) {
                assertEquals(
                    listOf("节点审计", "审计节点", "AI 节点审计", "审计 AI 节点", "审计内置 AI 节点", "审计提示词"),
                    actual.worldbook.triggers
                )
                assertTrue(actual.content.contains("软件扫描、格式检查和门禁只能提供材料或发现"))
                assertTrue(actual.content.contains("声明、静态推断、实测或未验证"))
                assertTrue(actual.content.contains("阻塞、应该改、可选、做对了的四级"))
            }
            assertTrue(actual.editable)
            assertEquals(actual.id, library.search(expected.title, null).single { it.title == expected.title }.id)
            assertEquals(expected.content, memory.loadContent(expected.title, null, MemoryScope.GLOBAL))
        }
        assertAuditPreviewLifecycle(library, defaults)
        for (expected in defaults) {
            val entry = library.list(null).single { it.title == expected.title }
            val body = "user-edited-${expected.id}"
            assertTrue(library.save(entry.copy(content = body, loading = ContextLoad.OFF), null))
            assertFalse(library.save(entry.copy(content = "stale overwrite"), null))
            val recreated = ContextLibraryRepository(memory, seeds())
            val edited = recreated.list(null).single { it.title == expected.title }
            assertEquals(body, edited.content)
            assertEquals(ContextLoad.OFF, edited.loading)
            val renamedTitle = "user-renamed-${expected.id}"
            assertTrue(recreated.save(edited.copy(title = renamedTitle), null))
            val afterRename = ContextLibraryRepository(memory, seeds())
            val renamed = afterRename.list(null).single { it.title == renamedTitle }
            assertEquals(body, renamed.content)
            assertEquals(ContextLoad.OFF, renamed.loading)
            assertFalse(afterRename.list(null).any { it.title == expected.title })
            assertTrue(afterRename.delete(renamed, null))
        }
        val receipt = File(temp.root, ".context-defaults-v1").readText()
        assertTrue(File(temp.root, ".context-defaults-v1").readLines().drop(1).containsAll(auditIds))
        repeat(3) {
            val recreated = ContextLibraryRepository(memory, seeds())
            val entries = recreated.list(null)
            for (expected in defaults) {
                assertFalse(entries.any { it.title == expected.title || it.title == "user-renamed-${expected.id}" })
                assertTrue(recreated.search(expected.title, null).none { it.title == expected.title })
                assertNull(memory.loadContent(expected.title, null, MemoryScope.GLOBAL))
                assertNull(memory.loadContent("user-renamed-${expected.id}", null, MemoryScope.GLOBAL))
            }
            assertEquals(receipt, File(temp.root, ".context-defaults-v1").readText())
        }
    }

    private fun assertAuditPreviewLifecycle(
        library: ContextLibraryRepository,
        defaults: List<BuiltinContextEntries.Default>,
    ) {
        for (role in listOf<String?>(null, "fixture-member")) {
            val preview = library.preview(null, "审计内置 AI 节点", "audit", roleName = role)
            for (expected in defaults) {
                if (expected.id == nodeAuditId) {
                    val omittedAuditEntries = preview.omitted
                        .filter { it.first.title == nodeAuditTitle }
                        .map { it.second }
                    val fullTitles = preview.full.map { it.title }
                    assertTrue(
                        "audit omitted=$omittedAuditEntries; full=$fullTitles; rendered=${preview.rendered.length}",
                        preview.full.any { it.title == nodeAuditTitle })
                    assertTrue(preview.rendered.contains(expected.content))
                } else {
                    assertFalse(preview.full.any { it.title == expected.title })
                    assertFalse(preview.indexed.any { it.title == expected.title })
                    assertFalse(preview.rendered.contains(expected.content))
                    assertTrue(preview.omitted.any { it.first.title == expected.title &&
                        it.second == "search only: explicit retrieval required" })
                }
            }
            val routine = library.preview(null, "普通 Kotlin 开发问题", "routine", roleName = role)
            assertFalse(routine.full.any { it.id == nodeAuditId })
            assertFalse(routine.rendered.contains(defaults.single { it.id == nodeAuditId }.content))
        }
    }

    @Test fun realManifestAuditEntriesUpgradeCompleteReceiptAndDirectDeletionSurvivesNewRepositories() {
        val defaults = seeds().defaults()
        val oldIds = defaults.filter { it.id !in auditIds }.map { it.id }
        assertEquals(46, oldIds.size)
        val receipt = File(temp.root, ".context-defaults-v1")
        receipt.writeText("version=1\n" + oldIds.joinToString("\n") + "\n")
        val library = ContextLibraryRepository(memories(), seeds())
        val additions = library.list(null)
        assertEquals(auditTitles, additions.map { it.title }.toSet())
        assertTrue(additions.all { it.category == ContextCategory.RULE })
        assertTrue(
            "audit additions=${additions.map { it.title to it.loading }}",
            additions.filter {
                it.title != nodeAuditTitle
            }.all { it.loading == ContextLoad.SEARCH }
        )
        assertEquals(ContextLoad.FULL, additions.single { it.title == nodeAuditTitle }.loading)
        assertEquals(100, additions.single { it.title == nodeAuditTitle }.worldbook.priority)
        assertEquals(oldIds.toSet() + auditIds, receipt.readLines().drop(1).toSet())
        for (entry in additions) assertTrue(library.delete(entry, null))
        val recorded = receipt.readText()
        repeat(3) {
            val memory = memories()
            val recreated = ContextLibraryRepository(memory, seeds())
            assertTrue(recreated.list(null).isEmpty())
            for (title in auditTitles) {
                assertTrue(recreated.search(title, null).isEmpty())
                assertNull(memory.loadContent(title, null, MemoryScope.GLOBAL))
            }
            assertEquals(recorded, receipt.readText())
        }
    }

    @Test fun realManifestAuditEntriesPreserveExistingOffBodiesOnFreshInstall() {
        assertAuditUserEntriesWin(legacy = false)
    }

    @Test fun realManifestAuditEntriesPreserveExistingOffBodiesAfterLegacyUpgrade() {
        assertAuditUserEntriesWin(legacy = true)
    }

    private fun assertAuditUserEntriesWin(legacy: Boolean) {
        val memory = memories()
        val plain = ContextLibraryRepository(memory)
        for (title in auditTitles) {
            assertTrue(plain.create(title, "user description", "user body: $title", MemoryScope.GLOBAL,
                ContextKind.INSTRUCTION, ContextLoad.OFF, null, category = ContextCategory.RULE,
                folder = "user-folder"))
        }
        val existing = plain.list(null)
        val bytes = existing.associate { it.sourceLabel to File(it.sourceLabel).readText() }
        if (legacy) legacyReceipt()
        repeat(2) {
            val recreated = ContextLibraryRepository(memory, seeds())
            for (entry in existing) {
                assertEquals(entry, recreated.list(null).single { it.title == entry.title })
                assertEquals(bytes.getValue(entry.sourceLabel), File(entry.sourceLabel).readText())
            }
        }
        val library = ContextLibraryRepository(memory, seeds())
        for (entry in existing) {
            assertTrue(library.save(entry.copy(content = "updated: ${entry.title}"), null))
            assertFalse(library.save(entry.copy(content = "stale overwrite"), null))
            val current = ContextLibraryRepository(memory, seeds()).list(null).single { it.title == entry.title }
            assertEquals("updated: ${entry.title}", current.content)
            assertEquals(ContextLoad.OFF, current.loading)
            assertEquals("user-folder", current.folder)
        }
    }

    @Test fun corruptLegacyReceiptPreservesLibraryAndDoesNotInstallExecutionContracts() {
        val memory = memories()
        val plain = ContextLibraryRepository(memory)
        assertTrue(plain.create("用户规则", "说明", "保留正文", MemoryScope.GLOBAL,
            ContextKind.INSTRUCTION, ContextLoad.OFF, null, category = ContextCategory.RULE))
        val existing = plain.list(null).single()
        val bytes = File(existing.sourceLabel).readText()
        val receipt = File(temp.root, ".context-defaults-v1")
        for (corrupt in listOf("corrupt", "version=1-legacy\nunknown-default\n")) {
            receipt.writeText(corrupt)
            assertEquals(listOf(existing), ContextLibraryRepository(memory, seeds()).list(null))
            assertEquals(bytes, File(existing.sourceLabel).readText())
            assertEquals(corrupt, receipt.readText())
        }
    }

    @Test fun upgradePendingDoesNotCreateNewNativeDefaultsOrReceipt() {
        val memory = mockk<MemoryRepository>()
        val receipt = File(temp.root, ".context-defaults-v1")
        val seeds = BuiltinContextEntries(receipt,
            { com.aharou.feature.agent.domain.container.BuiltinAssetUpgradeCoordinator.Choice.PENDING }
        ) { asset.readText() }
        seeds.ensureSeeded(memory)
        verify { memory wasNot io.mockk.Called }
        assertFalse(receipt.exists())
    }

    @Test fun refusedUpgradeRecordsNewIdsWithoutChangingEditedOffOrDeletedNativeEntries() {
        val memory = memories()
        val library = ContextLibraryRepository(memory, seeds())
        val entries = library.list(null)
        val kept = entries.first()
        assertTrue(library.save(kept.copy(content = "user edited", loading = ContextLoad.OFF), null))
        val deleted = entries.last()
        memory.deleteMemory(deleted.title, MemoryScope.GLOBAL, null)
        val before = ContextLibraryRepository(memory).list(null)
        val bytes = before.associate { it.sourceLabel to File(it.sourceLabel).readBytes().toList() }
        val receipt = File(temp.root, ".context-defaults-v1")
        val keptDefaultId = seeds().defaults().single { it.title == kept.title }.id
        receipt.writeText("version=1\n$keptDefaultId\n")
        val retained = BuiltinContextEntries(receipt,
            { com.aharou.feature.agent.domain.container.BuiltinAssetUpgradeCoordinator.Choice.KEEP }
        ) { asset.readText() }
        retained.ensureSeeded(memory)
        assertEquals(before, ContextLibraryRepository(memory).list(null))
        bytes.forEach { (path, content) -> assertEquals(content, File(path).readBytes().toList()) }
        assertTrue(receipt.readLines().containsAll(retained.defaults().map { it.id }))
        val later = BuiltinContextEntries(receipt,
            { com.aharou.feature.agent.domain.container.BuiltinAssetUpgradeCoordinator.Choice.APPLY }) { asset
                .readText() }
        later.ensureSeeded(memory)
        assertEquals(before, ContextLibraryRepository(memory).list(null))
    }

    @Test fun acceptedLegacyUpgradeWithoutReceiptCannotResurrectDeletedNativeDefaults() {
        val memory = mockk<MemoryRepository>()
        val receipt = File(temp.root, ".context-defaults-v1")
        val seeds = BuiltinContextEntries(receipt,
            { com.aharou.feature.agent.domain.container.BuiltinAssetUpgradeCoordinator.Choice.APPLY }) { asset
                .readText() }
        seeds.ensureSeeded(memory)
        verify { memory wasNot io.mockk.Called }
        assertTrue(receipt.readLines().containsAll(seeds.defaults().map { it.id }))
    }

}
