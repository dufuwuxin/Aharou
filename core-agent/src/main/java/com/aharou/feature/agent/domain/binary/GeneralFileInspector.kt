package com.aharou.feature.agent.domain.binary

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val MAX_FILE_ANALYSIS_QUERY_LENGTH = 256
private const val MIN_FILE_ANALYSIS_PAGE_SIZE = 1
private const val MAX_FILE_ANALYSIS_PAGE_SIZE = 100
private const val U8_MASK = 0xff
private const val HEADER_PREVIEW_BYTES = 32
private const val TEXT_CHARACTERS_PER_PAGE_ITEM = 256
private const val MAX_TEXT_PAGE_CHARACTERS = 16_384
private const val MAX_TEXT_PREVIEW_CHARACTERS = 4096
private const val DEX_VERSION_TERMINATOR_OFFSET = 7
private const val MIN_DEX_HEADER_BYTES = 8
private const val MIN_CLASS_HEADER_BYTES = 10
private const val CLASS_MAJOR_VERSION_OFFSET = 6
private const val MIN_JAVA_CLASS_MAJOR_VERSION = 45
private const val MAX_JAVA_CLASS_MAJOR_VERSION = 100
private const val U16_SIZE_BYTES = 2
private const val BYTE_1_OFFSET = 1
private const val BYTE_SHIFT = 8
private const val U32_SIZE_BYTES = 4
private const val U16_SHIFT_BITS = 16
private const val U32_SHIFT_BITS = 32
private const val U64_SIGNED_RANGE_LIMIT = 0x80000000L
private const val EOCD_SIZE_BYTES = 22
private const val ZIP_EOCD_SEARCH_MAX_BYTES = 65_557
private const val EOCD_DISK_AT = 4
private const val EOCD_CENTRAL_DISK_AT = 6
private const val EOCD_COUNT = 10
private const val EOCD_DIR_SIZE = 12
private const val EOCD_DIR = 16
private const val EOCD_COMMENT_AT = 20
private const val MAX_ENTRIES = 100_000
private const val ZIP64_LOCATOR_SIZE = 20
private const val ZIP64_EOCD_SIZE_BYTES = 56
private const val ZIP64_LOCATOR_EOCD_AT = 8
private const val ZIP64_LOC_DISK_AT = 4
private const val ZIP64_LOC_DISKS_AT = 16
private const val ZIP64_EOCD_DISK_AT = 16
private const val ZIP64_EOCD_CENTRAL_DISK_AT = 20
private const val ZIP64_COUNT_AT = 32
private const val ZIP64_SIZE_AT = 40
private const val ZIP64_DIR_AT = 48
private const val ZIP_CDIR_SIZE = 46
private const val NAME_LEN_AT = 28
private const val ZIP_FLAGS_OFFSET = 8
private const val EXTRA_LEN_AT = 30
private const val COMMENT_LEN_AT = 32
private const val MAX_ZIP_NAME_BYTES = 8192
private const val ZIP_UTF8_FLAG = 0x800
private const val METHOD = 10
private const val ZIP_CSIZE_AT = 20
private const val ZIP_USIZE_AT = 24
private const val MAX_ZIP_LISTED_NAME_BYTES = 48 * 1024
private const val ZIP64_U16_SENTINEL = 65535L
private const val U32_MAX = 0xffffffffL
private const val UTF8_CONTROL_CHARACTER_RATIO_DENOMINATOR = 20L
private const val UTF8_CONTROL_CHARACTER_EXCLUSIVE_BOUND = 32
private const val WEBP_CONTAINER_TYPE_OFFSET = 8

private const val ELF_SIGNATURE = "\u007fELF"
private const val PNG_SIGNATURE = "\u0089PNG\r\n\u001a\n"
private const val JPEG_SIGNATURE = "\u00ff\u00d8\u00ff"
private const val ZIP_LOCAL_FILE_HEADER_SIGNATURE = "PK\u0003\u0004"
private const val ZIP_END_OF_CENTRAL_DIRECTORY_SIGNATURE = "PK\u0005\u0006"
private const val ZIP_SPANNED_CENTRAL_DIRECTORY_SIGNATURE = "PK\u0007\u0008"
private const val JAVA_CLASS_OR_MACH_O_FAT_SIGNATURE = "\u00ca\u00fe\u00ba\u00be"
private const val MACH_O_32_LE_SIGNATURE = "\u00ce\u00fa\u00ed\u00fe"
private const val MACH_O_64_LE_SIGNATURE = "\u00cf\u00fa\u00ed\u00fe"
private const val MACH_O_32_BE_SIGNATURE = "\u00fe\u00ed\u00fa\u00ce"
private const val MACH_O_64_BE_SIGNATURE = "\u00fe\u00ed\u00fa\u00cf"
private const val OLE_COMPOUND_FILE_SIGNATURE = "\u00d0\u00cf\u0011\u00e0\u00a1\u00b1\u001a\u00e1"
private const val UTF16_LE_BOM = "\u00ff\u00fe"
private const val UTF16_BE_BOM = "\u00fe\u00ff"
private const val ZIP_EOCD_SIGNATURE = 0x06054b50L
private const val ZIP64_LOCATOR_SIG = 0x07064b50L
private const val ZIP64_EOCD_SIG = 0x06064b50L
private const val ZIP_CENTRAL_DIRECTORY_HEADER_SIGNATURE = 0x02014b50L

