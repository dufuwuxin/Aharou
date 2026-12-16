package com.aharou.core.privacy

import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicReference

private const val MIN_MASK_LENGTH = 8
private const val HEX_RADIX = 16
private const val BYTE_MASK = 0xFF
private const val NIBBLE_BITS = 4
private const val MIN_SECRET_LENGTH = 8

/**
 * 出站脱敏 + 入站回填。
 *
 * 出站把凭据换成 `{{SECRET_xxxxxxxx}}`，入站再换回真值：供应商全程拿不到原文，
 * 主人读到的回复仍是原文。真值只活在本实例的内存映射里，不落盘、不进日志。
 *
 * 占位符由真值的 SHA-256 派生，因此同一真值在同一个实例里永远是同一个占位符。这不是
 * 为了好看——多轮对话会把同一份历史反复重发给供应商，占位符一变 prompt cache 立即全失效，
 * 带 thinking 签名的模型还会因为签名与正文不匹配直接报错。
 *
 * 线程安全用「不可变快照 + CAS」而不是 Mutex：[mask] / [restore] 是普通函数，会被多个
 * 协程直接调用，没有 suspend 上下文让 Mutex 用。每次注册都整份换掉一个不可变 Map，
 * 读路径完全无锁；拷贝成本与已登记条数成正比，正常几条到几十条可以忽略，一次粘贴上万条
 * 凭据时会到几百毫秒级（实测 1MB 含 1.2 万条约 0.6s）。
 *
 * 接线约定（调用方必读）：
 * - 同一出站请求及其回填共用一个实例；映射只用于该请求，不共享给其它会话；
 * - [mask] 在请求体序列化之前调，正文、工具调用参数、工具结果都要过一遍；
 * - [restore] 仅拼接同一条文本流，结束时调 [flush]；完整正文和工具参数用
 *   [restoreComplete]，避免它们与被切开的流式占位符串在一起。
 */
class OutboundMasker private constructor(private val rules: List<MaskingRule>) {

    private val state = AtomicReference(MaskState.EMPTY)

    /** 被切在占位符中间时留下的那半截，等下一段到达再一起换。 */
    private val pending = AtomicReference("")

    fun mask(text: String): String {
        if (text.isEmpty()) return text
        var out = text
        for (rule in rules) {
            if (!rule.enabled) continue
            out = buildString {
                var from = 0
                PLACEHOLDER.findAll(out).forEach { placeholder ->
                    append(rule.regex.replace(out.substring(from, placeholder.range.first)) { replaceMatch(rule, it) })
                    append(placeholder.value)
                    from = placeholder.range.last + 1
                }
                append(rule.regex.replace(out.substring(from)) { replaceMatch(rule, it) })
            }
        }
        return maskKnown(out)
    }

    internal fun maskField(name: String, value: String): String {
        if (PLACEHOLDER.matches(value)) return value
        val normalizedName = CAMEL_CASE_BOUNDARY.replace(name) {
            "${it.groupValues[1]} ${it.groupValues[2]}"
        }
        val words = FIELD_NAME_SEPARATOR.split(normalizedName)
            .filter { it.isNotEmpty() }
            .map { it.lowercase() }
        val namedSecret = words.none { it in NON_SECRET_FIELD_WORDS } && (
            words.any { it in SECRET_FIELD_WORDS } ||
                ("key" in words && words.any { it in SECRET_KEY_PREFIXES }) || "apikey" in words
            )
        return if (!namedSecret || value.isEmpty() || value.firstOrNull()?.let { it in VARIABLE_START } == true ||
            value.trim('*', 'x', 'X', '.').isEmpty() || isIsoTimestamp(value)
        ) mask(value) else placeholderFor(value)
    }

    private fun isIsoTimestamp(value: String): Boolean {
        if (!ISO_TIMESTAMP.matches(value)) return false
        val normalized = value.replace('t', 'T').replace('z', 'Z')
        return runCatching { OffsetDateTime.parse(normalized, DateTimeFormatter.ISO_DATE_TIME) }.isSuccess ||
            runCatching { LocalDateTime.parse(normalized, DateTimeFormatter.ISO_DATE_TIME) }.isSuccess
    }

