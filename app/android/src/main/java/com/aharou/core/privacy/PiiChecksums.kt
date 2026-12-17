package com.aharou.core.privacy

/**
 * 18 位居民身份证的校验位（GB 11643）。
 *
 * 没有这一层，任何 18 位数字都会被当成身份证掩掉——订单号、雪花 id、时间戳拼起来的
 * 长串在对话里太常见，掩错了主人只会看到一个莫名其妙的占位符。
 */
internal fun chinaIdChecksumValid(id: String): Boolean {
    if (id.length != CHINA_ID_LENGTH) return false
    val digits = id.dropLast(1)
    return digits.all { it in '0'..'9' } &&
        id.last().uppercaseChar() == CHINA_ID_CHECK_CHARS[
            digits.indices.sumOf { (digits[it] - '0') * CHINA_ID_CHECK_WEIGHTS[it] } % CHINA_ID_CHECK_CHARS.length
        ]
}

/**
 * 银行卡 Luhn（mod 10）校验，允许 4 位一组的空格或连字符（`4111 1111 1111 1111`）。
 *
 * 校验和只挡掉约九成随机数字串，剩下那一成是这类规则的固有代价：13~19 位且校验和
 * 正确的数字，从形状上就无法与真卡号区分。
 */
internal fun luhnValid(number: String): Boolean {
    val digits = number.filter { it in '0'..'9' }
    if (digits.length !in LUHN_MIN_LENGTH..LUHN_MAX_LENGTH) return false
    var sum = 0
    var doubled = false
    for (i in digits.indices.reversed()) {
        var value = digits[i] - '0'
        if (doubled) {
            value *= 2
            if (value > DECIMAL_DIGIT_MAX) value -= LUHN_DOUBLE_SUBTRACTOR
        }
        sum += value
        doubled = !doubled
    }
    return sum % LUHN_MODULUS == 0
}

private const val CHINA_ID_LENGTH = 18
private const val CHINA_ID_CHECK_CHARS = "10X98765432"
private const val DECIMAL_DIGIT_MAX = 9
// GB 11643: the weight of each position is 2 raised to its distance from the check digit, modulo 11.
private val CHINA_ID_CHECK_WEIGHTS = IntArray(CHINA_ID_LENGTH - 1) { index ->
    (1 shl (CHINA_ID_LENGTH - 1 - index)) % CHINA_ID_CHECK_CHARS.length
}
private const val LUHN_MIN_LENGTH = 13
private const val LUHN_MAX_LENGTH = 19
private const val LUHN_DOUBLE_SUBTRACTOR = 9
private const val LUHN_MODULUS = 10
