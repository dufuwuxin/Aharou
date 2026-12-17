package com.aharou.core.theme

import androidx.annotation.StringRes
import androidx.compose.material3.ColorScheme

data class AppThemeColors(
    val colorScheme: ColorScheme,
    val semanticColors: AppSemanticColors
)

data class AppThemePreset(
    val id: String,
    @param:StringRes val nameRes: Int,
    val lightSkin: AppSkinTokens,
    val light: AppThemeColors
) {
    companion object {
        val DEFAULT: AppThemePreset = AppThemePreset(
            id = AppSkins.Xiaocheng.id,
            nameRes = AppSkins.Xiaocheng.nameRes,
            lightSkin = AppSkins.Xiaocheng.tokens,
            light = AppSkins.Xiaocheng.tokens.toThemeColors()
        )
    }
}