    private fun maskKnown(text: String): String {
        val snapshot = state.get()
        val known = snapshot.knownValuesByPrefix
        if (known.isEmpty()) return text
        fun replace(part: String) = buildString {
            var at = 0
            while (at < part.length) {
                if (at + MIN_MASK_LENGTH > part.length) { append(part.substring(at)); break }
                val match = known[part.substring(at, endIndex = at + 8)]?.firstOrNull { part.startsWith(it.first, at) }
                if (match == null) append(part[at++])
                else { append(PREFIX + match.second + SUFFIX); at += match.first.length }
            }
        }
        return buildString {
            var from = 0
            PLACEHOLDER.findAll(text).forEach { placeholder ->
                append(replace(text.substring(from, placeholder.range.first)))
                append(placeholder.value)
                from = placeholder.range.last + 1
            }
            append(replace(text.substring(from)))
        }
    }

    fun restoreComplete(text: String): String {
        val snapshot = state.get()
        return PLACEHOLDER.replace(text) { match ->
            snapshot.valueOf(match.groupValues[1].lowercase()) ?: match.value
        }
    }

    fun restore(text: String): String {
        while (true) {
            val carried = pending.get()
            if (carried.isEmpty() && text.isEmpty()) return text
            val replaced = restoreComplete(carried + text)
            val tailLength = partialTailLength(replaced)
            if (pending.compareAndSet(carried, replaced.takeLast(tailLength))) {
                return replaced.dropLast(tailLength)
            }
        }
    }

    /** 流结束时把 [restore] 掐住的尾巴吐出来；没有待处理内容时返回空串。 */
    fun flush(): String {
        while (true) {
            val carried = pending.get()
            if (carried.isEmpty()) return ""
            if (pending.compareAndSet(carried, "")) return carried
        }
    }

    /** 已登记的不同真值个数（不是掩码出现次数），用于面板与日志观察拦截量。 */
    fun maskedCount(): Int = state.get().size

    fun clear() {
        state.set(MaskState.EMPTY)
        pending.set("")
    }

    private fun replaceMatch(rule: MaskingRule, match: MatchResult): String {
        val value = if (rule.valueGroup == 0) {
            match.value
        } else {
            match.groupValues.getOrNull(rule.valueGroup).orEmpty()
        }
        if (value.isEmpty()) return match.value
        if (rule.validator?.invoke(value) == false) return match.value
        val placeholder = placeholderFor(value)
        if (rule.valueGroup == 0) return placeholder
        val group = match.groups[rule.valueGroup] ?: return match.value
        val offset = group.range.first - match.range.first
        return match.value.substring(0, offset) + placeholder + match.value.substring(offset + value.length)
    }

    private fun placeholderFor(value: String): String {
        while (true) {
            val snapshot = state.get()
            snapshot.idOf(value)?.let { return PREFIX + it + SUFFIX }
            val id = freshId(value, snapshot)
            if (state.compareAndSet(snapshot, snapshot.with(value, id))) {
                return PREFIX + id + SUFFIX
            }
        }
    }

    /**
     * 取一个尚未被别的真值占用的短 id。8 位十六进制是 32 bit，撞车概率约四十亿分之一；
     * 真撞上了就加宽到 12/16 位——已有的占位符不受影响，同一真值的 id 仍然恒定。
     */
    private fun freshId(value: String, snapshot: MaskState): String {
        val digest = sha256Hex(value)
        for (length in ID_LENGTHS) {
            val id = digest.take(length)
            if (snapshot.valueOf(id).let { it == null || it == value }) return id
        }
        var salt = 0
        while (true) {
            val id = digest.take(n = 12) + (salt++).toString(HEX_RADIX)
            if (snapshot.valueOf(id).let { it == null || it == value }) return id
        }
    }