/** Generic bounded metadata. Archive analysis reads the central directory; never extracts or executes entries. */
object GeneralFileInspector {
    val ACTIONS = listOf("overview", "text", "archive")
    fun inspect(bytes: ByteArray, name: String = "", action: String = "overview", offset: Int = 0,
        limit: Int = 50, query: String = ""): JsonObject {
        require(bytes.size <= SomcpAnalyzer.MAX_BYTES) { "FILE_ANALYSIS_SIZE_LIMIT" }
        require(action in ACTIONS && offset >= 0 && limit in MIN_FILE_ANALYSIS_PAGE_SIZE..MAX_FILE_ANALYSIS_PAGE_SIZE &&
            query.length <= MAX_FILE_ANALYSIS_QUERY_LENGTH) {
            "FILE_ANALYSIS_ARGS_INVALID"
        }
        val format = detect(bytes, name)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it.toInt() and U8_MASK)
        }
        return buildJsonObject {
            put("engine", "Aharou-file-analysis"); put("format", format); put("action", action)
            put("size_bytes", bytes.size); put("sha256", hash); put("read_only", true)
            put("supported_analysis", when {
                format == "ELF" -> "ELF metadata; use elf_analyze for sections, symbols, dependencies and relocations"
                format.startsWith(
                    "ZIP"
                ) -> "Bounded central directory metadata; entries are never decompressed or extracted"
                format.startsWith("Text/") -> "Bounded UTF text preview with character offsets"
                else -> (
                    "Format identification, byte size, SHA-256 and bounded header " +
                    "bytes; deep parsing is unavailable"
                )
            })
            put(
                "header_hex",
                bytes.take(n = HEADER_PREVIEW_BYTES).joinToString(" ") { "%02x".format(it.toInt() and U8_MASK) }
            )
            when (action) {
                "text" -> {
                    require(format.startsWith("Text/")) { "FILE_TEXT_UNAVAILABLE" }
                    val text = decode(bytes, format)
                    val start = offset.coerceAtMost(text.length)
                    var end = minOf(
                        text.length.toLong(),
                        start.toLong() + minOf(limit * TEXT_CHARACTERS_PER_PAGE_ITEM, MAX_TEXT_PAGE_CHARACTERS)
                    ).toInt()
                    if (end < text.length && end > start && text[end - 1].isHighSurrogate()) end--
                    put("text", text.substring(start, end)); put("offset", start); put("total", text.length)
                    put("next_offset", if (end < text.length) JsonPrimitive(end) else JsonNull)
                }
                "archive" -> {
                    require(format.startsWith("ZIP")) { "FILE_ARCHIVE_UNAVAILABLE" }
                    put("archive", archive(bytes, offset, limit, query))
                }
                else -> if (format.startsWith("Text/")) {
                    val text = decode(bytes, format)
                    put("text_preview", text.take(n = MAX_TEXT_PREVIEW_CHARACTERS))
                    put("preview_truncated", text.length > MAX_TEXT_PREVIEW_CHARACTERS)
                }
            }
        }
    }

    fun detect(bytes: ByteArray, name: String = ""): String {
        fun starts(signature: String) = bytes.size >= signature.length && signature.indices.all {
            (bytes[it].toInt() and U8_MASK) == signature[it].code
        }
        fun ascii(
            at: Int,
            value: String
        ) = bytes.size >= at + value.length && value.indices.all {
            bytes[at + it].toInt() == value[it].code
        }
        return when {
            starts(ELF_SIGNATURE) -> "ELF"
            starts(PNG_SIGNATURE) -> "Image/PNG"
            starts(JPEG_SIGNATURE) -> "Image/JPEG"
            ascii(0, "GIF87a") || ascii(0, "GIF89a") -> "Image/GIF"
            ascii(0, "BM") -> "Image/BMP"
            ascii(0, "RIFF") && ascii(WEBP_CONTAINER_TYPE_OFFSET, "WEBP") -> "Image/WebP"
            ascii(0, "%PDF-") -> "PDF"
            starts(ZIP_LOCAL_FILE_HEADER_SIGNATURE) ||
                starts(ZIP_END_OF_CENTRAL_DIRECTORY_SIGNATURE) ||
                starts(ZIP_SPANNED_CENTRAL_DIRECTORY_SIGNATURE) -> when (
                name.substringAfterLast(
                    '.',
                    ""
                ).lowercase()
            ) {
                "apk" -> "ZIP/APK-candidate"; "jar" -> "ZIP/JAR-candidate"
                "docx", "xlsx", "pptx" -> "ZIP/Office-candidate"; else -> "ZIP"
            }
            ascii(0, "dex\n") && bytes.size >= MIN_DEX_HEADER_BYTES &&
                bytes[DEX_VERSION_TERMINATOR_OFFSET] == 0.toByte() -> "DEX"
            ascii(0, "SQLite format 3\u0000") -> "SQLite"
            starts(JAVA_CLASS_OR_MACH_O_FAT_SIGNATURE) -> if (bytes.size >= MIN_CLASS_HEADER_BYTES &&
                u16be(bytes, CLASS_MAJOR_VERSION_OFFSET) in
                MIN_JAVA_CLASS_MAJOR_VERSION..MAX_JAVA_CLASS_MAJOR_VERSION) "Java/class" else "Mach-O/FAT"
            starts(MACH_O_32_LE_SIGNATURE) || starts(MACH_O_64_LE_SIGNATURE) ||
                starts(MACH_O_32_BE_SIGNATURE) || starts(MACH_O_64_BE_SIGNATURE) -> "Mach-O"
            ascii(0, "MZ") -> "PE/DOS-candidate"
            starts(OLE_COMPOUND_FILE_SIGNATURE) -> "OLE/Compound"
            starts(UTF16_LE_BOM) -> "Text/UTF-16LE"
            starts(UTF16_BE_BOM) -> "Text/UTF-16BE"
            utf8(bytes) != null -> "Text/UTF-8"
            else -> "Binary/Unknown"
        }
    }

    private fun archive(bytes: ByteArray, offset: Int, limit: Int, query: String): JsonObject {
        fun u16(at: Int): Int { require(at >= 0 && at <= bytes.size - U16_SIZE_BYTES) { "ZIP_TRUNCATED" }
            return (bytes[at].toInt() and U8_MASK) or ((bytes[at + BYTE_1_OFFSET].toInt() and U8_MASK) shl BYTE_SHIFT) }
        fun u32(at: Int): Long = u16(at).toLong() or (u16(at + U16_SIZE_BYTES).toLong() shl U16_SHIFT_BITS)
        fun u64(at: Int): Long { val high = u32(at + U32_SIZE_BYTES); require(high <
            U64_SIGNED_RANGE_LIMIT) { "ZIP_RANGE_INVALID" }; return u32(at) or (high shl U32_SHIFT_BITS) }
        var eocd = bytes.size - EOCD_SIZE_BYTES; val lower = maxOf(0, bytes.size - ZIP_EOCD_SEARCH_MAX_BYTES)
        while (eocd >= lower && u32(eocd) != ZIP_EOCD_SIGNATURE) eocd--
        require(eocd >= lower && eocd >= 0) { "ZIP_DIRECTORY_MISSING" }
        require(
            u16(eocd + EOCD_DISK_AT) == 0 && u16(eocd + EOCD_CENTRAL_DISK_AT) == 0 &&
                eocd.toLong() + EOCD_SIZE_BYTES + u16(eocd + EOCD_COMMENT_AT) <= bytes.size
        ) {
            "ZIP_MULTIPART_OR_TRUNCATED"
        }
        var entries = u16(eocd + EOCD_COUNT).toLong();var size = u32(eocd + EOCD_DIR_SIZE);var at = u32(eocd + EOCD_DIR)
        if (entries == ZIP64_U16_SENTINEL || size == U32_MAX || at == U32_MAX) {
            val locator = eocd - ZIP64_LOCATOR_SIZE
            require(
                locator >= 0 && u32(locator) == ZIP64_LOCATOR_SIG &&
                    u32(locator + ZIP64_LOC_DISK_AT) == 0L && u32(locator + ZIP64_LOC_DISKS_AT) == 1L
            ) {
                "ZIP64_LOCATOR_INVALID"
            }
            val zip64 = u64(locator + ZIP64_LOCATOR_EOCD_AT)
            require(zip64 >= 0 && zip64 <= bytes.size - ZIP64_EOCD_SIZE_BYTES.toLong()) { "ZIP64_RANGE_INVALID" }
            val z = zip64.toInt()
            require(u32(z) == ZIP64_EOCD_SIG && u32(z + ZIP64_EOCD_DISK_AT) == 0L &&
                u32(z + ZIP64_EOCD_CENTRAL_DISK_AT) == 0L) { "ZIP64_HEADER_INVALID" }
            entries = u64(z + ZIP64_COUNT_AT); size = u64(z + ZIP64_SIZE_AT); at = u64(z + ZIP64_DIR_AT)
        }
        require(entries <= MAX_ENTRIES && at >= 0 && size >= 0 && at <= bytes.size && size <= bytes.size - at && at +
            size <= eocd) { "ZIP_DIRECTORY_RANGE_INVALID" }
        val directoryEnd = at + size; val result = mutableListOf<JsonElement>(); var matching = 0; var emittedBytes = 0
        repeat(entries.toInt()) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("file analysis cancelled")
            require(at <= directoryEnd - ZIP_CDIR_SIZE) { "ZIP_DIRECTORY_TRUNCATED" }
            val p = at.toInt(); require(u32(p) == ZIP_CENTRAL_DIRECTORY_HEADER_SIGNATURE) { "ZIP_ENTRY_INVALID" }
            val nameLen = u16(p + NAME_LEN_AT);val extra = u16(p + EXTRA_LEN_AT);val comment = u16(p + COMMENT_LEN_AT)
            val next = at + ZIP_CDIR_SIZE + nameLen + extra + comment
            require(nameLen <= MAX_ZIP_NAME_BYTES && next <= directoryEnd) { "ZIP_ENTRY_RANGE_INVALID" }
            val charset = if (u16(p + ZIP_FLAGS_OFFSET) and ZIP_UTF8_FLAG != 0) Charsets.UTF_8 else Charsets.ISO_8859_1
            val name = bytes.copyOfRange(p + ZIP_CDIR_SIZE, p + ZIP_CDIR_SIZE + nameLen).toString(charset)
            if (query.isEmpty() || name.contains(query, ignoreCase = true)) {
                if (matching >= offset && result.size < limit && emittedBytes + nameLen < MAX_ZIP_LISTED_NAME_BYTES) {
                    result += buildJsonObject {
                        put("name",name);put("directory",name.endsWith('/'));put("compression_method",u16(p+METHOD))
                        put("compressed_bytes",
                            if (u32(p + ZIP_CSIZE_AT) == U32_MAX) JsonNull else JsonPrimitive(u32(p + ZIP_CSIZE_AT)))
                        put("uncompressed_bytes",
                            if (u32(p + ZIP_USIZE_AT) == U32_MAX) JsonNull else JsonPrimitive(u32(p + ZIP_USIZE_AT)))
                    }; emittedBytes += nameLen
                }
                matching++
            }
            at = next }
        return buildJsonObject {
            put("items", JsonArray(result)); put("entries_in_archive", entries); put("matching_entries",
                matching); put("offset", offset)
            put("next_offset",
                if (offset.toLong() + result.size < matching) JsonPrimitive(offset + result.size) else JsonNull)
            put("method", "central directory only; no decompression or extraction")
        }
    }

    private fun u16be(b: ByteArray, at: Int) =
        ((b[at].toInt() and U8_MASK) shl BYTE_SHIFT) or
            (b[at + BYTE_1_OFFSET].toInt() and U8_MASK)
    private fun utf8(bytes: ByteArray): String? {
        if (bytes.any { it == 0.toByte() }) return null
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(
            CodingErrorAction.REPORT
        ).onUnmappableCharacter(CodingErrorAction.REPORT)
        return runCatching { decoder.decode(ByteBuffer.wrap(bytes)).toString() }.getOrNull()?.takeIf { value ->
            value.count { it.code < UTF8_CONTROL_CHARACTER_EXCLUSIVE_BOUND && it !in "\t\r\n" } *
                UTF8_CONTROL_CHARACTER_RATIO_DENOMINATOR <= value.length.coerceAtLeast(1)
        }
    }
    private fun decode(bytes: ByteArray, format: String): String = when (format) {
        "Text/UTF-16LE" -> bytes.toString(Charsets.UTF_16LE).removePrefix("\uFEFF")
        "Text/UTF-16BE" -> bytes.toString(Charsets.UTF_16BE).removePrefix("\uFEFF")
        else -> utf8(bytes).orEmpty().removePrefix("\uFEFF")
    }
}
