package com.hearth.core.designsystem.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

internal val HearthShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

/** 设计规范中的具体形状（docs/ANDROID.md 2.4）。 */
object HearthShape {
    // 和 GlassShape.Card 一致（2026-11-01：28 → 24）
    val Card = RoundedCornerShape(24.dp)
    val Input = RoundedCornerShape(28.dp)
    val Chip = RoundedCornerShape(10.dp)
    val Sheet = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)

    /** 用户消息气泡：右下角贴边 */
    val UserBubble = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomStart = 22.dp, bottomEnd = 6.dp)
}
