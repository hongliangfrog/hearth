package com.hearth.core.designsystem.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

enum class ThemeMode { System, Light, Dark }

/**
 * Hearth 主题。默认使用品牌色；dynamicColor = true 且系统支持（Android 12+）时只借用系统主色，
 * 背景渐变保持不变（避免与壁纸色冲突）。语义色（safe / cloud / overdue）始终使用品牌定义。
 *
 * 新外观（docs/UI_REDESIGN.md）：Scaffold 和页面容器色改为透明，由 [HearthBackdrop] 统一绘制渐变背景；
 * 卡片（surfaceContainer*）改为半透明白，所有旧页面自动变成玻璃卡。
 */
@Composable
fun HearthTheme(
    themeMode: ThemeMode = ThemeMode.System,
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val dark = when (themeMode) {
        ThemeMode.System -> isSystemInDarkTheme()
        ThemeMode.Light -> false
        ThemeMode.Dark -> true
    }
    val glass = if (dark) DarkGlass else LightGlass
    val base = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            val dyn = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            // 只取主色族，其余沿用 Today 风格的中性色
            (if (dark) DarkColors else LightColors).copy(
                primary = dyn.primary,
                onPrimary = dyn.onPrimary,
                primaryContainer = dyn.primaryContainer,
                onPrimaryContainer = dyn.onPrimaryContainer,
            )
        }
        dark -> DarkColors
        else -> LightColors
    }
    val colorScheme = base.glassy(glass)
    CompositionLocalProvider(
        LocalHearthSemanticColors provides if (dark) DarkSemantic else LightSemantic,
        LocalGlassColors provides glass,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = HearthTypography,
            shapes = HearthShapes,
            content = content,
        )
    }
}

/**
 * 把 Material 色板调成玻璃风格：
 * - background / surface 透明：页面不再盖住渐变背景；
 * - surfaceContainer* 是半透明白：旧页面里的 HearthCard、Surface 自动变成玻璃卡；
 * - 文字用更冷的墨色，和蓝色渐变搭配。
 */
private fun ColorScheme.glassy(g: GlassColors): ColorScheme = copy(
    background = Color.Transparent,
    surface = Color.Transparent,
    onBackground = g.ink,
    onSurface = g.ink,
    onSurfaceVariant = g.inkSoft,
    // 只有 Low / Lowest 这一档是玻璃：HearthCard、提醒行、设置分组等列表卡片用它
    surfaceContainerLowest = g.card,
    surfaceContainerLow = g.card,
    // 其余是实色：对话框（High）、下拉菜单（Container）、输入框和小标签（High / Highest）
    // 盖在内容上面，必须不透明，否则会透出后面的文字
    surfaceContainer = g.solid,
    surfaceContainerHigh = g.solidHigh,
    surfaceContainerHighest = g.solidHighest,
    outline = g.inkSoft.copy(alpha = 0.6f),
    outlineVariant = g.cardStroke,
)

/** 访问 Hearth 的语义色：`HearthTheme.semantic`；玻璃色：`HearthTheme.glass`。 */
object HearthTheme {
    val semantic: HearthSemanticColors
        @Composable @ReadOnlyComposable get() = LocalHearthSemanticColors.current

    val glass: GlassColors
        @Composable @ReadOnlyComposable get() = LocalGlassColors.current
}
