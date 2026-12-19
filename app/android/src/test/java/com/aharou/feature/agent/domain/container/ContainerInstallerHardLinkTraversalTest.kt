package com.aharou.feature.agent.domain.container

import android.content.ContextWrapper
import android.system.Os
import com.aharou.core.util.FileLogger
import com.aharou.core.util.LogLevel
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.GZIPOutputStream

class ContainerInstallerHardLinkTraversalTest {
    private val root = File(System.getProperty("java.io.tmpdir"), "hardlink-test-${System.nanoTime()}")
    private val filesDir = File(root, "files").apply { mkdirs() }
    private val cacheDir = File(root, "cache").apply { mkdirs() }
    private val context = FakeContext(filesDir, cacheDir)
    private val installer = ContainerInstaller(context, ContainerOsDetector(context))
    private var previousLogLevel = FileLogger.minLevel

    @Before
    fun silenceLogs() {
        previousLogLevel = FileLogger.minLevel
        FileLogger.setMinLevel(LogLevel.NONE)
        mockkStatic(Os::class)
        every { Os.link(any(), any()) } answers {
            Files.createLink(File(secondArg<String>()).toPath(), File(firstArg<String>()).toPath())
        }
        every { Os.symlink(any(), any()) } answers {
            Files.createSymbolicLink(File(secondArg<String>()).toPath(), File(firstArg<String>()).toPath())
        }
    }

    @After
    fun restoreLogsAndDeleteFiles() {
        unmockkStatic(Os::class)
        FileLogger.setMinLevel(previousLogLevel)
        root.deleteRecursively()
    }

    @Test
    fun rejectsHardLinkTargetsOutsideTheRootfs() {
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        val secret = File(root, "host-secret").apply { writeText("private") }
        val archive = File(root, "rootfs.tar.gz")
        TarArchiveOutputStream(GZIPOutputStream(FileOutputStream(archive))).use { tarOut ->
            val outsideAlias = TarArchiveEntry("outside-alias", TarConstants.LF_SYMLINK)
            outsideAlias.linkName = "../host-secret"
            tarOut.putArchiveEntry(outsideAlias)
            tarOut.closeArchiveEntry()

            val throughSymlink = TarArchiveEntry("stolen-via-symlink", TarConstants.LF_LINK)
            throughSymlink.linkName = "outside-alias"
            tarOut.putArchiveEntry(throughSymlink)
            tarOut.closeArchiveEntry()

            val direct = TarArchiveEntry("stolen", TarConstants.LF_LINK)
            direct.linkName = "../host-secret"
            tarOut.putArchiveEntry(direct)
            tarOut.closeArchiveEntry()
        }

        installer.extractRootfsTo(rootfs, archive.inputStream())

        assertFalse("hard link must not expose a file outside rootfs", File(rootfs, "stolen").exists())
        assertFalse(
            "hard link via external symlink must be rejected",
            File(rootfs, "stolen-via-symlink").exists()
        )
        assertEquals("private", secret.readText())
    }

    @Test
    fun rebasesSymlinkHardLinkWithinTheRootfs() {
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        val outsideSecret = File(root, "host-secret").apply { writeText("outside") }
        val archive = File(root, "rootfs-relocation.tar.gz")
        val insideSecret = "inside".toByteArray()
        TarArchiveOutputStream(GZIPOutputStream(FileOutputStream(archive))).use { tarOut ->
            val secret = TarArchiveEntry("host-secret")
            secret.size = insideSecret.size.toLong()
            tarOut.putArchiveEntry(secret)
            tarOut.write(insideSecret)
            tarOut.closeArchiveEntry()

            val directory = TarArchiveEntry("sub", TarConstants.LF_DIR)
            tarOut.putArchiveEntry(directory)
            tarOut.closeArchiveEntry()

            val alias = TarArchiveEntry("sub/alias", TarConstants.LF_SYMLINK)
            alias.linkName = "../host-secret"
            tarOut.putArchiveEntry(alias)
            tarOut.closeArchiveEntry()

            val hardLink = TarArchiveEntry("stolen", TarConstants.LF_LINK)
            hardLink.linkName = "sub/alias"
            tarOut.putArchiveEntry(hardLink)
            tarOut.closeArchiveEntry()
        }

        installer.extractRootfsTo(rootfs, archive.inputStream())

        val relocated = File(rootfs, "stolen")
        assertTrue(Files.isSymbolicLink(relocated.toPath()))
        assertEquals("host-secret", Files.readSymbolicLink(relocated.toPath()).toString())
        assertEquals("inside", relocated.readText())
        assertTrue(relocated.canonicalPath.startsWith(rootfs.canonicalPath + File.separator))
        assertEquals("outside", outsideSecret.readText())
    }

