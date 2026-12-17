// SPDX-License-Identifier: AGPL-3.0-only
package com.aharou.feature.agent.domain.binary

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Validates sizes as Long before the imported parser narrows them to Int. No target code is executed. */
internal object ElfInputValidator {
    const val MAX_BYTES = 32 * 1024 * 1024
    private const val MAX_RECORDS = 100_000L
    private const val ELF_MAGIC_FIRST_BYTE = 0x7F
    private const val ELF_MAGIC_E = 0x45
    private const val ELF_MAGIC_L = 0x4C
    private const val ELF_MAGIC_F = 0x46
    private const val ELF_MAGIC_FIRST_OFFSET = 0
    private const val ELF_MAGIC_SECOND_OFFSET = 1
    private const val ELF_MAGIC_THIRD_OFFSET = 2
    private const val ELF_MAGIC_FOURTH_OFFSET = 3
    private const val ELF_CLASS_OFFSET = 4
    private const val ELF_DATA_OFFSET = 5
    private const val ELF_IDENT_VERSION_OFFSET = 6
    private const val ELF_CLASS_32 = 1
    private const val ELF_CLASS_64 = 2
    private const val ELF_DATA_LSB = 1
    private const val ELF_DATA_MSB = 2
    private const val ELF_VERSION_CURRENT = 1
    private const val ELF32_EHDR_SIZE = 52
    private const val ELF64_EHDR_SIZE = 64
    private const val UNSIGNED_SHORT_MASK = 0xFFFF
    private const val UNSIGNED_WORD_MASK = 0xFFFF_FFFFL
    private const val MAX_TABLE_ENTRIES = 4096
    private const val PN_XNUM = 0xFFFF
    private const val SHN_XINDEX = 0xFFFF
    private const val ELF_E_VERSION_OFFSET = 20
    private const val ELF32_E_EHSIZE_OFFSET = 40
    private const val ELF64_E_EHSIZE_OFFSET = 52
    private const val ELF32_E_PHOFF_OFFSET = 28
    private const val ELF64_E_PHOFF_OFFSET = 32
    private const val ELF32_E_SHOFF_OFFSET = 32
    private const val ELF64_E_SHOFF_OFFSET = 40
    private const val ELF32_E_PHENTSIZE_OFFSET = 42
    private const val ELF64_E_PHENTSIZE_OFFSET = 54
    private const val ELF32_E_PHNUM_OFFSET = 44
    private const val ELF64_E_PHNUM_OFFSET = 56
    private const val ELF32_E_SHENTSIZE_OFFSET = 46
    private const val ELF64_E_SHENTSIZE_OFFSET = 58
    private const val ELF32_E_SHNUM_OFFSET = 48
    private const val ELF64_E_SHNUM_OFFSET = 60
    private const val ELF32_E_SHSTRNDX_OFFSET = 50
    private const val ELF64_E_SHSTRNDX_OFFSET = 62
    private const val ELF32_PROGRAM_HEADER_SIZE = 32
    private const val ELF64_PROGRAM_HEADER_SIZE = 56
    private const val ELF32_PH_P_OFFSET_OFFSET = 4
    private const val ELF64_PH_P_OFFSET_OFFSET = 8
    private const val ELF32_PH_P_FILESZ_OFFSET = 16
    private const val ELF64_PH_P_FILESZ_OFFSET = 32
    private const val ELF32_SECTION_HEADER_SIZE = 40
    private const val ELF64_SECTION_HEADER_SIZE = 64
    private const val ELF_SH_TYPE_OFFSET = 4
    private const val ELF32_SH_OFFSET_OFFSET = 16
    private const val ELF64_SH_OFFSET_OFFSET = 24
    private const val ELF32_SH_SIZE_OFFSET = 20
    private const val ELF64_SH_SIZE_OFFSET = 32
    private const val ELF32_SH_ENTSIZE_OFFSET = 36
    private const val ELF64_SH_ENTSIZE_OFFSET = 56
    private const val ELF32_SH_LINK_OFFSET = 24
    private const val ELF64_SH_LINK_OFFSET = 40
    private const val SHT_SYMTAB = 2L
    private const val SHT_DYNSYM = 11L
    private const val SHT_RELA = 4L
    private const val SHT_REL = 9L
    private const val SHT_DYNAMIC = 6L
    private const val SHT_NOBITS = 8L
    private const val ELF32_SYMBOL_ENTRY_SIZE = 16
    private const val ELF64_SYMBOL_ENTRY_SIZE = 24
    private const val ELF32_RELA_ENTRY_SIZE = 12
    private const val ELF64_RELA_ENTRY_SIZE = 24
    private const val ELF32_REL_OR_DYNAMIC_ENTRY_SIZE = 8
    private const val ELF64_REL_OR_DYNAMIC_ENTRY_SIZE = 16
    fun validate(bytes: ByteArray) {
        require(bytes.size in ELF32_EHDR_SIZE..MAX_BYTES) { "ELF_SIZE_LIMIT" }
        require(bytes[ELF_MAGIC_FIRST_OFFSET] == ELF_MAGIC_FIRST_BYTE.toByte() &&
            bytes[ELF_MAGIC_SECOND_OFFSET] == ELF_MAGIC_E.toByte() &&
            bytes[ELF_MAGIC_THIRD_OFFSET] == ELF_MAGIC_L.toByte() &&
            bytes[ELF_MAGIC_FOURTH_OFFSET] == ELF_MAGIC_F.toByte()) { "NOT_ELF" }
        require(bytes[ELF_CLASS_OFFSET].toInt() in ELF_CLASS_32..ELF_CLASS_64 &&
            bytes[ELF_DATA_OFFSET].toInt() in ELF_DATA_LSB..ELF_DATA_MSB &&
            bytes[ELF_IDENT_VERSION_OFFSET] == ELF_VERSION_CURRENT.toByte()) { "ELF_IDENT_UNSUPPORTED" }
        val wide = bytes[ELF_CLASS_OFFSET] == ELF_CLASS_64.toByte()
        val headerSize = if (wide) ELF64_EHDR_SIZE else ELF32_EHDR_SIZE
        require(bytes.size >= headerSize) { "ELF_HEADER_TRUNCATED" }
        val buffer = ByteBuffer.wrap(bytes).order(
            if (bytes[ELF_DATA_OFFSET] == ELF_DATA_LSB.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        )
        validateProgramHeaders(bytes, buffer, wide, headerSize)
        validateSectionHeaders(bytes, buffer, wide)
    }

    private fun validateProgramHeaders(bytes: ByteArray, buffer: ByteBuffer, wide: Boolean, headerSize: Int) {
        val headerLength = word(
            buffer,
            false,
            layoutOffset(wide, ELF64_E_EHSIZE_OFFSET, ELF32_E_EHSIZE_OFFSET),
            short = true,
        ).toInt()
        val version = buffer.getInt(ELF_E_VERSION_OFFSET).toLong() and UNSIGNED_WORD_MASK
        require(version == ELF_VERSION_CURRENT.toLong() && headerLength >= headerSize) {
            "ELF_HEADER_INVALID"
        }
        val offset = word(buffer, wide, layoutOffset(wide, ELF64_E_PHOFF_OFFSET, ELF32_E_PHOFF_OFFSET))
        val entrySize = word(
            buffer,
            false,
            layoutOffset(wide, ELF64_E_PHENTSIZE_OFFSET, ELF32_E_PHENTSIZE_OFFSET),
            short = true,
        ).toInt()
        val count = word(
            buffer,
            false,
            layoutOffset(wide, ELF64_E_PHNUM_OFFSET, ELF32_E_PHNUM_OFFSET),
            short = true,
        ).toInt()
        val sectionOffset = word(buffer, wide, layoutOffset(wide, ELF64_E_SHOFF_OFFSET, ELF32_E_SHOFF_OFFSET))
        val sectionEntrySize = word(
            buffer,
            false,
            layoutOffset(wide, ELF64_E_SHENTSIZE_OFFSET, ELF32_E_SHENTSIZE_OFFSET),
            short = true,
        ).toInt()
        val sectionCount = word(
            buffer,
            false,
            layoutOffset(wide, ELF64_E_SHNUM_OFFSET, ELF32_E_SHNUM_OFFSET),
            short = true,
        ).toInt()
        val names = word(
            buffer,
            false,
            layoutOffset(wide, ELF64_E_SHSTRNDX_OFFSET, ELF32_E_SHSTRNDX_OFFSET),
            short = true,
        ).toInt()
        require(count != PN_XNUM && names != SHN_XINDEX && (sectionCount != 0 || sectionOffset == 0L)) {
            "ELF_EXTENDED_NUMBERING_UNSUPPORTED"
        }
        table(bytes, offset, count, entrySize,
            layoutOffset(wide, ELF64_PROGRAM_HEADER_SIZE, ELF32_PROGRAM_HEADER_SIZE))
        table(bytes, sectionOffset, sectionCount, sectionEntrySize,
            layoutOffset(wide, ELF64_SECTION_HEADER_SIZE, ELF32_SECTION_HEADER_SIZE))
        require(names == 0 || names < sectionCount) { "ELF_SECTION_NAMES_INVALID" }
        repeat(count) { index ->
            validateProgramHeader(bytes, buffer, wide, (offset + index.toLong() * entrySize).toInt())
        }
    }

    private fun validateProgramHeader(bytes: ByteArray, buffer: ByteBuffer, wide: Boolean, at: Int) {
        range(bytes,
            word(buffer, wide, at + layoutOffset(wide, ELF64_PH_P_OFFSET_OFFSET, ELF32_PH_P_OFFSET_OFFSET)),
            word(buffer, wide, at + layoutOffset(wide, ELF64_PH_P_FILESZ_OFFSET, ELF32_PH_P_FILESZ_OFFSET)))
    }

    private data class SectionCounts(val records: Long = 0, val symbols: Int = 0, val dynamicSymbols: Int = 0)

    private fun validateSectionHeaders(bytes: ByteArray, buffer: ByteBuffer, wide: Boolean) {
        val offset = word(buffer, wide, layoutOffset(wide, ELF64_E_SHOFF_OFFSET, ELF32_E_SHOFF_OFFSET))
        val entrySize = word(
            buffer,
            false,
            layoutOffset(wide, ELF64_E_SHENTSIZE_OFFSET, ELF32_E_SHENTSIZE_OFFSET),
            short = true,
        ).toInt()
        val count = word(
            buffer,
            false,
            layoutOffset(wide, ELF64_E_SHNUM_OFFSET, ELF32_E_SHNUM_OFFSET),
            short = true,
        ).toInt()
        var records = 0L
        var symbols = 0
        var dynamicSymbols = 0
        repeat(count) { index ->
            val at = (offset + index.toLong() * entrySize).toInt()
            val section = validateSection(bytes, buffer, wide, at, count)
            records += section.records
            require(records <= MAX_RECORDS) { "ELF_RECORD_LIMIT" }
            symbols += section.symbols
            dynamicSymbols += section.dynamicSymbols
        }
        require(symbols <= 1 && dynamicSymbols <= 1) { "ELF_MULTIPLE_SYMBOL_TABLES_UNSUPPORTED" }
    }

    private fun validateSection(
        bytes: ByteArray,
        buffer: ByteBuffer,
        wide: Boolean,
        at: Int,
        sectionCount: Int,
    ): SectionCounts {
        val type = buffer.getInt(at + ELF_SH_TYPE_OFFSET).toLong() and UNSIGNED_WORD_MASK
        val offset = word(buffer, wide, at + layoutOffset(wide, ELF64_SH_OFFSET_OFFSET, ELF32_SH_OFFSET_OFFSET))
        val size = word(buffer, wide, at + layoutOffset(wide, ELF64_SH_SIZE_OFFSET, ELF32_SH_SIZE_OFFSET))
        require(size >= 0) { "ELF_RANGE_INVALID" }
        if (type != SHT_NOBITS) range(bytes, offset, size)
        val stride = word(buffer, wide, at + layoutOffset(wide, ELF64_SH_ENTSIZE_OFFSET, ELF32_SH_ENTSIZE_OFFSET))
        val minimum = when (type) {
            SHT_SYMTAB, SHT_DYNSYM -> layoutOffset(wide, ELF64_SYMBOL_ENTRY_SIZE, ELF32_SYMBOL_ENTRY_SIZE)
            SHT_RELA -> layoutOffset(wide, ELF64_RELA_ENTRY_SIZE, ELF32_RELA_ENTRY_SIZE)
            SHT_REL, SHT_DYNAMIC -> layoutOffset(wide, ELF64_REL_OR_DYNAMIC_ENTRY_SIZE, ELF32_REL_OR_DYNAMIC_ENTRY_SIZE)
            else -> 0
        }
        var records = 0L
        if (minimum != 0 && size > 0) {
            require(stride >= minimum && size % stride == 0L) { "ELF_ENTRY_SIZE_INVALID" }
            records = size / stride
            require(records <= MAX_RECORDS) { "ELF_RECORD_LIMIT" }
        }
        if (type in setOf(SHT_SYMTAB, SHT_DYNSYM, SHT_RELA, SHT_REL)) {
            val link = buffer.getInt(
                at + layoutOffset(wide, ELF64_SH_LINK_OFFSET, ELF32_SH_LINK_OFFSET)
            ).toLong() and UNSIGNED_WORD_MASK
            require(link < sectionCount) { "ELF_LINK_INVALID" }
        }
        return SectionCounts(
            records,
            if (type == SHT_SYMTAB) 1 else 0,
            if (type == SHT_DYNSYM) 1 else 0,
        )
    }

    private fun layoutOffset(wide: Boolean, wideValue: Int, narrowValue: Int) =
        if (wide) wideValue else narrowValue

    private fun word(buffer: ByteBuffer, wide: Boolean, at: Int, short: Boolean = false): Long = when {
        short -> buffer.getShort(at).toLong() and UNSIGNED_SHORT_MASK.toLong()
        wide -> buffer.getLong(at)
        else -> buffer.getInt(at).toLong() and UNSIGNED_WORD_MASK
    }

    private fun table(bytes: ByteArray, offset: Long, count: Int, stride: Int, minimum: Int) {
        require(count <= MAX_TABLE_ENTRIES) { "ELF_TABLE_LIMIT" }
        if (count > 0) {
            require(stride >= minimum) { "ELF_ENTRY_SIZE_INVALID" }
            range(bytes, offset, count.toLong() * stride)
        }
    }

    private fun range(bytes: ByteArray, offset: Long, size: Long) {
        require(offset >= 0 && size >= 0 && offset <= bytes.size && size <= bytes.size.toLong() -
            offset) { "ELF_RANGE_INVALID" }
    }
}
