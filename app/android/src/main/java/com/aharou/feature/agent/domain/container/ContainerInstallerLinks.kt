package com.aharou.feature.agent.domain.container

import android.system.Os
import com.aharou.core.util.FileLogger
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal fun extractHardLink(
    destDir: File,
    outFile: File,
    entry: TarArchiveEntry,
    canonicalRoot: String,
    tag: String
) {
    val target = File(destDir, entry.linkName)
    val canonicalTarget = target.canonicalFile
    val rootPrefix = canonicalRoot + File.separator
    val targetIsSymlink = Files.isSymbolicLink(target.toPath())
    val targetIsInsideRoot = canonicalTarget.path.startsWith(rootPrefix) ||
        targetIsSymlink && canonicalTarget.path == canonicalRoot
    if (!targetIsInsideRoot) {
        FileLogger.w(tag, "跳过越界硬链接: ${entry.linkName}")
        return
    }
    if (!targetIsSymlink && canonicalTarget.isDirectory) {
        FileLogger.w(tag, "跳过目录硬链接: ${entry.linkName}")
        return
    }
    val symlinkTarget = if (targetIsSymlink) {
        // 重建到 canonical target，避免相对 symlink 随硬链接位置变化而越界。
        val outputParent = (outFile.absoluteFile.parentFile ?: destDir).canonicalFile.toPath()
        outputParent.relativize(canonicalTarget.toPath()).toString().ifEmpty { "." }
    } else {
        null
    }
    outFile.parentFile?.mkdirs()
    val temporary = File(outFile.parentFile, ".aharou-hardlink-${UUID.randomUUID()}")
    try {
        runCatching {
            if (symlinkTarget == null) {
                Os.link(canonicalTarget.absolutePath, temporary.absolutePath)
            } else {
                Os.symlink(symlinkTarget, temporary.absolutePath)
            }
        }.getOrElse { error ->
            FileLogger.w(tag, "链接失败 ${entry.name} -> ${entry.linkName}: ${error.message}")
            if (symlinkTarget == null) {
                canonicalTarget.copyTo(temporary, overwrite = true)
            } else {
                throw error
            }
        }
        try {
            Files.move(
                temporary.toPath(),
                outFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), outFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        temporary.delete()
    }
}
