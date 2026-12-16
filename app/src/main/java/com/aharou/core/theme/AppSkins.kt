package com.aharou.core.theme

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.aharou.R

/** 一套皮肤的定义：身份 + 自带明暗 + 长相参数。 */
@Immutable
data class AppSkinDefinition(
    val id: String,
    @param:StringRes val nameRes: Int,
    val tokens: AppSkinTokens
)

/** Persisted identity stays stable when the visual palette changes. */
object AppSkins {
    val Xiaocheng = AppSkinDefinition(
        id = "xiaocheng",
        nameRes = R.string.skin_xiaocheng,
        tokens = AppSkinTokens(
            primary = Color(color = 0xFF245B49),
            primaryPressed = Color(color = 0xFF1A4638),
            primarySoft = Color(color = 0xFFE8F1EB),
            primarySoftPressed = Color(color = 0xFFD5E5DA),
            onPrimary = Color(color = 0xFFFFFFFF),
            pageBackground = Color(color = 0xFFF6F8F5),
            card = Color(color = 0xFFFFFFFF),
            cardMuted = Color(color = 0xFFEEF2EF),
            text = Color(color = 0xFF202522),
            textSecondary = Color(color = 0xFF526057),
            textDisabled = Color(color = 0xFF808C83),
            border = Color(color = 0xFFD7E0D9),
            divider = Color(color = 0xFFE5EBE6),
            success = Color(color = 0xFF286A4C),
            successSoft = Color(color = 0xFFE2F1E8),
            warning = Color(color = 0xFF925C0A),
            warningSoft = Color(color = 0xFFFFF3D8),
            danger = Color(color = 0xFFB3261E),
            dangerSoft = Color(color = 0xFFFCE8E6),
            shadow = AppShadow(Color(color = 0x0A16221A), 6.dp, 1.dp),
            shadowHover = AppShadow(Color(color = 0x1416221A), 10.dp, 2.dp),
            glow = AppShadow(Color(color = 0x00245B49), 0.dp, 0.dp),
            ring = Color(color = 0xFF245B49),
            scrim = Color(color = 0x73202522),
            gradientStart = Color(color = 0xFF245B49),
            gradientEnd = Color(color = 0xFF245B49),
            radiusScale = 1.0f
        )
    )

    val all: List<AppSkinDefinition> = listOf(Xiaocheng)
    val Default: AppSkinDefinition = Xiaocheng
}