    @Test
    fun preservesSymlinkHardLinksToRootButRejectsDirectRootDirectoryLinks() {
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        val archive = File(root, "rootfs-root-links.tar.gz")
        TarArchiveOutputStream(GZIPOutputStream(FileOutputStream(archive))).use { tarOut ->
            val alias = TarArchiveEntry("root-alias", TarConstants.LF_SYMLINK)
            alias.linkName = "."
            tarOut.putArchiveEntry(alias)
            tarOut.closeArchiveEntry()

            val aliasHardLink = TarArchiveEntry("root-alias-copy", TarConstants.LF_LINK)
            aliasHardLink.linkName = "root-alias"
            tarOut.putArchiveEntry(aliasHardLink)
            tarOut.closeArchiveEntry()

            val directDirectoryLink = TarArchiveEntry("root-directory-copy", TarConstants.LF_LINK)
            directDirectoryLink.linkName = "."
            tarOut.putArchiveEntry(directDirectoryLink)
            tarOut.closeArchiveEntry()
        }

        installer.extractRootfsTo(rootfs, archive.inputStream())

        val aliasCopy = File(rootfs, "root-alias-copy")
        assertTrue(Files.isSymbolicLink(aliasCopy.toPath()))
        assertEquals(".", Files.readSymbolicLink(aliasCopy.toPath()).toString())
        assertEquals(rootfs.canonicalPath, aliasCopy.canonicalPath)
        assertFalse(
            "direct hard links to directories must remain rejected",
            File(rootfs, "root-directory-copy").exists()
        )
    }

    @Test
    fun rejectsHardLinksToSubdirectories() {
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        val archive = File(root, "rootfs-directory-link.tar.gz")
        TarArchiveOutputStream(GZIPOutputStream(FileOutputStream(archive))).use { tarOut ->
            tarOut.putArchiveEntry(TarArchiveEntry("dir/", TarConstants.LF_DIR))
            tarOut.closeArchiveEntry()
            val directoryLink = TarArchiveEntry("subdirectory-copy", TarConstants.LF_LINK)
            directoryLink.linkName = "dir/"
            tarOut.putArchiveEntry(directoryLink)
            tarOut.closeArchiveEntry()
        }

        installer.extractRootfsTo(rootfs, archive.inputStream())

        assertTrue(File(rootfs, "dir").isDirectory)
        assertFalse(File(rootfs, "subdirectory-copy").exists())
    }

    @Test
    fun failsExtractionWhenHardLinkTargetIsMissing() {
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        val archive = File(root, "rootfs-missing-link.tar.gz")
        TarArchiveOutputStream(GZIPOutputStream(FileOutputStream(archive))).use { tarOut ->
            val missingLink = TarArchiveEntry("missing-copy", TarConstants.LF_LINK)
            missingLink.linkName = "missing"
            tarOut.putArchiveEntry(missingLink)
            tarOut.closeArchiveEntry()
        }

        assertThrows(IOException::class.java) {
            installer.extractRootfsTo(rootfs, archive.inputStream())
        }
    }

    @Test
    fun copiesRegularFileWhenHardLinkCreationFails() {
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        val source = File(rootfs, "source").apply { writeText("payload") }
        val archive = File(root, "rootfs-copy-fallback.tar.gz")
        TarArchiveOutputStream(GZIPOutputStream(FileOutputStream(archive))).use { tarOut ->
            val hardLink = TarArchiveEntry("copy", TarConstants.LF_LINK)
            hardLink.linkName = "source"
            tarOut.putArchiveEntry(hardLink)
            tarOut.closeArchiveEntry()
        }
        every { Os.link(any(), any()) } throws IOException("link unavailable")

        installer.extractRootfsTo(rootfs, archive.inputStream())

        val copy = File(rootfs, "copy")
        assertEquals("payload", copy.readText())
        assertFalse(Files.isSameFile(source.toPath(), copy.toPath()))
    }

