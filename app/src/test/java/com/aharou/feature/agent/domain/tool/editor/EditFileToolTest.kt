package com.aharou.feature.agent.domain.tool.editor

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.inbox.SharedInboxEvents
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.subagent.SubAgentWriteLease
import com.aharou.feature.agent.domain.tool.FileVersionRegistry
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.WorkspaceFileLock
import com.aharou.feature.workspace.domain.FileAccessProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class EditFileToolTest {
    private val path = "/workspace/file.txt"
    private val fileAccess = mockk<FileAccessProvider>()
    private val tool = EditFileTool(
        fileAccess,
        WorkspaceFileLock(),
        FileVersionRegistry(),
        SharedInboxEvents(),
        SubAgentWriteLease()
    )
    private val context = AgentContext(null, null, "/workspace", null, sessionId = "test")
    private lateinit var diskContent: String

    @Before
    fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.d(any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
        every { FileLogger.v(any(), any()) } returns Unit
        every { FileLogger.e(any(), any(), any()) } returns Unit
        every { fileAccess.forWorkspace(any()) } returns fileAccess
        every { fileAccess.toDisplayPath(any()) } answers { firstArg() }
        every { fileAccess.exists(path) } returns true
        every { fileAccess.fileSize(path) } answers { diskContent.toByteArray().size.toLong() }
        every { fileAccess.readFile(path) } answers { diskContent }
        every { fileAccess.writeFile(path, any(), any(), any()) } answers { diskContent = secondArg() }
    }

    @After
    fun tearDown() {
        unmockkObject(FileLogger)
    }

    @Test
    fun multipleMultilineMatchesReportDistinctOneBasedStartLines() = runBlocking {
        diskContent = "before\nalpha\nbeta\nmiddle\nalpha\nbeta\n"
        val result = execute("alpha\nbeta", "changed") as ToolResult.Error
        assertEquals("MULTIPLE_MATCHES", result.code)
        assertTrue(result.message.contains("匹配起始行（1 起）: 2, 5"))
        assertTrue(result.message.contains("整批编辑未写盘"))
        assertTrue(result.message.contains("不要用 replace_all"))
        verify(exactly = 0) { fileAccess.writeFile(any(), any(), any(), any()) }
    }

    @Test
    fun laterAmbiguityReportsProposedLinesAfterEarlierLineInsertion() = runBlocking {
        diskContent = "before\nneedle\nneedle"
        val result = execute(listOf("before" to "before\nadded", "needle" to "changed")) as ToolResult.Error
        assertEquals("MULTIPLE_MATCHES", result.code)
        assertTrue(result.message.contains("前序内存编辑后的拟议起始行（不是磁盘行号）（1 起）: 3, 4"))
        assertEquals("before\nneedle\nneedle", diskContent)
        verify(exactly = 0) { fileAccess.writeFile(any(), any(), any(), any()) }
    }

    @Test
    fun multipleMatchesReportAtMostFiveLinesAndMarkOmissions() = runBlocking {
        diskContent = "needle\n".repeat(7)
        val result = execute("needle", "changed") as ToolResult.Error
        assertEquals("MULTIPLE_MATCHES", result.code)
        assertTrue(result.message.contains("匹配起始行（1 起）: 1, 2, 3, 4, 5；另有匹配起始行省略"))
        verify(exactly = 0) { fileAccess.writeFile(any(), any(), any(), any()) }
    }

    @Test
    fun multipleMatchesOnOneLineReportTheLineOnlyOnce() = runBlocking {
        diskContent = "needle needle"
        val result = execute("needle", "changed") as ToolResult.Error
        assertEquals("MULTIPLE_MATCHES", result.code)
        assertTrue(result.message.contains("匹配起始行（1 起）: 1。"))
        assertTrue(!result.message.contains("另有匹配起始行省略"))
        verify(exactly = 0) { fileAccess.writeFile(any(), any(), any(), any()) }
    }

    @Test
    fun multipleMatchesInCrLfContentReportLinesByLfBoundaries() = runBlocking {
        diskContent = "needle\r\nneedle"
        val result = execute("needle", "changed") as ToolResult.Error
        assertEquals("MULTIPLE_MATCHES", result.code)
        assertTrue(result.message.contains("匹配起始行（1 起）: 1, 2。"))
    }

    @Test
    fun laterFailureAfterAnInMemoryEditNeverWritesTheBatch() = runBlocking {
        diskContent = "before\noriginal\n"
        val result = execute(listOf("before" to "changed", "missing" to "other")) as ToolResult.Error
        assertEquals("NO_MATCH", result.code)
        assertTrue(result.message.contains("整批编辑未写盘"))
        assertTrue(result.message.contains("前序编辑仅发生于内存中"))
        assertEquals("before\noriginal\n", diskContent)
        verify(exactly = 0) { fileAccess.writeFile(any(), any(), any(), any()) }
    }

    @Test
    fun fuzzyMatchNormalizesWhitespaceAndSmartQuotesOnlyInsideMatchedRegion() = runBlocking {
        diskContent = "val text = ‘value’   " + '\n' + "keep  " + '\n'
        val result = execute("val text = 'value'", "val text = 'changed'", "fuzzy")
        assertTrue(result is ToolResult.Success)
        assertEquals("val text = 'changed'   " + '\n' + "keep  " + '\n', diskContent)
    }

    @Test
    fun strictModeDoesNotUseFuzzyNormalization() = runBlocking {
        diskContent = "val text = ‘value’   "
        val result = execute("val text = 'value'", "val text = 'changed'", "strict") as ToolResult.Error
        assertEquals("NO_MATCH", result.code)
        assertEquals("val text = ‘value’   ", diskContent)
        verify(exactly = 0) { fileAccess.writeFile(any(), any(), any(), any()) }
    }

    @Test
    fun fuzzyModeRejectsAmbiguousNormalizedMatchesWithoutWriting() = runBlocking {
        diskContent = "val text = ‘value’" + '\n' + "val text = 'value'"
        val result = execute("val text = 'value'", "val text = 'changed'", "fuzzy") as ToolResult.Error
        assertEquals("MULTIPLE_MATCHES", result.code)
        assertTrue(result.message.contains("fuzzy 策略"))
        verify(exactly = 0) { fileAccess.writeFile(any(), any(), any(), any()) }
    }
    @Test
    fun fuzzyModeRejectsOverlappingCandidatesEvenWhenReplaceAllRequested() = runBlocking {
        diskContent = "aaaa"
        val args = mapOf(
            "path" to JsonPrimitive(path),
            "edits" to JsonArray(listOf(JsonObject(mapOf(
                "old_string" to JsonPrimitive("aa"),
                "new_string" to JsonPrimitive("b"),
                "replace_all" to JsonPrimitive(true),
                "match_strategy" to JsonPrimitive("fuzzy")
            ))))
        )
        val result = tool.executeWithContext(args, context) as ToolResult.Error
        assertEquals("OVERLAPPING_MATCHES", result.code)
        assertEquals("aaaa", diskContent)
        verify(exactly = 0) { fileAccess.writeFile(any(), any(), any(), any()) }
    }

    @Test
    fun unknownMatchStrategyDoesNotSilentlySkipOrWriteAnEdit() = runBlocking {
        diskContent = "before"
        val args = mapOf("path" to JsonPrimitive(path), "edits" to JsonArray(listOf(JsonObject(mapOf(
            "old_string" to JsonPrimitive("before"),
            "new_string" to JsonPrimitive("after"),
            "match_strategy" to JsonPrimitive("approximate")
        )))))
        val result = tool.executeWithContext(args, context) as ToolResult.Error
        assertEquals("MISSING_EDITS", result.code)
        assertEquals("before", diskContent)
        verify(exactly = 0) { fileAccess.writeFile(any(), any(), any(), any()) }
    }

    @Test
    fun exactMatchPreservesCrLfWhenWriting() = runBlocking {
        diskContent = "alpha\r\nbeta\r\n"
        val result = execute("alpha\nbeta", "gamma\ndelta")
        assertTrue(result is ToolResult.Success)
        assertEquals("gamma\r\ndelta\r\n", diskContent)
        verify(exactly = 1) { fileAccess.writeFile(path, any(), any(), any()) }
    }

    private suspend fun execute(old: String, replacement: String, strategy: String? = null): ToolResult =
        execute(listOf(old to replacement), strategy)

    private suspend fun execute(edits: List<Pair<String, String>>, strategy: String? = null): ToolResult {
        val args = mapOf(
            "path" to JsonPrimitive(path),
            "edits" to JsonArray(edits.map { (old, new) ->
                JsonObject(buildMap {
                    put("old_string", JsonPrimitive(old))
                    put("new_string", JsonPrimitive(new))
                    strategy?.let { put("match_strategy", JsonPrimitive(it)) }
                })
            })
        )
        return tool.executeWithContext(args, context)
    }
}
