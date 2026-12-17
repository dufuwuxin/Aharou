package com.aharou.core.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs

private const val ACHROMATIC_EPSILON = 1e-6f
private const val LIGHTNESS_MIDPOINT = 0.5f
private const val HUE_SECTORS = 6f
private const val BLUE_OFFSET = 4f
private const val SECTOR_DEGREES = 60f
private const val FULL_CIRCLE = 360f
private const val CYAN_SECTOR = 3f
private const val BLUE_SECTOR = 4f
private const val MAGENTA_SECTOR = 5f

/** 一层投影：颜色 + 模糊半径 + Y 偏移，对应设计规范里的 box-shadow。 */
@Immutable
data class AppShadow(
    val color: Color,
    val blur: Dp,
    val offsetY: Dp = 2.dp
) {
    /** Compose 的 shadow 只接受 elevation，用模糊半径折半近似。 */
    val elevation: Dp get() = blur / 2
}

/**
 * 工作台唯一浅色皮肤的长相参数。
 *
 * 组件色值统一从这里读取；自定义聊天颜色另由聊天外观设置管理。
 */
@Immutable
data class AppSkinTokens(
    val primary: Color,
    val primaryPressed: Color,
    val primarySoft: Color,
    val primarySoftPressed: Color,
    val onPrimary: Color,
    val pageBackground: Color,
    val card: Color,
    val cardMuted: Color,
    val text: Color,
    val textSecondary: Color,
    val textDisabled: Color,
    val border: Color,
    val divider: Color,
    val success: Color,
    val successSoft: Color,
    val warning: Color,
    val warningSoft: Color,
    val danger: Color,
    val dangerSoft: Color,
    val shadow: AppShadow,
    val shadowHover: AppShadow,
    val glow: AppShadow,
    val ring: Color,
    val scrim: Color,
    val gradientStart: Color,
    val gradientEnd: Color,
    val radiusScale: Float = 1f
)

/** 供取色 UI 使用：HSL → Color。 */
fun colorFromHsl(hue: Float, saturation: Float, lightness: Float): Color =
    hslColor(hue, saturation, lightness)

/** 供取色 UI 使用：Color → HSL（色相 0~360，饱和度与明度 0~1）。 */
fun colorToHsl(color: Color): Triple<Float, Float, Float> =
    color.toHsl().let { Triple(it[0], it[1], it[2]) }

/** RGB → HSL（纯计算，不依赖 Android 框架，便于单测校验）。 */
private fun Color.toHsl(): FloatArray {
    val r = red
    val g = green
    val b = blue
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val lightness = (max + min) / 2f
    val delta = max - min
    if (delta < ACHROMATIC_EPSILON) return floatArrayOf(0f, 0f, lightness)
    val saturation = if (lightness > LIGHTNESS_MIDPOINT) delta / (2f - max - min) else delta / (max + min)
    val hue = when (max) {
        r -> (g - b) / delta + if (g < b) HUE_SECTORS else 0f
        g -> (b - r) / delta + 2f
        else -> (r - g) / delta + BLUE_OFFSET
    } * SECTOR_DEGREES
    return floatArrayOf(hue, saturation, lightness)
}

/** HSL → RGB。 */
private fun hslColor(hue: Float, saturation: Float, lightness: Float, alpha: Float = 1f): Color {
    val s = saturation.coerceIn(0f, 1f)
    val l = lightness.coerceIn(0f, 1f)
    val chroma = (1f - abs(2f * l - 1f)) * s
    val hp = (((hue % FULL_CIRCLE) + FULL_CIRCLE) % FULL_CIRCLE) / SECTOR_DEGREES
    val x = chroma * (1f - abs(hp % 2f - 1f))
    val (r1, g1, b1) = when {
        hp < 1f -> Triple(chroma, x, 0f)
        hp < 2f -> Triple(x, chroma, 0f)
        hp < CYAN_SECTOR -> Triple(0f, chroma, x)
        hp < BLUE_SECTOR -> Triple(0f, x, chroma)
        hp < MAGENTA_SECTOR -> Triple(x, 0f, chroma)
        else -> Triple(chroma, 0f, x)
    }
    val m = l - chroma / 2f
    return Color(
        red = (r1 + m).coerceIn(0f, 1f),
        green = (g1 + m).coerceIn(0f, 1f),
        blue = (b1 + m).coerceIn(0f, 1f),
        alpha = alpha.coerceIn(0f, 1f)
    )
}
