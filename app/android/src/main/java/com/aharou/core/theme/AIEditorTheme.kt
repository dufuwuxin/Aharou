package com.aharou.core.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private const val RADIUS_XS = 4f
private const val RADIUS_SM = 8f
private const val RADIUS_MD = 10f
private const val RADIUS_MD_LARGE = 12f
private const val RADIUS_LG = 14f
private const val RADIUS_XL = 16f

object Spacing {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 24.dp
    val xxl = 32.dp
}

/** 圆角档位集合。圆角是皮肤的性格参数，整套一起平移，禁止与别的皮肤混搭。 */
data class AppRadiusSet(
    val xs: Dp,
    val sm: Dp,
    val md: Dp,
    val mdLarge: Dp,
    val lg: Dp,
    val xl: Dp
) {
    companion object {
        /** 规范工作台基准（8 / 12 / 16）折算到本项目既有档位后的取值。 */
        val Base = AppRadiusSet(
            xs = 4.dp,
            sm = 8.dp,
            md = 10.dp,
            mdLarge = 12.dp,
            lg = 14.dp,
            xl = 16.dp
        )

        fun scaled(scale: Float): AppRadiusSet {
            if (scale == 1f) return Base
            fun step(value: Float) = (value * scale).dp
            return AppRadiusSet(
                xs = step(RADIUS_XS),
                sm = step(RADIUS_SM),
                md = step(RADIUS_MD),
                mdLarge = step(RADIUS_MD_LARGE),
                lg = step(RADIUS_LG),
                xl = step(RADIUS_XL)
            )
        }
    }
}

val LocalAppRadius = staticCompositionLocalOf { AppRadiusSet.Base }

/** 圆角随当前皮肤缩放；pill 是完整胶囊，不参与缩放。 */
object Radius {
    val xs: Dp
        @Composable @ReadOnlyComposable get() = LocalAppRadius.current.xs
    val sm: Dp
        @Composable @ReadOnlyComposable get() = LocalAppRadius.current.sm
    val md: Dp
        @Composable @ReadOnlyComposable get() = LocalAppRadius.current.md
    val mdLarge: Dp
        @Composable @ReadOnlyComposable get() = LocalAppRadius.current.mdLarge
    val lg: Dp
        @Composable @ReadOnlyComposable get() = LocalAppRadius.current.lg
    val xl: Dp
        @Composable @ReadOnlyComposable get() = LocalAppRadius.current.xl
    val pill: Dp get() = 999.dp
}

object Brand {
    val Blue = Color(color = 0xFF245B49)
    val Sky = Color(color = 0xFF56756A)
    val IconGray = Color(color = 0xFF647067)
    val Orange = Color(color = 0xFFD17624)
}

/** 全局统一语义色彩，解决业务代码私自 hardcode 颜色问题。 */
data class AppSemanticColors(
    val success: Color,
    val onSuccess: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    val warning: Color,
    val onWarning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
    val info: Color,
    val onInfo: Color,
    val infoContainer: Color,
    val onInfoContainer: Color,
    val diffAdd: Color,
    val diffAddBg: Color,
    val diffRemove: Color,
    val diffRemoveBg: Color,
    val subtleText: Color,
    val subtleBorder: Color,
    val cardSurface: Color,
    val pageBackground: Color,
    val mutedSurface: Color,
    val capsuleSurface: Color,
    val buttonMutedBg: Color
)

val LightSemanticColors = AppSemanticColors(
    success = Color(color = 0xFF286A4C),
    onSuccess = Color(color = 0xFFFFFFFF),
    successContainer = Color(color = 0xFFE2F1E8),
    onSuccessContainer = Color(color = 0xFF1D533A),
    warning = Color(color = 0xFF925C0A),
    onWarning = Color(color = 0xFFFFFFFF),
    warningContainer = Color(color = 0xFFFFF3D8),
    onWarningContainer = Color(color = 0xFF734600),
    info = Color(color = 0xFF245B49),
    onInfo = Color(color = 0xFFFFFFFF),
    infoContainer = Color(color = 0xFFE8F1EB),
    onInfoContainer = Color(color = 0xFF1B4B3D),
    diffAdd = Color(color = 0xFF286A4C),
    diffAddBg = Color(color = 0x26286A4C),
    diffRemove = Color(color = 0xFFB3261E),
    diffRemoveBg = Color(color = 0x26B3261E),
    subtleText = Color(color = 0xFF526057),
    subtleBorder = Color(color = 0xFFD7E0D9),
    cardSurface = Color(color = 0xFFFFFFFF),
    pageBackground = Color(color = 0xFFF6F8F5),
    mutedSurface = Color(color = 0xFFEEF2EF),
    capsuleSurface = Color(color = 0xFFE8F1EB),
    buttonMutedBg = Color(color = 0xFFEEF2EF)
)

