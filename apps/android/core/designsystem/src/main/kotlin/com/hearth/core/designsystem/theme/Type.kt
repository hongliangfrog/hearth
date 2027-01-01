package com.hearth.core.designsystem.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/*
 * 字阶（docs/ANDROID.md 2.3）。使用系统字体（中文为思源黑体 / Noto Sans CJK），
 * 在 Material 3 的基础上加大中文阅读场景的行高。
 */

private val Base = TextStyle(fontFamily = FontFamily.Default, letterSpacing = 0.em)

internal val HearthTypography = Typography(
    displayLarge = Base.copy(fontSize = 52.sp, lineHeight = 60.sp, fontWeight = FontWeight.Normal),
    displayMedium = Base.copy(fontSize = 42.sp, lineHeight = 50.sp, fontWeight = FontWeight.Normal),
    displaySmall = Base.copy(fontSize = 34.sp, lineHeight = 42.sp, fontWeight = FontWeight.Medium),
    headlineLarge = Base.copy(fontSize = 30.sp, lineHeight = 38.sp, fontWeight = FontWeight.Medium),
    headlineMedium = Base.copy(fontSize = 27.sp, lineHeight = 35.sp, fontWeight = FontWeight.Medium),
    headlineSmall = Base.copy(fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.Medium),
    titleLarge = Base.copy(fontSize = 21.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = Base.copy(fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = Base.copy(fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = Base.copy(fontSize = 17.sp, lineHeight = 27.sp, fontWeight = FontWeight.Normal),
    bodyMedium = Base.copy(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal),
    bodySmall = Base.copy(fontSize = 13.sp, lineHeight = 19.sp, fontWeight = FontWeight.Normal),
    labelLarge = Base.copy(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    labelMedium = Base.copy(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
    labelSmall = Base.copy(fontSize = 11.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
)
