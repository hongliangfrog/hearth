package com.hearth.core.designsystem.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/*
 * 色彩令牌。2026-10 起改为 Today 风格（docs/UI_REDESIGN.md 第 2 章）：清爽的蓝为主色，
 * 冷灰中性色，背景与卡片的渐变 / 玻璃质感见 GlassTokens.kt；暖色（珊瑚红）只用在助手主页的主视觉。
 */

internal val LightColors = lightColorScheme(
    // Today 风格：主色改为清爽的蓝（按钮、选中、链接），暖色只留给“助手主页”的珊瑚红主视觉。
    // 2026-11-01 和玻璃令牌的 accent 一起换成 #2873E0（白字对比度 4.5）
    primary = Color(0xFF2873E0),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDCEBFA),
    onPrimaryContainer = Color(0xFF0B3A66),
    secondary = Color(0xFF4F6B86),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDCE6F3),
    onSecondaryContainer = Color(0xFF14283D),
    tertiary = Color(0xFF00A08A),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFD5F0EE),
    onTertiaryContainer = Color(0xFF00332D),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    // 背景与卡片色由 Theme.kt 的 glassy() 覆盖为透明 / 半透明；这里给出冷灰的后备值
    background = Color(0xFFF4F7FB),
    onBackground = Color(0xFF1F2933),
    surface = Color(0xFFF4F7FB),
    onSurface = Color(0xFF1F2933),
    surfaceVariant = Color(0xFFE2E8F0),
    onSurfaceVariant = Color(0xFF66707A),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF7F9FC),
    surfaceContainer = Color(0xFFEFF3F8),
    surfaceContainerHigh = Color(0xFFE8EDF4),
    surfaceContainerHighest = Color(0xFFE0E6EE),
    outline = Color(0xFF8A95A1),
    outlineVariant = Color(0xFFD3DBE5),
    inverseSurface = Color(0xFF2E3742),
    inverseOnSurface = Color(0xFFEAF0F7),
    inversePrimary = Color(0xFF8CC8FF),
    scrim = Color(0xFF000000),
)

internal val DarkColors = darkColorScheme(
    primary = Color(0xFF7DB2FF),
    onPrimary = Color(0xFF0B2A57),
    primaryContainer = Color(0xFF1E3550),
    onPrimaryContainer = Color(0xFFCFE6FF),
    secondary = Color(0xFFA9C2DC),
    onSecondary = Color(0xFF17293A),
    secondaryContainer = Color(0xFF2D3F55),
    onSecondaryContainer = Color(0xFFD5E4F5),
    tertiary = Color(0xFF4FD8C0),
    onTertiary = Color(0xFF00382F),
    tertiaryContainer = Color(0xFF17393A),
    onTertiaryContainer = Color(0xFFBDF3EA),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF1A2236),
    onBackground = Color(0xFFEAEFF5),
    surface = Color(0xFF1A2236),
    onSurface = Color(0xFFEAEFF5),
    surfaceVariant = Color(0xFF3A4152),
    onSurfaceVariant = Color(0xFFA7B0BC),
    surfaceContainerLowest = Color(0xFF121826),
    surfaceContainerLow = Color(0xFF1F2740),
    surfaceContainer = Color(0xFF232C45),
    surfaceContainerHigh = Color(0xFF2D3652),
    surfaceContainerHighest = Color(0xFF38425F),
    outline = Color(0xFF8893A3),
    outlineVariant = Color(0xFF3A4152),
    inverseSurface = Color(0xFFEAEFF5),
    inverseOnSurface = Color(0xFF2E3742),
    inversePrimary = Color(0xFF2873E0),
    scrim = Color(0xFF000000),
)

/** Material 色彩方案之外的语义色。 */
@Immutable
data class HearthSemanticColors(
    /** “只在家里处理”标识 */
    val safe: Color,
    val safeContainer: Color,
    /** “使用了云端”标识 */
    val cloud: Color,
    val cloudContainer: Color,
    /** 已过期 */
    val overdue: Color,
)

internal val LightSemantic = HearthSemanticColors(
    safe = Color(0xFF2E7D5B),
    safeContainer = Color(0xFFD3F0E1),
    cloud = Color(0xFF5B6AA8),
    cloudContainer = Color(0xFFDEE1FF),
    overdue = Color(0xFFC0392B),
)

internal val DarkSemantic = HearthSemanticColors(
    safe = Color(0xFF8BD6B1),
    safeContainer = Color(0xFF14513A),
    cloud = Color(0xFFB9C3FF),
    cloudContainer = Color(0xFF3A4785),
    overdue = Color(0xFFFF8A7A),
)

val LocalHearthSemanticColors = staticCompositionLocalOf { LightSemantic }
