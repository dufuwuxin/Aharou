package com.aharou.core.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp

private const val SURFACE_TEXT_MIX = 0.06f

/** Map the workbench skin tokens to Material and semantic color roles. */
fun AppSkinTokens.toThemeColors(): AppThemeColors =
    AppThemeColors(colorScheme = toColorScheme(), semanticColors = toSemanticColors())

private fun AppSkinTokens.toColorScheme(): ColorScheme =
    lightColorScheme().copy(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primarySoft,
        onPrimaryContainer = primary,
        secondary = gradientEnd,
        onSecondary = onPrimary,
        secondaryContainer = primarySoft,
        onSecondaryContainer = primary,
        tertiary = success,
        onTertiary = onPrimary,
        tertiaryContainer = successSoft,
        onTertiaryContainer = success,
        background = pageBackground,
        onBackground = text,
        surface = card,
        onSurface = text,
        surfaceVariant = cardMuted,
        onSurfaceVariant = textSecondary,
        surfaceTint = Color.Transparent,
        surfaceContainerLowest = card,
        surfaceContainerLow = pageBackground,
        surfaceContainer = pageBackground,
        surfaceContainerHigh = cardMuted,
        surfaceContainerHighest = lerp(cardMuted, text, SURFACE_TEXT_MIX),
        surfaceBright = card,
        surfaceDim = cardMuted,
        inverseSurface = text,
        inverseOnSurface = card,
        outline = border,
        outlineVariant = divider,
        error = danger,
        onError = onPrimary,
        errorContainer = dangerSoft,
        onErrorContainer = danger,
        scrim = scrim
    )

private fun AppSkinTokens.toSemanticColors(): AppSemanticColors =
    AppSemanticColors(
        success = success,
        onSuccess = onPrimary,
        successContainer = successSoft,
        onSuccessContainer = success,
        warning = warning,
        onWarning = onPrimary,
        warningContainer = warningSoft,
        onWarningContainer = warning,
        info = gradientEnd,
        onInfo = onPrimary,
        infoContainer = primarySoft,
        onInfoContainer = primary,
        diffAdd = success,
        diffAddBg = success.copy(alpha = 0.15f),
        diffRemove = danger,
        diffRemoveBg = danger.copy(alpha = 0.15f),
        subtleText = textSecondary,
        subtleBorder = divider,
        cardSurface = card,
        pageBackground = pageBackground,
        mutedSurface = cardMuted,
        capsuleSurface = cardMuted,
        buttonMutedBg = cardMuted
    )
