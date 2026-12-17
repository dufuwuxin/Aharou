package com.aharou.core.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

/** Enforce readable foreground and action contrast for the only available light skin. */
class AppSkinContrastTest {

    private fun contrast(foreground: Color, background: Color): Float {
        val a = foreground.luminance() + 0.05f
        val b = background.luminance() + 0.05f
        return if (a > b) a / b else b / a
    }

    @Test
    fun everyAvailableSkinMeetsContrastFloor() {
        AppSkins.all.forEach { definition ->
            val skin = definition.tokens
            assertTrue(
                "${definition.id} 正文对比度不足：${contrast(skin.text, skin.pageBackground)}",
                contrast(skin.text, skin.pageBackground) >= 4.5f
            )
            assertTrue(
                "${definition.id} 次要文字对比度不足：${contrast(skin.textSecondary, skin.pageBackground)}",
                contrast(skin.textSecondary, skin.pageBackground) >= 4.5f
            )
            assertTrue(
                "${definition.id} 主按钮文字对比度不足：${contrast(skin.onPrimary, skin.primary)}",
                contrast(skin.onPrimary, skin.primary) >= 4.5f
            )
        }
    }

    @Test
    fun lightSkinKeepsSmallTextAndActionLabelsReadable() {
        val skin = AppSkins.Default.tokens
        listOf(skin.pageBackground, skin.card, skin.cardMuted).forEach { background ->
            assertTrue("Secondary text must meet 4.5:1", contrast(skin.textSecondary, background) >= 4.5f)
        }
        assertTrue("Action labels must meet 4.5:1", contrast(skin.onPrimary, skin.primary) >= 4.5f)
        assertTrue("Pressed action labels must meet 4.5:1", contrast(skin.onPrimary, skin.primaryPressed) >= 4.5f)
    }

    @Test
    fun onlyXiaochengIsAvailable() {
        assertTrue(AppSkins.all.map { it.id } == listOf("xiaocheng"))
        assertTrue(AppThemePreset.DEFAULT.id == "xiaocheng")
    }
}
