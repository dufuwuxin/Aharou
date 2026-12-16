// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 SOMCP authors; see third_party/somcp/NOTICE.
// Aharou changes (2026-11-19): bounded string extraction and checked byte ranges;
// retain null symbol entries so relocation symbol indexes remain correct.
package com.soreverse.mcp.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import kotlin.math.min

private const val ELF_TEXT_BUDGET_BYTES = 8 * 1024 * 1024
private const val ELF_HEADER_SIZE = 16
private const val ELF_MAGIC_F_INDEX = 3
private const val ELF_CLASS_INDEX = 4
private const val ELF_DATA_INDEX = 5
private const val ELF64 = 64
private const val ELF32 = 32
private const val EHDR_TYPE_OFF = 16
private const val EHDR_MACHINE_OFF = 18
private const val EHDR_ENTRY_OFF = 24
private const val E64_EHDR_PHOFF = 32
private const val E32_EHDR_PHOFF = 28
private const val E64_EHDR_SHOFF = 40
private const val E32_EHDR_SHOFF = 32
private const val E64_EHDR_PHENT = 54
private const val E32_EHDR_PHENT = 42
private const val E64_EHDR_PHNUM = 56
private const val E32_EHDR_PHNUM = 44
private const val E64_EHDR_SHENT = 58
private const val E32_EHDR_SHENT = 46
private const val E64_EHDR_SHNUM = 60
private const val E32_EHDR_SHNUM = 48
private const val E64_EHDR_SHSTRNDX = 62
private const val E32_EHDR_SHSTRNDX = 50
private const val E64_PHDR_FLAGS = 4
private const val E32_PHDR_FLAGS = 24
private const val E64_PHDR_OFFSET = 8
private const val E32_PHDR_OFFSET = 4
private const val E64_PHDR_VADDR = 16
private const val E32_PHDR_VADDR = 8
private const val E64_PHDR_PADDR = 24
private const val E32_PHDR_PADDR = 12
private const val E64_PHDR_FILESZ = 32
private const val E32_PHDR_FILESZ = 16
private const val E64_PHDR_MEMSZ = 40
private const val E32_PHDR_MEMSZ = 20
private const val E64_PHDR_ALIGN = 48
private const val E32_PHDR_ALIGN = 28
private const val SHDR_TYPE = 4
private const val SHDR_FLAGS = 8
private const val E64_SHDR_ADDR = 16
private const val E32_SHDR_ADDR = 12
private const val E64_SHDR_OFFSET = 24
private const val E32_SHDR_OFFSET = 16
private const val E64_SHDR_SIZE = 32
private const val E32_SHDR_SIZE = 20
private const val E64_SHDR_LINK = 40
private const val E32_SHDR_LINK = 24
private const val E64_SHDR_INFO = 44
private const val E32_SHDR_INFO = 28
private const val E64_SHDR_ALIGN = 48
private const val E32_SHDR_ALIGN = 32
private const val E64_SHDR_ENTSIZE = 56
private const val E32_SHDR_ENTSIZE = 36
private const val SHT_DYNSYM = 11L
private const val ENTRY_CHECK_EVERY = 256
private const val E64_SYM_INFO = 4
private const val E64_SYM_OTHER = 5
private const val E64_SYM_SHNDX = 6
private const val E64_SYM_VALUE = 8
private const val E64_SYM_SIZE = 16
private const val E32_SYM_VALUE = 4
private const val E32_SYM_SIZE = 8
private const val E32_SYM_INFO = 12
private const val E32_SYM_OTHER = 13
private const val E32_SYM_SHNDX = 14
private const val SYM_BIND_SHIFT = 4
private const val STT_TLS = 6
private const val ST_VIS_MASK = 0x3
private const val ST_VIS_PROTECTED = 3
private const val SHT_REL = 9L
private const val SHT_RELA = 4L
private const val E64_RELOC_INFO = 8
private const val E64_RELA_ADDEND = 16
private const val E32_RELOC_INFO = 4
private const val E32_RELA_ADDEND = 8
private const val SYM64_SH = 32
private const val SYM32_SH = 8
private const val U32_MASK = 0xffffffffL
private const val U8_MASK = 0xff
private const val REL32_TYPE_MASK = 0xffL
private const val SHT_DYNAMIC = 6L
private const val DYN64_ENTRY_SIZE = 16
private const val DYN32_ENTRY_SIZE = 8
private const val DYN64_VALUE_OFFSET = 8
private const val DYN32_VALUE_OFFSET = 4
private const val NOBITS = 8L
private const val STRING_SCAN_CHECK_EVERY = 4096
private const val STR_MIN = 4
private const val STR_MAX = 16_384
private const val OUT_CAP = 20_000
private const val CSTR_MAX_BYTES = 8192
private const val U16_MASK = 0xffff
private const val ELF32_FIELD_BYTES = 4
private const val ELF64_FIELD_BYTES = 8