    /**
     * 结尾是否是「还没收全的占位符」，返回要掐住的后缀长度。
     *
     * 流式增量会把 `{{SECRET_ab12cd34}}` 切在任意位置，不掐住尾巴的话前半段会原样
     * 漏给用户，后半段到齐时已经拼不回来了。只认 `{{SECRET_` + 十六进制这个形态，
     * 正文里普通的 `{{模板变量}}`、未闭合的 `{{ARG` 都不会被误扣。
     */
    private fun partialTailLength(text: String): Int {
        val longest = PREFIX.length + MAX_ID_LENGTH + SUFFIX.length
        val from = maxOf(0, text.length - longest)
        // 从最左边的 '{' 开始找：{ { 被切成两段时，只看右边那个会把第一个花括弧提前吐出去，
        // 占位符就再也拼不回来了。
        for (i in from until text.length) {
            if (text[i] != '{') continue
            val tail = text.substring(i)
            if (PLACEHOLDER.matches(tail)) continue
            if (isPlaceholderPrefix(tail)) return tail.length
        }
        return 0
    }

    private fun isPlaceholderPrefix(tail: String): Boolean {
        if (PREFIX.startsWith(tail)) return true
        if (!tail.startsWith(PREFIX)) return false
        var body = tail.substring(PREFIX.length)
        var braces = 0
        while (body.endsWith("}")) {
            body = body.dropLast(1)
            braces++
        }
        return braces <= SUFFIX.length &&
            body.length <= MAX_ID_LENGTH &&
            body.all { isHexDigit(it) }
    }

    private fun isHexDigit(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun sha256Hex(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val v = byte.toInt() and BYTE_MASK
            out.append(HEX_DIGITS[v ushr NIBBLE_BITS]).append(HEX_DIGITS[v and 0x0F])
        }
        return out.toString()
    }

    companion object {
        fun create(rules: List<MaskingRule> = MaskingRules.defaultRules()): OutboundMasker =
            OutboundMasker(rules)

        private const val PREFIX = "{{SECRET_"
        private const val SUFFIX = "}}"
        private const val MAX_ID_LENGTH = 16
        private const val HEX_DIGITS = "0123456789abcdef"
        private val ID_LENGTHS = intArrayOf(8, 12, MAX_ID_LENGTH)
        private val PLACEHOLDER = Regex("\\{\\{SECRET_([0-9a-fA-F]{8,16})\\}\\}")
        private val CAMEL_CASE_BOUNDARY = Regex("([a-z0-9])([A-Z])")
        private val FIELD_NAME_SEPARATOR = Regex("[^A-Za-z0-9]+")
        private val SECRET_FIELD_WORDS = setOf(
            "pass", "password", "passwd", "passphrase", "secret", "token", "credential", "authorization"
        )
        private val SECRET_KEY_PREFIXES = setOf("api", "access", "private", "priv")
        private val NON_SECRET_FIELD_WORDS = setOf("count", "counts")
        private val VARIABLE_START = setOf('$', '%', '{', '<', '[', '*')
        private val ISO_TIMESTAMP =
            Regex(
                """^\d{4}-\d{1,2}-\d{1,2}[Tt]\d{1,2}(?::\d{1,2}){0,2}(?:\.\d+)?(?:[Zz]|[+-]\d{2}:?\d{2})?$"""
            )
    }
}

/** 不可变快照：读路径直接读，写路径整份替换，靠 CAS 保证不丢更新。 */
private class MaskState(
    private val valueToId: Map<String, String>,
    private val idToValue: Map<String, String>,
) {
    val size: Int get() = idToValue.size
    val knownValuesByPrefix: Map<String, List<Pair<String, String>>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        valueToId.entries.filter { it.key.length >= MIN_SECRET_LENGTH }.sortedByDescending { it.key.length }
            .groupBy({ it.key.take(n = 8) }, { it.key to it.value })
    }

    fun idOf(value: String): String? = valueToId[value]

    fun valueOf(id: String): String? = idToValue[id]

    fun with(value: String, id: String): MaskState =
        MaskState(valueToId + (value to id), idToValue + (id to value))

    companion object {
        val EMPTY = MaskState(emptyMap(), emptyMap())
    }
}
