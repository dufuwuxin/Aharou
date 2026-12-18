package com.aharou.feature.browser

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SandboxPathResolverDescriptorTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()
    private val descriptorStreams = mutableListOf<FileInputStream>()
    private var actualPath: String? = null
    private var rawDescriptor: FileDescriptor? = null
    private var openedParcelDescriptor: ParcelFileDescriptor? = null

    @Before
    fun mockNativeDescriptorCalls() {
        mockkStatic(Os::class)
        mockkStatic(ParcelFileDescriptor::class)
    }

    @After
    fun closeDescriptorsAndRestoreNativeCalls() {
        descriptorStreams.forEach { runCatching { it.close() } }
        unmockkStatic(ParcelFileDescriptor::class)
        unmockkStatic(Os::class)
    }

    @Test
    fun rejectsFinalSymlinkAfterResolution() {
        val (filesDir, workspace, context) = sessionWorkspace()
        val target = File(workspace, "page.html").apply { writeText("safe") }
        val resolved = requireNotNull(
            SandboxPathResolver.resolveSessionHostPath("session-1", "/root/workspace/page.html", context),
        )
        val outside = File(filesDir, "private.txt").apply { writeText("private") }
        assertTrue(target.delete())
        Files.createSymbolicLink(target.toPath(), outside.toPath())
        mockNativeOpen(OsConstants.S_IFREG)

        assertNull(SandboxPathResolver.openResolvedHostFile(resolved, context, "session-1"))
        verifySafeOpenFlags()
        verify(exactly = 0) { ParcelFileDescriptor.dup(any()) }
        verify(exactly = 0) { Os.close(any()) }
    }

    @Test
    fun rejectsParentSymlinkIntoAnotherMappedRootAfterResolution() {
        val (filesDir, workspace, context) = sessionWorkspace()
        val nested = File(workspace, "nested")
        assertTrue(nested.mkdirs())
        val target = File(nested, "page.html").apply { writeText("safe") }
        val memoryRoot = File(filesDir, "aharou-global/memory")
        assertTrue(memoryRoot.mkdirs())
        File(memoryRoot, "page.html").writeText("private")
        val resolved = requireNotNull(
            SandboxPathResolver.resolveSessionHostPath(
                "session-1",
                "/root/workspace/nested/page.html",
                context,
            ),
        )
        assertTrue(target.delete())
        assertTrue(nested.delete())
        Files.createSymbolicLink(nested.toPath(), memoryRoot.toPath())
        mockNativeOpen(OsConstants.S_IFREG)

        assertNull(SandboxPathResolver.openResolvedHostFile(resolved, context, "session-1"))
        verifySafeOpenFlags()
        verify { Os.readlink("/proc/self/fd/123") }
        verifyRawDescriptorClosed()
        verifyParcelDescriptorDuplicatedFromRaw()
        verifyParcelDescriptorClosed()
    }

    @Test
    fun rejectsNonRegularDescriptorAfterNonBlockingOpen() {
        val (_, workspace, context) = sessionWorkspace()
        val fifo = File(workspace, "pipe").apply { writeText("") }
        val resolved = requireNotNull(
            SandboxPathResolver.resolveSessionHostPath("session-1", "/root/workspace/pipe", context),
        )
        mockNativeOpen(OsConstants.S_IFIFO)

        assertNull(SandboxPathResolver.openResolvedHostFile(resolved, context, "session-1"))
        verifySafeOpenFlags()
        verifyRawDescriptorClosed()
        verify(exactly = 0) { ParcelFileDescriptor.dup(any()) }
    }

    @Test
    fun readsRegularFileFromVerifiedDescriptor() {
        val (_, workspace, context) = sessionWorkspace()
        File(workspace, "page.html").writeText("safe")
        val resolved = requireNotNull(
            SandboxPathResolver.resolveSessionHostPath("session-1", "/root/workspace/page.html", context),
        )
        mockNativeOpen(OsConstants.S_IFREG)

        val opened = requireNotNull(SandboxPathResolver.openResolvedHostFile(resolved, context, "session-1"))
        assertEquals("page.html", opened.name)
        assertEquals("safe", opened.inputStream.bufferedReader().use { it.readText() })
        verifySafeOpenFlags()
        verify { Os.readlink("/proc/self/fd/123") }
        verifyRawDescriptorClosed()
        verifyParcelDescriptorDuplicatedFromRaw()
        verifyParcelDescriptorClosed()
    }

    private fun sessionWorkspace(): Triple<File, File, Context> {
        val filesDir = temporaryFolder.newFolder("files")
        val workspace = File(filesDir, "aharou-sessions/session-1/workspace").apply { mkdirs() }
        val context = mockk<Context>()
        every { context.filesDir } returns filesDir
        return Triple(filesDir, workspace, context)
    }

    private fun mockNativeOpen(fileType: Int) {
        val stat = StructStat(0L, 0L, fileType, 0L, 0, 0, 0L, 0L, 0L, 0L, 0L, 0L, 0L)
        every { Os.open(any(), any(), any()) } answers {
            val path = firstArg<String>()
            val flags = secondArg<Int>()
            if (Files.isSymbolicLink(File(path).toPath()) && flags and OsConstants.O_NOFOLLOW != 0) {
                throw ErrnoException("open", OsConstants.ELOOP)
            }
            val raw = FileInputStream(path)
            descriptorStreams += raw
            actualPath = File(path).canonicalPath
            rawDescriptor = raw.fd
            raw.fd
        }
        every { Os.fstat(any()) } returns stat
        every { Os.close(any()) } answers {
            val descriptor = firstArg<FileDescriptor>()
            descriptorStreams.single { it.fd === descriptor }.close()
        }
        every { Os.readlink(any()) } answers { requireNotNull(actualPath) }
        every { ParcelFileDescriptor.dup(any()) } answers {
            val source = firstArg<FileDescriptor>()
            check(source === rawDescriptor && source.valid())
            val stream = FileInputStream(requireNotNull(actualPath))
            descriptorStreams += stream
            val descriptor = mockk<ParcelFileDescriptor>(relaxed = true)
            openedParcelDescriptor = descriptor
            every { descriptor.fd } returns 123
            every { descriptor.fileDescriptor } returns stream.fd
            every { descriptor.close() } answers { stream.close() }
            descriptor
        }
    }

    private fun verifyRawDescriptorClosed() {
        val raw = requireNotNull(rawDescriptor)
        verify { Os.fstat(raw) }
        verify { Os.close(raw) }
        assertTrue(!raw.valid())
    }

    private fun verifyParcelDescriptorDuplicatedFromRaw() {
        val raw = requireNotNull(rawDescriptor)
        verify { ParcelFileDescriptor.dup(raw) }
    }

    private fun verifyParcelDescriptorClosed() {
        val descriptor = requireNotNull(openedParcelDescriptor)
        verify { descriptor.close() }
        assertTrue(!descriptor.fileDescriptor.valid())
    }

    private fun verifySafeOpenFlags() {
        verify {
            Os.open(
                any(),
                match { flags ->
                    flags == (OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW)
                },
                0,
            )
        }
    }
}
