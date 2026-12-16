package com.aharou.core.soul

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SoulIconTest {
    @Test
    fun defaultPresentationKeepsRangeEdgesAndGaps() {
        listOf("⌚", "⌛", "♈", "♓", "✨", "\uD83C\uDC04", "\uD83E\uDEFF").forEach {
            assertTrue(it, SoulIcon.isEmojiGlyph(it))
        }
        listOf("", "\u2319", "\u231C", "⬅", "1", "#", "*", "\uD83C\uDC03", "\uD83E\uDF00").forEach {
            assertFalse(it, SoulIcon.isEmojiGlyph(it))
        }
    }

    @Test
    fun pairedIndicatorsFormOneFlagAndLeaveAnOddIndicatorAlone() {
        assertEquals(listOf("🇦🇿", "🇦"), SoulIcon.graphemeClusters("🇦🇿🇦"))
        assertFalse(SoulIcon.isEmojiGlyph("🇦"))
        assertFalse(SoulIcon.isEmojiGlyph("🇿"))
        assertEquals("🇦🇿", SoulIcon.normalizeEmojiInput("🇦🇿🇦"))
    }

    @Test
    fun selectorsAndKeycapsDistinguishTextFromEmoji() {
        assertFalse(SoulIcon.isEmojiGlyph("⬅\uFE0E"))
        assertTrue(SoulIcon.isEmojiGlyph("⬅\uFE0F"))
        assertEquals("1\u20E3", SoulIcon.normalizeEmojiInput("✨1\u20E3*"))
        assertEquals("#\uFE0F\u20E3", SoulIcon.normalizeEmojiInput("#\uFE0F\u20E3"))
    }

    @Test
    fun modifiersStayWithTheJoinedBaseAndLastGlyphWins() {
        val joined = "👩🏽\u200D💻"
        val tagged = "🏴\uDB40\uDC20\uDB40\uDC7F"
        assertEquals(listOf("a\u0300\u036F", tagged, joined), SoulIcon.graphemeClusters("a\u0300\u036F$tagged$joined"))
        assertEquals(joined, SoulIcon.normalizeEmojiInput("$tagged${joined}x\u200D"))
    }
}
