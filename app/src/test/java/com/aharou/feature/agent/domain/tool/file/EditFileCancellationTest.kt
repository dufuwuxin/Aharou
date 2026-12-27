package com.aharou.feature.agent.domain.tool.file

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.inbox.SharedInboxEvents
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.subagent.SubAgentWriteLease
import com.aharou.feature.agent.domain.tool.FileVersionRegistry
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.WorkspaceFileLock
import com.aharou.feature.agent.domain.tool.editor.EditFileTool
import com.aharou.feature.workspace.domain.FileAccessProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class EditFileCancellationTest {
    private val path = "/workspace/file.txt"
    private val access = mockk<FileAccessProvider>()
    private val versions = FileVersionRegistry()
    private val tool = EditFileTool(
        access,
        WorkspaceFileLock(),
        versions,
        SharedInboxEvents(),
        SubAgentWriteLease()
    )
    private val context = AgentContext(null, null, "/workspace", null, sessionId = "edit-cancellation")
    // Extra state prevents coroutine stack-trace recovery from copying this exception.
    private val cancelled = object : CancellationException("edit cancelled") {
        val identity = Any()
    }
    private var diskContent = "before\n"
    private val args = mapOf(
        "path" to JsonPrimitive(path),
        "edits" to JsonArray(listOf(JsonObject(mapOf(
            "old_string" to JsonPrimitive("before"),
            "new_string" to JsonPrimitive("after")
        ))))
    )

    @Before
    fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.d(any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
        every { FileLogger.v(any(), any()) } returns Unit
        every { FileLogger.e(any(), any(), any()) } returns Unit
        every { access.forWorkspace(any()) } returns access
        every { access.toDisplayPath(any()) } answers { firstArg() }
        every { access.exists(path) } returns true
        every { access.fileSize(path) } answers { diskContent.toByteArray().size.toLong() }
        every { access.readFile(path) } answers { diskContent }
        every { access.writeFile(path, any(), any(), any()) } answers { diskContent = secondArg() }
        every { access.fingerprint(path) } returns "sha256:test"
    }

    @After
    fun tearDown() {
        unmockkObject(FileLogger)
    }

    @Test
    fun readCancellationPropagatesWithoutWriting() = runBlocking {
        every { access.readFile(path) } throws cancelled
        var propagated: CancellationException? = null
        var returned: ToolResult? = null

        try {
            returned = tool.executeWithContext(args, context)
        } catch (failure: CancellationException) {
            propagated = failure
        }

        verify(exactly = 1) { access.readFile(path) }
        verify(exactly = 0) { access.writeFile(any(), any(), any(), any()) }
        assertEquals("before\n", diskContent)
        assertTrue("Cancellation must propagate, not return $returned", propagated is CancellationException)
    }

    @Test
    fun writeCancellationPropagatesWithoutCommitting() = runBlocking {
        every { access.writeFile(path, any(), any(), any()) } throws cancelled
        var propagated: CancellationException? = null
        var returned: ToolResult? = null

        try {
            returned = tool.executeWithContext(args, context)
        } catch (failure: CancellationException) {
            propagated = failure
        }

        verify(exactly = 1) { access.readFile(path) }
        verify(exactly = 1) { access.writeFile(path, "after\n", true, Charsets.UTF_8) }
        assertEquals("before\n", diskContent)
        assertTrue("Cancellation must propagate, not return $returned", propagated is CancellationException)
    }

    @Test
    fun fingerprintFailureStillAllowsEdit() = runBlocking {
        versions.record(context.sessionId, path, "sha256:expected")
        every { access.fingerprint(path) } throws IllegalStateException("fingerprint unavailable")

        val result = tool.executeWithContext(args, context)

        assertTrue("Fingerprint failure must not block editing: $result", result is ToolResult.Success)
        assertEquals("after\n", diskContent)
        verify(exactly = 1) { access.writeFile(path, "after\n", true, Charsets.UTF_8) }
    }

    @Test
    fun fingerprintCancellationPropagatesBeforeReadingOrWriting() = runBlocking {
        versions.record(context.sessionId, path, "sha256:expected")
        every { access.fingerprint(path) } throws cancelled
        var propagated: CancellationException? = null
        var returned: ToolResult? = null

        try {
            returned = tool.executeWithContext(args, context)
        } catch (failure: CancellationException) {
            propagated = failure
        }

        verify(atLeast = 1) { access.fingerprint(path) }
        verify(exactly = 0) { access.readFile(any()) }
        verify(exactly = 0) { access.writeFile(any(), any(), any(), any()) }
        assertEquals("before\n", diskContent)
        assertTrue("Cancellation must propagate, not return $returned", propagated is CancellationException)
    }
}
