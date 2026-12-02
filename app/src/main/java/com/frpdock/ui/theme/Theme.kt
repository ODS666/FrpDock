package com.frpdock.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 设计令牌（照 05 分册 §9.1 与 preview/ui-demo.html 对齐）。
 *
 * 三个刻意的选择：
 * 1. 单一青灰主色，不接 Material You 动态取色——动态色会让状态色对比度随壁纸漂移，
 *    无法保证 WCAG ≥4.5:1。
 * 2. 状态不只靠颜色：形状 + 中文词 + 色相三重编码，色盲用户可辨。
 * 3. 卡片圆角 10dp（不是 Material 默认的 12），间距只用 4/8/12/16/24/32。
 */
@Immutable
data class FrpPalette(
    val bg: Color,
    val surface: Color,
    val surfaceVar: Color,
    val onSurface: Color,
    val onSurfaceVar: Color,
    val faint: Color,
    val primary: Color,
    val onPrimary: Color,
    val online: Color,
    val warn: Color,
    val error: Color,
    val border: Color,
)

private val LightPalette = FrpPalette(
    bg = Color(0xFFFAFAFA),
    surface = Color(0xFFFFFFFF),
    surfaceVar = Color(0xFFF1F2F4),
    onSurface = Color(0xFF1A1D21),
    onSurfaceVar = Color(0xFF3C4249),
    faint = Color(0xFF5F6672),
    primary = Color(0xFF20658F),
    onPrimary = Color(0xFFFFFFFF),
    online = Color(0xFF146C43),
    warn = Color(0xFF8A5A00),
    error = Color(0xFFB3261E),
    border = Color(0xFFDDE0E4),
)

private val DarkPalette = FrpPalette(
    bg = Color(0xFF12151A),
    surface = Color(0xFF1B1F26),
    surfaceVar = Color(0xFF232830),
    onSurface = Color(0xFFE6E8EB),
    onSurfaceVar = Color(0xFFA8AEB8),
    faint = Color(0xFFA8AEB8),
    primary = Color(0xFF7FB2D9),
    onPrimary = Color(0xFF04263A),
    online = Color(0xFF4ADE80),
    warn = Color(0xFFF5B942),
    error = Color(0xFFFF6B6B),
    border = Color(0xFF2F343D),
)

val LocalPalette = staticCompositionLocalOf { LightPalette }

/** 数字用等宽，避免状态与端口在列表里跳动。 */
val MonoDigits = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp)

private val AppTypography = Typography(
    titleLarge = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium),
    bodyMedium = TextStyle(fontSize = 14.sp),
    bodySmall = TextStyle(fontSize = 12.sp),
    labelSmall = TextStyle(fontSize = 11.sp, letterSpacing = 0.3.sp),
)

val CardCorner = 10.dp
val ScreenPadding = 16.dp

@Composable
fun FrpDockTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val palette = if (darkTheme) DarkPalette else LightPalette
    // light/dark 只有 4 个字段不同（onPrimary、onSurface、onSurfaceVar、primary），
    // 其余完全共用——抽出来避免两边各写一遍、改了一边忘改另一边。
    val scheme = if (darkTheme) {
        darkColorScheme(
            primary = palette.primary,
            onPrimary = palette.onPrimary,
            primaryContainer = palette.primary,
            onPrimaryContainer = palette.onPrimary,
            secondaryContainer = palette.surfaceVar,
            onSecondaryContainer = palette.primary,
            tertiaryContainer = palette.surfaceVar,
            onTertiaryContainer = palette.onSurfaceVar,
            background = palette.bg,
            onBackground = palette.onSurface,
            surface = palette.surface,
            onSurface = palette.onSurface,
            surfaceVariant = palette.surfaceVar,
            onSurfaceVariant = palette.onSurfaceVar,
            surfaceContainer = palette.surface,
            surfaceContainerHigh = palette.surface,
            surfaceContainerHighest = palette.surface,
            surfaceContainerLow = palette.bg,
            error = palette.error,
            outline = palette.border,
        )
    } else {
        lightColorScheme(
            primary = palette.primary,
            onPrimary = palette.onPrimary,
            primaryContainer = palette.primary,
            onPrimaryContainer = palette.onPrimary,
            secondaryContainer = palette.surfaceVar,
            onSecondaryContainer = palette.primary,
            tertiaryContainer = palette.surfaceVar,
            onTertiaryContainer = palette.onSurfaceVar,
            background = palette.bg,
            onBackground = palette.onSurface,
            surface = palette.surface,
            onSurface = palette.onSurface,
            surfaceVariant = palette.surfaceVar,
            onSurfaceVariant = palette.onSurfaceVar,
            surfaceContainer = palette.surface,
            surfaceContainerHigh = palette.surface,
            surfaceContainerHighest = palette.surface,
            surfaceContainerLow = palette.bg,
            error = palette.error,
            outline = palette.border,
        )
    }
    CompositionLocalProvider(LocalPalette provides palette) {
        MaterialTheme(colorScheme = scheme, typography = AppTypography, content = content)
    }
}