    @Test
    fun replacesExistingFileAfterHardLinkFallback() {
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        File(rootfs, "source").writeText("payload")
        val output = File(rootfs, "copy").apply { writeText("old") }
        val archive = File(root, "rootfs-copy-replace.tar.gz")
        TarArchiveOutputStream(GZIPOutputStream(FileOutputStream(archive))).use { tarOut ->
            val hardLink = TarArchiveEntry("copy", TarConstants.LF_LINK)
            hardLink.linkName = "source"
            tarOut.putArchiveEntry(hardLink)
            tarOut.closeArchiveEntry()
        }
        every { Os.link(any(), any()) } throws IOException("link unavailable")

        installer.extractRootfsTo(rootfs, archive.inputStream())

        assertEquals("payload", output.readText())
        assertNoTemporarySymlink(rootfs)
    }
    @Test
    fun failsExtractionWhenSymlinkCannotBeRebuilt() {
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        val alias = File(rootfs, "alias").toPath()
        Files.createSymbolicLink(alias, File("target").toPath())
        val blockedOutput = File(rootfs, "alias-copy").toPath()
        Files.createSymbolicLink(blockedOutput, File("missing").toPath())
        val archive = File(root, "rootfs-symlink-failure.tar.gz")
        TarArchiveOutputStream(GZIPOutputStream(FileOutputStream(archive))).use { tarOut ->
            val hardLink = TarArchiveEntry("alias-copy", TarConstants.LF_LINK)
            hardLink.linkName = "alias"
            tarOut.putArchiveEntry(hardLink)
            tarOut.closeArchiveEntry()
        }
        every { Os.symlink(any(), any()) } throws IOException("symlink unavailable")

        assertThrows(IOException::class.java) {
            installer.extractRootfsTo(rootfs, archive.inputStream())
        }
        assertEquals("missing", Files.readSymbolicLink(blockedOutput).toString())
        assertNoTemporarySymlink(rootfs)
    }