class ElfParser(private val data: ByteArray) {
    private var textBudget = ELF_TEXT_BUDGET_BYTES
    private fun checkCancelled() { if (Thread.currentThread()
        .isInterrupted) throw InterruptedException("ELF analysis cancelled") }
    fun parse(): ElfFile {
        textBudget = ELF_TEXT_BUDGET_BYTES
        checkCancelled()
        require(
            data.size >= ELF_HEADER_SIZE &&
                data[0] == 0x7f.toByte() &&
                data[1] == 'E'.code.toByte() &&
                data[2] == 'L'.code.toByte() &&
                data[ELF_MAGIC_F_INDEX] == 'F'.code.toByte()
        ) {
            "Not an ELF file"
        }
        val bits = if (data[ELF_CLASS_INDEX].toInt() == 2) ELF64 else ELF32
        val little = data[ELF_DATA_INDEX].toInt() != 2
        val r = Reader(data, little)
        val type = r.u16(EHDR_TYPE_OFF)
        val machine = r.u16(EHDR_MACHINE_OFF)
        val entry = if (bits == ELF64) r.u64(EHDR_ENTRY_OFF) else r.u32(EHDR_ENTRY_OFF)
        val phoff = if (bits == ELF64) r.u64(E64_EHDR_PHOFF) else r.u32(E32_EHDR_PHOFF)
        val shoff = if (bits == ELF64) r.u64(E64_EHDR_SHOFF) else r.u32(E32_EHDR_SHOFF)
        val phentsize = r.u16(if (bits == ELF64) E64_EHDR_PHENT else E32_EHDR_PHENT)
        val phnum = r.u16(if (bits == ELF64) E64_EHDR_PHNUM else E32_EHDR_PHNUM)
        val shentsize = if (bits == ELF64) r.u16(E64_EHDR_SHENT) else r.u16(E32_EHDR_SHENT)
        val shnum = if (bits == ELF64) r.u16(E64_EHDR_SHNUM) else r.u16(E32_EHDR_SHNUM)
        val shstrndx = if (bits == ELF64) r.u16(E64_EHDR_SHSTRNDX) else r.u16(E32_EHDR_SHSTRNDX)

        val programHeaders = (0 until phnum).mapNotNull { idx ->
            val off = (phoff + idx.toLong() * phentsize).toInt()
            if (off < 0 || off + phentsize > data.size) return@mapNotNull null
            ProgramHeaderInfo(
                type = r.u32(off),
                flags = if (bits == 64) r.u32(off + E64_PHDR_FLAGS) else r.u32(off + E32_PHDR_FLAGS),
                offset = if (bits == 64) r.u64(off + E64_PHDR_OFFSET) else r.u32(off + E32_PHDR_OFFSET),
                vaddr = if (bits == 64) r.u64(off + E64_PHDR_VADDR) else r.u32(off + E32_PHDR_VADDR),
                paddr = if (bits == 64) r.u64(off + E64_PHDR_PADDR) else r.u32(off + E32_PHDR_PADDR),
                filesz = if (bits == 64) r.u64(off + E64_PHDR_FILESZ) else r.u32(off + E32_PHDR_FILESZ),
                memsz = if (bits == 64) r.u64(off + E64_PHDR_MEMSZ) else r.u32(off + E32_PHDR_MEMSZ),
                align = if (bits == 64) r.u64(off + E64_PHDR_ALIGN) else r.u32(off + E32_PHDR_ALIGN)
            )
        }

        val rawSections = (0 until shnum).map { idx ->
            val off = (shoff + idx.toLong() * shentsize).toInt()
            RawSection(
                nameOffset = r.u32(off).toInt(),
                type = r.u32(off + SHDR_TYPE),
                flags = if (bits == 64) r.u64(off + SHDR_FLAGS) else r.u32(off + SHDR_FLAGS),
                addr = if (bits == 64) r.u64(off + E64_SHDR_ADDR) else r.u32(off + E32_SHDR_ADDR),
                offset = if (bits == 64) r.u64(off + E64_SHDR_OFFSET) else r.u32(off + E32_SHDR_OFFSET),
                size = if (bits == 64) r.u64(off + E64_SHDR_SIZE) else r.u32(off + E32_SHDR_SIZE),
                link = if (bits == 64) r.u32(off + E64_SHDR_LINK).toInt() else r.u32(off + E32_SHDR_LINK).toInt(),
                info = if (bits == 64) r.u32(off + E64_SHDR_INFO).toInt() else r.u32(off + E32_SHDR_INFO).toInt(),
                addralign = if (bits == 64) r.u64(off + E64_SHDR_ALIGN) else r.u32(off + E32_SHDR_ALIGN),
                entsize = if (bits == 64) r.u64(off + E64_SHDR_ENTSIZE) else r.u32(off + E32_SHDR_ENTSIZE)
            )
        }
        val shstr = rawSections.getOrNull(shstrndx)?.bytes(data) ?: ByteArray(0)
        val sections = rawSections.map {
            SectionInfo(
                name = cstr(shstr, it.nameOffset),
                type = it.type,
                flags = it.flags,
                addr = it.addr,
                offset = it.offset,
                size = it.size,
                link = it.link,
                info = it.info,
                addralign = it.addralign,
                entsize = it.entsize
            )
        }
        val symbols = mutableListOf<SymbolInfo>()
        val dynSymbols = mutableListOf<SymbolInfo>()
        for ((_, sec) in sections.withIndex()) {
            if (sec.type != 2L && sec.type != SHT_DYNSYM) continue
            val strtab = sections.getOrNull(sec.link)?.let { sectionBytes(it) } ?: ByteArray(0)
            val count = if (sec.entsize > 0) (sec.size / sec.entsize).toInt() else 0
            val dest = if (sec.type == SHT_DYNSYM) dynSymbols else symbols
            for (i in 0 until count) {
                if (i % ENTRY_CHECK_EVERY == 0) checkCancelled()
                val off = (sec.offset + i * sec.entsize).toInt()
                if (off < 0 || off >= data.size) continue
                val nameOffset: Int
                val info: Int
                val other: Int
                val shndx: Int
                val value: Long
                val size: Long
                if (bits == ELF64) {
                    nameOffset = r.u32(off).toInt()
                    info = r.u8(off + E64_SYM_INFO)
                    other = r.u8(off + E64_SYM_OTHER)
                    shndx = r.u16(off + E64_SYM_SHNDX)
                    value = r.u64(off + E64_SYM_VALUE)
                    size = r.u64(off + E64_SYM_SIZE)
                } else {
                    nameOffset = r.u32(off).toInt()
                    value = r.u32(off + E32_SYM_VALUE)
                    size = r.u32(off + E32_SYM_SIZE)
                    info = r.u8(off + E32_SYM_INFO)
                    other = r.u8(off + E32_SYM_OTHER)
                    shndx = r.u16(off + E32_SYM_SHNDX)
                }
                val name = cstr(strtab, nameOffset)
                val bind = when (info ushr SYM_BIND_SHIFT) {
                    0 -> "LOCAL"
                    1 -> "GLOBAL"
                    2 -> "WEAK"
                    else -> "OTHER"
                }
                val typ = when (info and 0xf) {
                    0 -> "NOTYPE"
                    1 -> "OBJECT"
                    2 -> "FUNC"
                    STT_TLS -> "TLS"
                    else -> "OTHER"
                }
                val vis = when (other and ST_VIS_MASK) {
                    0 -> "DEFAULT"
                    1 -> "INTERNAL"
                    2 -> "HIDDEN"
                    ST_VIS_PROTECTED -> "PROTECTED"
                    else -> "DEFAULT"
                }
                dest +=
                    SymbolInfo(
                        name, bind, typ, vis, shndx, value, size, shndx == 0,
                        bind != "LOCAL" && shndx != 0
                    )
            }
        }
        val allSymbols = symbols + dynSymbols
        val relocs = mutableListOf<RelocInfo>()
        for (sec in sections) {
            if (sec.type != SHT_REL && sec.type != SHT_RELA) continue
            val symtab = if (sec.link in sections.indices) {
                val linked = sections[sec.link]
                if (linked.type == SHT_DYNSYM) dynSymbols else symbols
            } else {
                allSymbols
            }
            val count = if (sec.entsize > 0) (sec.size / sec.entsize).toInt() else 0
            for (i in 0 until count) {
                if (i % ENTRY_CHECK_EVERY == 0) checkCancelled()
                val off = (sec.offset + i * sec.entsize).toInt()
                val relocOffset: Long
                val info: Long
                val addend: Long
                if (bits == ELF64) {
                    relocOffset = r.u64(off)
                    info = r.u64(off + E64_RELOC_INFO)
                    addend = if (sec.type == SHT_RELA) r.s64(off + E64_RELA_ADDEND) else 0L
                } else {
                    relocOffset = r.u32(off)
                    info = r.u32(off + E32_RELOC_INFO)
                    addend = if (sec.type == SHT_RELA) r.s32(off + E32_RELA_ADDEND).toLong() else 0L
                }
                val symIndex = if (bits == ELF64) (info ushr SYM64_SH).toInt() else (info ushr SYM32_SH).toInt()
                val relocType = if (bits == ELF64) info and U32_MASK else info and REL32_TYPE_MASK
                relocs +=
                    RelocInfo(
                        sec.name,
                        relocOffset,
                        relocType,
                        symtab.getOrNull(symIndex)?.name.orEmpty(),
                        addend
                    )
            }
        }
        val strings = mutableListOf<StringInfo>()
        for (sec in sections) {
            if (sec.name !in setOf(".rodata", ".strtab", ".dynstr")) continue
            extractStrings(sectionBytes(sec), sec.offset, sec.name, strings)
        }
        val dynamicEntries = parseDynamicEntries(r, bits, programHeaders, sections)
        return ElfFile(
            data, bits, little, type, machine, entry, sections, symbols, dynSymbols, relocs, strings,
            programHeaders, dynamicEntries
        )
    }

