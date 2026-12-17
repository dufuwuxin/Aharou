package com.aharou.feature.agent.presentation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class UsageCacheDisplayTest {
    @Test
    fun `no calls leaves the cache total unavailable`() {
        assertNull(buildUsageCacheDisplay(calls = 0, cacheUnreportedCalls = 0, cachedInputTokens = 0L))
    }

    @Test
    fun `all calls unreported leaves the cache total unavailable`() {
        assertNull(buildUsageCacheDisplay(calls = 2, cacheUnreportedCalls = 2, cachedInputTokens = 0L))
    }

    @Test
    fun `a reported zero is a real cache total`() {
        val display = buildUsageCacheDisplay(calls = 1, cacheUnreportedCalls = 0, cachedInputTokens = 0L)

        assertNotNull(display)
        assertEquals(0L, display!!.cachedInputTokens)
        assertNull(display.partialCoverage)
    }

    @Test
    fun `mixed calls keep the reported total with partial coverage`() {
        val display = buildUsageCacheDisplay(calls = 2, cacheUnreportedCalls = 1, cachedInputTokens = 512L)

        assertNotNull(display)
        assertEquals(512L, display!!.cachedInputTokens)
        assertEquals(1, display.partialCoverage?.reportedCalls)
        assertEquals(2, display.partialCoverage?.totalCalls)
    }

    @Test
    fun `mixed calls keep reported zero with partial coverage`() {
        val display = buildUsageCacheDisplay(calls = 2, cacheUnreportedCalls = 1, cachedInputTokens = 0L)

        assertNotNull(display)
        assertEquals(0L, display!!.cachedInputTokens)
        assertEquals(1, display.partialCoverage?.reportedCalls)
        assertEquals(2, display.partialCoverage?.totalCalls)
    }

    @Test
    fun `fully reported totals have no partial coverage`() {
        val display = buildUsageCacheDisplay(calls = 2, cacheUnreportedCalls = 0, cachedInputTokens = 1024L)

        assertNotNull(display)
        assertEquals(1024L, display!!.cachedInputTokens)
        assertNull(display.partialCoverage)
    }
}