    @Test
    fun fallsBackToNonAtomicMoveForHardLinkReplacement() {
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        File(rootfs, "source").writeText("payload")
        val output = File(rootfs, "nested/copy").apply {
            parentFile.mkdirs()
            writeText("old")
        }
        val archive = File(root, "rootfs-hardlink-move-fallback.tar.gz")
        TarArchiveOutputStream(GZIPOutputStream(FileOutputStream(archive))).use { tarOut ->
            val hardLink = TarArchiveEntry("nested/copy", TarConstants.LF_LINK)
            hardLink.linkName = "source"
            tarOut.putArchiveEntry(hardLink)
            tarOut.closeArchiveEntry()
        }
        mockkStatic(Files::class)
        try {
            every { Files.createLink(any(), any()) } answers { callOriginal() }
            every {
                Files.move(any(), any(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } throws AtomicMoveNotSupportedException("temporary", "output", "unsupported")
            every { Files.move(any(), any(), StandardCopyOption.REPLACE_EXISTING) } answers { callOriginal() }
            installer.extractRootfsTo(rootfs, archive.inputStream())
        } finally {
            unmockkStatic(Files::class)
        }

        assertEquals("payload", output.readText())
        assertNoTemporarySymlink(rootfs)
    }

    @Test
    fun failsExtractionWhenDirectSymlinkCannotBeCreated() {
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        val blockedOutput = File(rootfs, "blocked").apply { mkdirs() }
        File(blockedOutput, "keep").writeText("keep")
        val archive = File(root, "rootfs-direct-symlink-failure.tar.gz")
        TarArchiveOutputStream(GZIPOutputStream(FileOutputStream(archive))).use { tarOut ->
            val symlink = TarArchiveEntry("blocked", TarConstants.LF_SYMLINK)
            symlink.linkName = "target"
            tarOut.putArchiveEntry(symlink)
            tarOut.closeArchiveEntry()
        }

        assertThrows(IOException::class.java) {
            installer.extractRootfsTo(rootfs, archive.inputStream())
        }
        assertTrue(blockedOutput.isDirectory)
        assertEquals("keep", File(blockedOutput, "keep").readText())
    }

    @Test
    fun keepsExistingFileWhenDirectSymlinkCannotBeCreated() {
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        val blockedOutput = File(rootfs, "blocked").apply { writeText("keep") }
        val archive = File(root, "rootfs-direct-symlink-existing-file.tar.gz")
        TarArchiveOutputStream(GZIPOutputStream(FileOutputStream(archive))).use { tarOut ->
            val symlink = TarArchiveEntry("blocked", TarConstants.LF_SYMLINK)
            symlink.linkName = "target"
            tarOut.putArchiveEntry(symlink)
            tarOut.closeArchiveEntry()
        }
        every { Os.symlink(any(), any()) } throws IOException("symlink unavailable")

        assertThrows(IOException::class.java) {
            installer.extractRootfsTo(rootfs, archive.inputStream())
        }
        assertTrue(blockedOutput.isFile)
        assertEquals("keep", blockedOutput.readText())
    }

    @Test
    fun keepsExistingSymlinkWhenReplacementMoveFails() {
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        val output = File(rootfs, "alias").toPath()
        Files.createSymbolicLink(output, File("old-target").toPath())
        val archive = createSymlinkArchive("rootfs-move-failure.tar.gz", "alias", "new-target")

        mockkStatic(Files::class)
        try {
            every { Files.createSymbolicLink(any(), any()) } answers { callOriginal() }
            every { Files.move(any(), any(), *anyVararg()) } throws IOException("move unavailable")
            assertThrows(IOException::class.java) {
                installer.extractRootfsTo(rootfs, archive.inputStream())
            }
        } finally {
            unmockkStatic(Files::class)
        }

        verify(exactly = 1) { Os.symlink("new-target", any()) }
        assertTrue(Files.isSymbolicLink(output))
        assertEquals("old-target", Files.readSymbolicLink(output).toString())
        assertNoTemporarySymlink(rootfs)
    }

    @Test
    fun replacesExistingSymlinkTarget() {
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        val output = File(rootfs, "alias").toPath()
        Files.createSymbolicLink(output, File("old-target").toPath())
        val archive = createSymlinkArchive("rootfs-replace-symlink.tar.gz", "alias", "new-target")

        installer.extractRootfsTo(rootfs, archive.inputStream())

        verify(exactly = 1) { Os.symlink("new-target", any()) }
        assertTrue(Files.isSymbolicLink(output))
        assertEquals("new-target", Files.readSymbolicLink(output).toString())
        assertNoTemporarySymlink(rootfs)
    }

    @Test
    fun cleansTemporaryLinkWhenSymlinkCreationFails() {
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        val output = File(rootfs, "alias").toPath()
        Files.createSymbolicLink(output, File("old-target").toPath())
        val archive = createSymlinkArchive("rootfs-symlink-create-failure.tar.gz", "alias", "new-target")
        every { Os.symlink(any(), any()) } throws IOException("symlink unavailable")

        assertThrows(IOException::class.java) {
            installer.extractRootfsTo(rootfs, archive.inputStream())
        }

        verify(exactly = 1) { Os.symlink("new-target", any()) }
        assertTrue(Files.isSymbolicLink(output))
        assertEquals("old-target", Files.readSymbolicLink(output).toString())
        assertNoTemporarySymlink(rootfs)
    }

    private fun createSymlinkArchive(fileName: String, entryName: String, target: String): File {
        val archive = File(root, fileName)
        TarArchiveOutputStream(GZIPOutputStream(FileOutputStream(archive))).use { tarOut ->
            val symlink = TarArchiveEntry(entryName, TarConstants.LF_SYMLINK)
            symlink.linkName = target
            tarOut.putArchiveEntry(symlink)
            tarOut.closeArchiveEntry()
        }
        return archive
    }

    private fun assertNoTemporarySymlink(rootfs: File) {
        assertTrue(rootfs.walkTopDown().none {
            it.name.startsWith(".aharou-symlink-") || it.name.startsWith(".aharou-hardlink-")
        })
    }

    @Test
    fun preservesSafeHardLinksToFilesAndSymlinks() {
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        val archive = File(root, "rootfs-safe-links.tar.gz")
        val payload = "payload".toByteArray()
        TarArchiveOutputStream(GZIPOutputStream(FileOutputStream(archive))).use { tarOut ->
            val target = TarArchiveEntry("target")
            target.size = payload.size.toLong()
            tarOut.putArchiveEntry(target)
            tarOut.write(payload)
            tarOut.closeArchiveEntry()

            val regularHardLink = TarArchiveEntry("target-copy", TarConstants.LF_LINK)
            regularHardLink.linkName = "target"
            tarOut.putArchiveEntry(regularHardLink)
            tarOut.closeArchiveEntry()

            val alias = TarArchiveEntry("alias", TarConstants.LF_SYMLINK)
            alias.linkName = "target"
            tarOut.putArchiveEntry(alias)
            tarOut.closeArchiveEntry()

            val aliasHardLink = TarArchiveEntry("alias-copy", TarConstants.LF_LINK)
            aliasHardLink.linkName = "alias"
            tarOut.putArchiveEntry(aliasHardLink)
            tarOut.closeArchiveEntry()
        }

        installer.extractRootfsTo(rootfs, archive.inputStream())

        val target = File(rootfs, "target").toPath()
        val targetCopy = File(rootfs, "target-copy").toPath()
        val aliasCopy = File(rootfs, "alias-copy").toPath()
        assertTrue(Files.isSameFile(target, targetCopy))
        assertTrue(Files.isSymbolicLink(aliasCopy))
        assertEquals("target", Files.readSymbolicLink(aliasCopy).toString())
        assertEquals("payload", File(rootfs, "alias-copy").readText())
    }

    private class FakeContext(private val files: File, private val cache: File) : ContextWrapper(null) {
        override fun getFilesDir(): File = files
        override fun getCacheDir(): File = cache
    }
}