    /** PT_DYNAMIC 优先、SHT_DYNAMIC 节兜底，读到 DT_NULL 或区间结束为止。 */
    private fun parseDynamicEntries(
        r: Reader,
        bits: Int,
        programHeaders: List<ProgramHeaderInfo>,
        sections: List<SectionInfo>
    ): List<DynamicEntryInfo> {
        val dynamicPhdr = programHeaders.firstOrNull { it.type == 2L }
        val dynamicSection = sections.firstOrNull { it.type == SHT_DYNAMIC }
        val offset = dynamicPhdr?.offset ?: dynamicSection?.offset
        val size = dynamicPhdr?.filesz ?: dynamicSection?.size
        if (offset == null || size == null || offset < 0 || size <= 0) return emptyList()
        val start = offset.toInt().coerceIn(0, Int.MAX_VALUE)
        val end = min(start + size.toInt(), Int.MAX_VALUE)
        val entrySize = if (bits == ELF64) DYN64_ENTRY_SIZE else DYN32_ENTRY_SIZE
        val out = mutableListOf<DynamicEntryInfo>()
        var off = start
        while (off + entrySize <= end) {
            val tag = if (bits == ELF64) r.s64(off) else r.s32(off).toLong()
            val value = if (bits == ELF64) r.u64(off + DYN64_VALUE_OFFSET) else r.u32(off + DYN32_VALUE_OFFSET)
            out += DynamicEntryInfo(tag, value)
            if (tag == 0L) break
            off += entrySize
        }
        return out
    }

