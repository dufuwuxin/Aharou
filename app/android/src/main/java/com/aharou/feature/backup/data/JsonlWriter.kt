package com.aharou.feature.backup.data

import java.io.ByteArrayOutputStream
import java.io.OutputStream

private const val BUFFER_SIZE = 65_536

/** 带内部缓冲的 jsonl 写入器：行缓冲满 64KB 时刷入 tar 流，避免逐行写系统调用。 */
internal class JsonlWriter(private val out: OutputStream) {
    private val buffer = ByteArrayOutputStream(BUFFER_SIZE)

    fun writeLine(line: String) {
        buffer.write(line.toByteArray(Charsets.UTF_8))
        buffer.write('\n'.code)
        if (buffer.size() >= BUFFER_SIZE) flush()
    }

    fun flush() {
        buffer.writeTo(out)
        buffer.reset()
    }
}
