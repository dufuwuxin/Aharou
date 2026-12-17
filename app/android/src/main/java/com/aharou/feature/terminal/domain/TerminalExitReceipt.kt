package com.aharou.feature.terminal.domain

private const val MAX_RECEIPT_DISTANCE = 1000
private const val MAX_EXIT_STATUS = 255

internal fun terminalReceiptExitCode(output: String, token: String?): Int? {
    if (token.isNullOrBlank()) return null
    val prefix = "[aharou-exit:$token:"
    val tail = output
    val at = tail.lastIndexOf(prefix)
    if (at < maxOf(0,
        output.length - MAX_RECEIPT_DISTANCE) || at > 0 && tail[at - 1] != '\n' && tail[at - 1] != '\r') return null
    val end = tail.indexOf(']', at + prefix.length)
    if (end < 0) return null
    val code = tail.substring(at + prefix.length, end).toIntOrNull()?.takeIf { it in 0..MAX_EXIT_STATUS } ?: return null
    if (end + 1 < tail.length && tail[end + 1] != '\r' && tail[end + 1] != '\n') return null
    return code
}