    private fun sectionBytes(section: SectionInfo): ByteArray {
        if (section.type == NOBITS || section.offset < 0 || section.size <= 0 ||
            section.offset > data.size || section.size > data.size.toLong() - section.offset) return ByteArray(0)
        return data.copyOfRange(section.offset.toInt(), (section.offset + section.size).toInt())
    }

    private fun extractStrings(bytes: ByteArray, base: Long, section: String, out: MutableList<StringInfo>) {
        var start = 0
        var i = 0
        while (i <= bytes.size) {
            if (i % STRING_SCAN_CHECK_EVERY == 0) checkCancelled()
            if (i == bytes.size || bytes[i] == 0.toByte()) {
                emitStringCandidate(bytes, start, i, base, section, out)
                start = i + 1
            }
            i++
        }
    }

    private fun emitStringCandidate(bytes: ByteArray, start: Int, end: Int, base: Long, section: String,
        out: MutableList<StringInfo>) {
        if (end - start < STR_MIN || end - start > STR_MAX || end - start > textBudget || out.size >= OUT_CAP) return
        val raw = bytes.copyOfRange(start, end)
        val text = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw))
                .toString()
        }.getOrNull() ?: return
        val clean = text.takeWhile {
            it == '\t' || it == '\n' || it == '\r' || !it.isISOControl()
        }.trimEnd()
        if (clean.length < 2) return
        val useful = clean.any {
            it.isLetterOrDigit() ||
                Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN
        }
        val mostlyText =
            clean.count { it == '\t' || it == '\n' || it == '\r' || !it.isISOControl() } >=
                clean.length
        if (useful && mostlyText) {
            textBudget -= raw.size
            out += StringInfo(base + start, clean.take(n = 1024), raw.size, section)
        }
    }

    private fun cstr(bytes: ByteArray, offset: Int): String {
        if (offset < 0 || offset >= bytes.size) return ""
        var end = offset
        val bound = min(bytes.size.toLong(), offset.toLong() + CSTR_MAX_BYTES).toInt()
        while (end < bound && bytes[end] != 0.toByte()) end++
        require(end < bound) { "ELF_NAME_UNTERMINATED_OR_TOO_LONG" }
        textBudget -= end - offset
        require(textBudget >= 0) { "ELF_TEXT_BUDGET_EXCEEDED" }
        return bytes.copyOfRange(offset, end).toString(Charsets.UTF_8)
    }

    private data class RawSection(
        val nameOffset: Int,
        val type: Long,
        val flags: Long,
        val addr: Long,
        val offset: Long,
        val size: Long,
        val link: Int,
        val info: Int,
        val addralign: Long,
        val entsize: Long
    ) {
        fun bytes(data: ByteArray): ByteArray {
            if (type == NOBITS || offset < 0 || size <= 0 || offset > data.size || size > data.size.toLong() - offset)
                return ByteArray(0)
            return data.copyOfRange(offset.toInt(), (offset + size).toInt())
        }
    }

    private class Reader(private val bytes: ByteArray, little: Boolean) {
        private val order = if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        fun u8(o: Int): Int = bytes[o].toInt() and U8_MASK
        fun u16(o: Int): Int = ByteBuffer.wrap(bytes, o, 2).order(order).short.toInt() and U16_MASK
        fun u32(o: Int): Long = ByteBuffer.wrap(bytes, o, ELF32_FIELD_BYTES).order(order).int.toLong() and U32_MASK
        fun s32(o: Int): Int = ByteBuffer.wrap(bytes, o, ELF32_FIELD_BYTES).order(order).int
        fun u64(o: Int): Long = ByteBuffer.wrap(bytes, o, ELF64_FIELD_BYTES).order(order).long
        fun s64(o: Int): Long = ByteBuffer.wrap(bytes, o, ELF64_FIELD_BYTES).order(order).long
    }
}
