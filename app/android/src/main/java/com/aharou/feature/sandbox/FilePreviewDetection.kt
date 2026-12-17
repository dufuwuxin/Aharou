// SPDX-License-Identifier: AGPL-3.0-only
package com.aharou.feature.sandbox

import android.webkit.MimeTypeMap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val ELF_HEADER_SIZE = 4
private const val ELF_MARKER: Byte = 0x7f
private const val ELF_E: Byte = 69
private const val ELF_L: Byte = 76
private const val ELF_F: Byte = 70

@Composable
internal fun rememberElfFile(item: FileItem): State<Boolean?> =
    produceState<Boolean?>(if (item.isElfCandidate) null else false, item.file, item.size, item.modifiedMs) {
        value = if (!item.isElfCandidate) false else withContext(Dispatchers.IO) { hasElfMagic(item.file) }
    }

internal fun hasElfMagic(file: File): Boolean = runCatching {
    if (!file.isFile) false else file.inputStream().use { stream ->
        val header = ByteArray(size = 4)
        var count = 0
        while (count < ELF_HEADER_SIZE) { val n = stream.read(header, count,
            ELF_HEADER_SIZE - count); if (n <= 0) break
            count += n }
        count == ELF_HEADER_SIZE && header.contentEquals(byteArrayOf(ELF_MARKER, ELF_E, ELF_L, ELF_F))
    }
}.getOrDefault(false)

@Composable
internal fun rememberFilePreviewMimeType(item: FileItem): String = remember(item.file) {
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(item.file.extension.lowercase()) ?: "application/octet-stream"
}
