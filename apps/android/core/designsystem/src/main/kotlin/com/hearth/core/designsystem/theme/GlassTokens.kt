package com.hearth.core.designsystem.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/*
 * 玻璃质感令牌（docs/UI_REDESIGN.md 第 2 章）：
 * 蓝 → 奶油 → 桃色的柔和渐变背景，半透明白卡，无阴影。不做真实模糊，低端机友好。
 */

@Immutable
data class GlassColors(
    val dark: Boolean,
    /** 整屏渐变背景的三个停靠色（上 → 中 → 下） */
    val backdropTop: Color,
    val backdropMid: Color,
    val backdropBottom: Color,
    /** 玻璃卡底色（已含透明度） */
    val card: Color,
    /** 更亮一层（卡里的小块、输入胶囊） */
    val cardStrong: Color,
    /** 卡的内描边 */
    val cardStroke: Color,
    /** 悬浮导航和输入胶囊的底色 */
    val dock: Color,
    /** 导航选中项的胶囊底 */
    val navSelected: Color,
    /** 主文字 / 次文字 */
    val ink: Color,
    val inkSoft: Color,
    /** 主按钮色（蓝）与青绿 */
    val accent: Color,
    val accentOn: Color,
    val accentAlt: Color,
    /** 次按钮底 */
    val neutralButton: Color,
    /** 实色层：菜单、对话框、输入框，以及底部抽屉（sheet） */
    val solid: Color,
    val solidHigh: Color,
    val solidHighest: Color,
    val sheet: Color,
    /**
     * 卡里的小块（对照行、数字格、进度、时间轴……）的底：比卡片深一点的冷灰。
     * 卡片改成近乎不透明的白（2026-11-01 精装修）之后，再用白色的 cardStrong 做小块就看不出来了。
     */
    val inset: Color,
) {
    val backdrop: Brush get() = Brush.verticalGradient(listOf(backdropTop, backdropMid, backdropBottom))
}

// 2026-11-01 精装修：背景渐变调淡一档；卡片从 70% 的半透明白改成 95% 的「纸面」白，配一圈很淡的墨色细线
// （白色描边在白卡上等于没有）；主色从亮青蓝 #00A3F5（白字对比度 2.6）换成沉一点的蓝 #2873E0（4.5，达标）。
internal val LightGlass = GlassColors(
    dark = false,
    backdropTop = Color(0xFFBCD3EE),
    backdropMid = Color(0xFFE5EBF3),
    backdropBottom = Color(0xFFF4E5D5),
    card = Color(0xF2FFFFFF),
    cardStrong = Color(0xFAFFFFFF),
    cardStroke = Color(0x141F2933),
    dock = Color(0xF5FFFFFF),
    navSelected = Color(0xFFE6ECF6),
    ink = Color(0xFF1F2933),
    // 次要字：在白卡上 ≈6:1，直接落在暖色页面底上也 ≥4.5:1（原 #66707A 在页面底上只有 ≈3.8:1，走查量出来的）
    inkSoft = Color(0xFF59626C),
    accent = Color(0xFF2873E0),
    accentOn = Color(0xFFFFFFFF),
    accentAlt = Color(0xFF0E9C86),
    neutralButton = Color(0xFFEDF0F4),
    solid = Color(0xFFF4F6FA),
    solidHigh = Color(0xFFEDF0F6),
    solidHighest = Color(0xFFE6EAF2),
    sheet = Color(0xFFF7F9FC),
    inset = Color(0xFFF2F4F8),
)

internal val DarkGlass = GlassColors(
    dark = true,
    backdropTop = Color(0xFF14213A),
    backdropMid = Color(0xFF1A2236),
    backdropBottom = Color(0xFF2B2230),
    card = Color(0x1FFFFFFF),
    cardStrong = Color(0x33FFFFFF),
    cardStroke = Color(0x1FFFFFFF),
    dock = Color(0xE6262B3A),
    navSelected = Color(0xFF454B5C),
    ink = Color(0xFFEAEFF5),
    inkSoft = Color(0xFFA7B0BC),
    accent = Color(0xFF7DB2FF),
    accentOn = Color(0xFF0B2A57),
    accentAlt = Color(0xFF4FD8C0),
    neutralButton = Color(0xFF3A4152),
    solid = Color(0xFF262B3A),
    solidHigh = Color(0xFF2E3446),
    solidHighest = Color(0xFF373E52),
    sheet = Color(0xFF1E2434),
    inset = Color(0x17FFFFFF),
)

val LocalGlassColors = staticCompositionLocalOf { LightGlass }

/** 分类标签色（图标 + 文字 用 content，底用 container）。深色下自动换深容器。 */
@Immutable
data class ToneColors(val container: Color, val content: Color)

enum class Tone { Blue, Green, Teal, Orange, Purple, Red, Gray }

internal fun toneColors(tone: Tone, dark: Boolean): ToneColors = if (!dark) {
    when (tone) {
        Tone.Blue -> ToneColors(Color(0xFFDCEBFA), Color(0xFF1B6FC2))
        Tone.Green -> ToneColors(Color(0xFFD8F1E6), Color(0xFF0E8A63))
        Tone.Teal -> ToneColors(Color(0xFFD5F0EE), Color(0xFF0A857D))
        Tone.Orange -> ToneColors(Color(0xFFFBE5CF), Color(0xFFC2650F))
        Tone.Purple -> ToneColors(Color(0xFFE9E1F7), Color(0xFF6B45B8))
        Tone.Red -> ToneColors(Color(0xFFFADBD8), Color(0xFFC0392B))
        Tone.Gray -> ToneColors(Color(0xFFE6E8EC), Color(0xFF55606B))
    }
} else {
    when (tone) {
        Tone.Blue -> ToneColors(Color(0xFF1E3550), Color(0xFF8CC8FF))
        Tone.Green -> ToneColors(Color(0xFF1B3D32), Color(0xFF7FDDB4))
        Tone.Teal -> ToneColors(Color(0xFF17393A), Color(0xFF6FDDD2))
        Tone.Orange -> ToneColors(Color(0xFF4A3220), Color(0xFFFFB877))
        Tone.Purple -> ToneColors(Color(0xFF34284D), Color(0xFFCDB6FF))
        Tone.Red -> ToneColors(Color(0xFF4D2522), Color(0xFFFF9D92))
        Tone.Gray -> ToneColors(Color(0xFF3A4152), Color(0xFFC3CBD6))
    }
}

/** 玻璃语义：`HearthTheme.glass`。 */
object GlassTheme {
    val colors: GlassColors
        @Composable @ReadOnlyComposable get() = LocalGlassColors.current

    @Composable
    @ReadOnlyComposable
    fun tone(tone: Tone): ToneColors = toneColors(tone, LocalGlassColors.current.dark)
}

/** 新外观的圆角（约 28dp 的大卡、20dp 的小块、胶囊）。 */
object GlassShape {
    // 2026-11-01：28 → 24、20 → 18，卡片收紧一点，不那么「鼓」
    val Card = RoundedCornerShape(24.dp)
    val Tile = RoundedCornerShape(18.dp)
    val Pill = RoundedCornerShape(50)
    val Dock = RoundedCornerShape(32.dp)
    val Bubble = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomStart = 22.dp, bottomEnd = 8.dp)
}