val LocalAppSemanticColors = staticCompositionLocalOf { LightSemanticColors }

val MaterialTheme.semanticColors: AppSemanticColors
    @Composable
    @ReadOnlyComposable
    get() = LocalAppSemanticColors.current

/** 当前皮肤的长相参数，供需要 token 原值（光晕、渐变、投影）的组件直接取用。 */
val LocalAppSkin = staticCompositionLocalOf { AppSkins.Default.tokens }

val MaterialTheme.appSkin: AppSkinTokens
    @Composable
    @ReadOnlyComposable
    get() = LocalAppSkin.current

/** Git 模块统一 8 色泳道调色板 */
object GitLanePalette {
    val colors = listOf(
        Color(color = 0xFF245B49),
        Color(color = 0xFF477763),
        Color(color = 0xFF718D7C),
        Color(color = 0xFF9B6F3D),
        Color(color = 0xFFAE5346),
        Color(color = 0xFF5B7282),
        Color(color = 0xFF9B836A),
        Color(color = 0xFF6A786F)
    )
}

/** Git 状态徽章统一色彩映射 */
object GitStatusColors {
    val Added = Color(color = 0xFF286A4C)
    val Modified = Color(color = 0xFF925C0A)
    val Deleted = Color(color = 0xFFB3261E)
    val Renamed = Color(color = 0xFF477763)
    val Untracked = Color(color = 0xFF808C83)
    val Conflict = Color(color = 0xFF8D3E35)
    val TypeChanged = Color(color = 0xFF56756A)
    val Default = Color(color = 0xFF647067)
}

/** 日志级别统一色彩映射 */
object LogLevelColors {
    val Verbose = Color(color = 0xFF94A3B8)
    val Debug = Color(color = 0xFF3B82F6)
    val Info = Color(color = 0xFF22C55E)
    val Warn = Color(color = 0xFFF59E0B)
    val Error = Color(color = 0xFFEF4444)
    val None = Color(color = 0xFF64748B)
}

/** Token / 统计图表统一调色板 */
object TokenStatsPalette {
    val Input = Color(color = 0xFF3B82F6)
    val Output = Color(color = 0xFFF59E0B)
    val Cache = Color(color = 0xFF8B5CF6)
    val Error = Color(color = 0xFFEF4444)
    val Cancelled = Color(color = 0xFF94A3B8)
    val Progress = Color(color = 0xFF22C55E)
}

/** 存储空间页各占用分类的色标（堆叠条与行前色点共用）。 */
object StorageUsagePalette {
    val Chat = Color(color = 0xFF3B82F6)
    val Container = Color(color = 0xFF8B5CF6)
    val ContainerImages = Color(color = 0xFFA78BFA)
    val Workspaces = Color(color = 0xFF22C55E)
    val AiConfig = Color(color = 0xFF14B8A6)
    val OcrTessdata = Color(color = 0xFF0EA5E9)
    val PetAssets = Color(color = 0xFFF43F5E)
    val Checkpoints = Color(color = 0xFFF59E0B)
    val Logs = Color(color = 0xFFF97316)
    val Caches = Color(color = 0xFF94A3B8)
    val OtherData = Color(color = 0xFFCBD5E1)
    val Apk = Color(color = 0xFF64748B)
}

private val AppTypography = Typography().run {
    copy(
        headlineSmall = headlineSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        titleLarge = titleLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        titleMedium = titleMedium.copy(fontWeight = FontWeight.SemiBold),
        bodyLarge = bodyLarge.copy(lineHeight = 24.sp),
        bodyMedium = bodyMedium.copy(lineHeight = 21.sp),
        labelLarge = labelLarge.copy(fontWeight = FontWeight.Medium, letterSpacing = 0.sp)
    )
}

/**
 */
@Composable
fun AIEditorTheme(
    content: @Composable () -> Unit
) {
    val preset = AppThemePreset.DEFAULT
    val themeColors = preset.light
    val skin = preset.lightSkin
    val radius = remember(skin) { AppRadiusSet.scaled(skin.radiusScale) }
    val motion = rememberAppMotion()

    CompositionLocalProvider(
        LocalAppSemanticColors provides themeColors.semanticColors,
        LocalAppSkin provides skin,
        LocalAppRadius provides radius,
        LocalAppMotion provides motion
    ) {
        MaterialTheme(
            colorScheme = themeColors.colorScheme,
            typography = AppTypography,
            content = content
        )
    }
}
