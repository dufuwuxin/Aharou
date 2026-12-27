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
import kotlinx.coroutines.test.runTest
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
    fun multipleMultilineMatchesReportDistinctOneBasedStartLines() = runTest {
        diskContent = "before\nalpha\nbeta\nmiddle\nalpha\nbeta\n"
        val result = execute("alpha\nbeta", "changed") as ToolResult.Error
        assertEquals("MULTIPLE_MATCHES", result.code)
        assertTrue(result.message.contains("匹配起始行（1 起）: 2, 5"))
        assertTrue(result.message.contains("整批编辑未写盘"))
        assertTrue(result.message.contains("不要用 replace_all"))
        verify(exactly = 0) { fileAccess.writeFile(any(), any(), any(), any()) }
    }

    @Test
    fun multipleMatchesReportAtMostFiveLinesAndMarkOmissions() = runTest {
        diskContent = "needle\n".repeat(7)
        val result = execute("needle", "changed") as ToolResult.Error
        assertEquals("MULTIPLE_MATCHES", result.code)
        assertTrue(result.message.contains("匹配起始行（1 起）: 1, 2, 3, 4, 5；另有匹配起始行省略"))
        verify(exactly = 0) { fileAccess.writeFile(any(), any(), any(), any()) }
    }

    @Test
    fun multipleMatchesOnOneLineReportTheLineOnlyOnce() = runTest {
        diskContent = "needle needle"
        val result = execute("needle", "changed") as ToolResult.Error
        assertEquals("MULTIPLE_MATCHES", result.code)
        assertTrue(result.message.contains("匹配起始行（1 起）: 1。"))
        assertTrue(!result.message.contains("另有匹配起始行省略"))
        verify(exactly = 0) { fileAccess.writeFile(any(), any(), any(), any()) }
    }

    @Test
    fun multipleMatchesInCrLfContentReportLinesByLfBoundaries() = runTest {
        diskContent = "needle\r\nneedle"
        val result = execute("needle", "changed") as ToolResult.Error
        assertEquals("MULTIPLE_MATCHES", result.code)
        assertTrue(result.message.contains("匹配起始行（1 起）: 1, 2。"))
    }

    @Test
    fun laterFailureAfterAnInMemoryEditNeverWritesTheBatch() = runTest {
        diskContent = "before\noriginal\n"
        val result = execute(listOf("before" to "changed", "missing" to "other")) as ToolResult.Error
        assertEquals("NO_MATCH", result.code)
        assertTrue(result.message.contains("整批编辑未写盘"))
        assertTrue(result.message.contains("前序编辑仅发生于内存中"))
        assertEquals("before\noriginal\n", diskContent)
        verify(exactly = 0) { fileAccess.writeFile(any(), any(), any(), any()) }
    }

    @Test
    fun exactMatchPreservesCrLfWhenWriting() = runTest {
        diskContent = "alpha\r\nbeta\r\n"
        val result = execute("alpha\nbeta", "gamma\ndelta")
        assertTrue(result is ToolResult.Success)
        assertEquals("gamma\r\ndelta\r\n", diskContent)
        verify(exactly = 1) { fileAccess.writeFile(path, any(), any(), any()) }
    }

    private suspend fun execute(old: String, replacement: String): ToolResult =
        execute(listOf(old to replacement))

    private suspend fun execute(edits: List<Pair<String, String>>): ToolResult {
        val args = mapOf(
            "path" to JsonPrimitive(path),
            "edits" to JsonArray(edits.map { (old, new) ->
                JsonObject(mapOf("old_string" to JsonPrimitive(old), "new_string" to JsonPrimitive(new)))
            })
        )
        return tool.executeWithContext(args, context)
    }
}
