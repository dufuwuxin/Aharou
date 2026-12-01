package com.aharou.feature.agent.domain.tool.file

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.tool.FileVersionRegistry
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.feature.workspace.domain.FileLine
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ReadFileToolTest {
    private val path = "/workspace/long.txt"
    private val fileAccess = mockk<FileAccessProvider>(relaxed = true)
    private val tool = ReadFileTool(fileAccess, FileVersionRegistry())
    private val context = AgentContext(null, null, "/workspace", null, sessionId = "read-test")

    @Before
    fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.d(any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
        every { FileLogger.v(any(), any()) } returns Unit
        every { FileLogger.e(any(), any(), any()) } returns Unit
        every { fileAccess.forWorkspace(any()) } returns fileAccess
        every { fileAccess.exists(path) } returns true
        every { fileAccess.readLinesWithMetadata(path) } returns sequenceOf(
            FileLine("x".repeat(64 * 1024), truncated = true)
        )
    }

    @After
    fun tearDown() {
        unmockkObject(FileLogger)
    }

    @Test
    fun truncatedUnderlyingLineIsNotReportedAsACompleteFileRead() = runBlocking {
        val raw = tool.executeWithContext(mapOf("path" to JsonPrimitive(path)), context)
        assertTrue("expected a structured successful read, got $raw", raw is ToolResult.Success)
        val data = (raw as ToolResult.Success).data as JsonObject
        assertEquals("true", (data["truncated"] as JsonPrimitive).content)
        assertTrue((data["note"] as JsonPrimitive).content.contains("只返回该行前缀"))
        assertTrue((data["note"] as JsonPrimitive).content.contains("流式分段读取"))
        assertFalse((data["content"] as JsonPrimitive).content.endsWith("[该行输出过长，已截断]"))
    }

    @Test
    fun middleTruncatedLineReportsItsOwnLineNumber() = runBlocking {
        every { fileAccess.readLinesWithMetadata(path) } returns sequenceOf(
            FileLine("before"),
            FileLine("x".repeat(64 * 1024), truncated = true),
            FileLine("after")
        )
        val raw = tool.executeWithContext(mapOf("path" to JsonPrimitive(path)), context)
        assertTrue("expected a structured successful read, got $raw", raw is ToolResult.Success)
        val data = (raw as ToolResult.Success).data as JsonObject
        assertEquals("true", (data["truncated"] as JsonPrimitive).content)
        assertTrue((data["note"] as JsonPrimitive).content.startsWith("第 2 行"))
        assertTrue((data["content"] as JsonPrimitive).content.endsWith("\nafter"))
    }

    @Test
    fun completeLineDoesNotReceiveTruncationGuidance() = runBlocking {
        every { fileAccess.readLinesWithMetadata(path) } returns sequenceOf(FileLine("complete"))
        val result = tool.executeWithContext(mapOf("path" to JsonPrimitive(path)), context) as ToolResult.Success
        val data = result.data as JsonObject
        assertEquals("false", (data["truncated"] as JsonPrimitive).content)
        assertTrue(data["note"] == null)
    }
}
