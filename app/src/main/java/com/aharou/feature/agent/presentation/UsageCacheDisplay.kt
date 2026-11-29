package com.aharou.feature.agent.presentation

/** Whether a reported cached-token total covers every call in a period. */
data class UsageCacheDisplay(
    val cachedInputTokens: Long,
    val partialCoverage: PartialCoverage?
) {
    data class PartialCoverage(
        val reportedCalls: Int,
        val totalCalls: Int
    )
}

/** Null means there is no recorded cache value to display. */
fun buildUsageCacheDisplay(
    calls: Int,
    cacheUnreportedCalls: Int,
    cachedInputTokens: Long
): UsageCacheDisplay? {
    if (calls <= 0) return null
    val unreportedCalls = cacheUnreportedCalls.coerceIn(0, calls)
    val reportedCalls = calls - unreportedCalls
    if (reportedCalls == 0) return null

    return UsageCacheDisplay(
        cachedInputTokens = cachedInputTokens,
        partialCoverage = if (unreportedCalls == 0) null else
            UsageCacheDisplay.PartialCoverage(reportedCalls, calls)
    )
}
