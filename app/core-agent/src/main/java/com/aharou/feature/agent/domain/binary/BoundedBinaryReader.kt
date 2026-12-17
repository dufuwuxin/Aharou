// SPDX-License-Identifier: AGPL-3.0-only
package com.aharou.feature.agent.domain.binary

import java.io.ByteArrayOutputStream
import java.io.InputStream

private const val INITIAL_BUFFER_KIB = 64
private const val BYTES_PER_KIB = 1024

object BoundedBinaryReader {
    fun read(input: InputStream, limit: Int = ElfInputValidator.MAX_BYTES): ByteArray {
        require(limit in 1..ElfInputValidator.MAX_BYTES) { "ELF_SIZE_LIMIT" }
        val output = ByteArrayOutputStream(minOf(limit, INITIAL_BUFFER_KIB * BYTES_PER_KIB))
        val buffer = ByteArray(size = 16 * 1024)
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("ELF analysis cancelled")
            val count = input.read(buffer, 0, minOf(buffer.size, limit - output.size() + 1))
            if (count < 0) break
            require(output.size().toLong() + count <= limit) { "ELF_SIZE_LIMIT" }
            if (count == 0) continue
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }
}
