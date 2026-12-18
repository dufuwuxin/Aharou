package com.aharou.feature.browser

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SandboxPathResolverTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun mapsLegacyMemoryAndSessionWorkspacePathsUnderTheirBases() {
        val filesDir = temporaryFolder.newFolder("files")
        val context = context(filesDir)

        val memory = SandboxPathResolver.resolveHostPath("/var/aharou/memory/foo", context)
        val workspace = SandboxPathResolver.resolveSessionHostPath(
            "session-1",
            "/root/workspace/foo",
            context
        )

        assertEquals(File(filesDir, "aharou-global/memory/foo").canonicalPath, memory?.canonicalPath)
        assertEquals(
            File(filesDir, "aharou-sessions/session-1/workspace/foo").canonicalPath,
            workspace?.canonicalPath
        )
    }

    @Test
    fun rejectsUnmappedAbsolutePathsAndDotDotEscapes() {
        val context = context(temporaryFolder.newFolder("files"))

        assertNull(SandboxPathResolver.resolveHostPath("/etc/passwd", context))
        assertNull(SandboxPathResolver.resolveHostPath("/root/../../../outside", context))
        assertNull(
            SandboxPathResolver.resolveSessionHostPath(
                "session-1",
                "/root/workspace/../outside",
                context
            )
        )
    }

    @Test
    fun rejectsSymlinksThatEscapeMappedRoot() {
        val filesDir = temporaryFolder.newFolder("files")
        val memoryRoot = File(filesDir, "aharou-global/memory")
        assertTrue(memoryRoot.mkdirs() || memoryRoot.isDirectory)
        val outside = temporaryFolder.newFolder("outside")
        Files.createSymbolicLink(File(memoryRoot, "escape").toPath(), outside.toPath())

        assertNull(
            SandboxPathResolver.resolveHostPath(
                "/var/aharou/memory/escape/secret",
                context(filesDir)
            )
        )
    }

    @Test
    fun rejectsMappedRootSymlinkToOutsideDirectory() {
        val filesDir = temporaryFolder.newFolder("files")
        val globalRoot = File(filesDir, "aharou-global")
        assertTrue(globalRoot.mkdirs() || globalRoot.isDirectory)
        val outside = temporaryFolder.newFolder("outside")
        Files.createSymbolicLink(File(globalRoot, "memory").toPath(), outside.toPath())

        assertNull(
            SandboxPathResolver.resolveHostPath(
                "/var/aharou/memory/foo",
                context(filesDir)
            )
        )
    }

    @Test
    fun rejectsDangerousSessionIdsAndUnknownPaths() {
        val context = context(temporaryFolder.newFolder("files"))

        listOf("", ".", "..", "../outside", "/tmp/outside", "nested/../outside", "..\\outside")
            .forEach { sessionId ->
                assertNull(
                    SandboxPathResolver.resolveSessionHostPath(
                        sessionId,
                        "/root/workspace/foo",
                        context
                    )
                )
            }

        assertNull(SandboxPathResolver.resolveHostPath("/var/aharou/not-mapped/foo", context))
    }

    private fun context(filesDir: File): Context {
        val context = mockk<Context>()
        every { context.filesDir } returns filesDir
        return context
    }
}
