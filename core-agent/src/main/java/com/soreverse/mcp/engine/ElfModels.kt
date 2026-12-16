// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 SOMCP authors; see third_party/somcp/NOTICE.
// Aharou (2026-11-19): added provenance header; model definitions unchanged.
package com.soreverse.mcp.engine

private const val EM_ARM = 40
private const val EM_AARCH64 = 183
private const val EM_386 = 3
private const val EM_X86_64 = 62
private const val EM_MIPS = 8

data class SectionInfo(
    val name: String,
    val type: Long,
    val flags: Long,
    val addr: Long,
    val offset: Long,
    val size: Long,
    val link: Int,
    val info: Int,
    val addralign: Long,
    val entsize: Long
)

data class SymbolInfo(
    val name: String,
    val bind: String,
    val type: String,
    val visibility: String,
    val sectionIndex: Int,
    val value: Long,
    val size: Long,
    val imported: Boolean,
    val exported: Boolean
)

data class RelocInfo(val section: String, val offset: Long, val type: Long, val symbol: String, val addend: Long)

data class StringInfo(val offset: Long, val value: String, val length: Int, val section: String,
    val encoding: String = "UTF-8", val confidence: Double = 1.0)

data class ProgramHeaderInfo(
    val type: Long,
    val flags: Long,
    val offset: Long,
    val vaddr: Long,
    val paddr: Long,
    val filesz: Long,
    val memsz: Long,
    val align: Long
)

data class DynamicEntryInfo(val tag: Long, val value: Long)

data class ElfFile(
    val data: ByteArray,
    val bits: Int,
    val littleEndian: Boolean,
    val type: Int,
    val machine: Int,
    val entry: Long,
    val sections: List<SectionInfo>,
    val symbols: List<SymbolInfo>,
    val dynSymbols: List<SymbolInfo>,
    val relocations: List<RelocInfo>,
    val strings: List<StringInfo>,
    val programHeaders: List<ProgramHeaderInfo> = emptyList(),
    val dynamicEntries: List<DynamicEntryInfo> = emptyList()
) {
    val architecture: String = when (machine) {
        EM_ARM -> "arm32"
        EM_AARCH64 -> "arm64"
        EM_386 -> "x86"
        EM_X86_64 -> "x86_64"
        EM_MIPS -> "mips"
        else -> "unknown"
    }

    val endian: String = if (littleEndian) "little" else "big"
    val machineName: String = when (machine) {
        EM_ARM -> "EM_ARM"
        EM_AARCH64 -> "EM_AARCH64"
        EM_386 -> "EM_386"
        EM_X86_64 -> "EM_X86_64"
        EM_MIPS -> "EM_MIPS"
        else -> "EM_$machine"
    }
}
