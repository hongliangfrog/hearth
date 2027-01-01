package com.hearth.core.designsystem.component

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/**
 * 助手形象（矢量绘制，不加载位图，低端机友好）：圆脸 + 发型 + 眼睛 + 嘴，
 * 肤色、发色、衣服色由名字稳定生成，同一个名字永远是同一个形象。
 * 形象风格对应人设风格：concise 简约、warm 温暖、playful 俏皮、formal 稳重，只影响嘴形和眉毛。
 */
@Composable
fun PersonaAvatar(
    name: String,
    style: String = "concise",
    size: Dp = 160.dp,
    modifier: Modifier = Modifier,
) {
    val look = remember(name) { AvatarLook.of(name) }
    Canvas(
        // 肩膀画到了画布下方（半身像），必须裁在自己的方框里：不裁会盖住下面的名字（走查：助手页「Hearth」压在衣服上）
        modifier.size(size).aspectRatio(1f).clipToBounds().semantics { contentDescription = "助手 $name 的头像" },
    ) {
        val w = this.size.width
        val cx = w / 2f

        // 身体（圆润的肩膀）
        drawRoundRect(
            color = look.cloth,
            topLeft = Offset(w * 0.12f, w * 0.72f),
            size = Size(w * 0.76f, w * 0.5f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.3f),
        )
        // 领口
        drawCircle(look.clothLight, radius = w * 0.11f, center = Offset(cx, w * 0.74f))

        // 脖子
        drawRoundRect(
            color = look.skin.darken(0.06f),
            topLeft = Offset(cx - w * 0.07f, w * 0.6f),
            size = Size(w * 0.14f, w * 0.17f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.05f),
        )

        // 头发（后层）
        drawCircle(look.hair, radius = w * 0.36f, center = Offset(cx, w * 0.4f))
        if (look.curly) {
            // 卷发：一圈小圆
            for (i in 0 until 9) {
                val a = Math.PI * (0.95 + i * 0.138)
                val px = cx + (kotlin.math.cos(a) * w * 0.33f).toFloat()
                val py = w * 0.4f + (kotlin.math.sin(a) * w * 0.33f).toFloat()
                drawCircle(look.hair, radius = w * 0.085f, center = Offset(px, py))
            }
        }

        // 脸
        drawOval(
            brush = Brush.verticalGradient(listOf(look.skin.lighten(0.04f), look.skin)),
            topLeft = Offset(cx - w * 0.27f, w * 0.26f),
            size = Size(w * 0.54f, w * 0.5f),
        )
        // 耳朵
        drawCircle(look.skin.darken(0.03f), radius = w * 0.045f, center = Offset(cx - w * 0.275f, w * 0.52f))
        drawCircle(look.skin.darken(0.03f), radius = w * 0.045f, center = Offset(cx + w * 0.275f, w * 0.52f))

        // 刘海
        val fringe = Path().apply {
            moveTo(cx - w * 0.27f, w * 0.44f)
            quadraticTo(cx - w * 0.1f, w * 0.2f, cx + w * 0.27f, w * 0.42f)
            quadraticTo(cx + w * 0.1f, w * 0.34f, cx - w * 0.27f, w * 0.44f)
            close()
        }
        drawPath(fringe, look.hair)

        // 眉毛（风格影响弧度）
        val brow = when (style) {
            "playful" -> -0.035f
            "formal" -> 0.0f
            "warm" -> -0.015f
            else -> 0.0f
        }
        val browY = w * 0.42f
        drawLine(look.hair.darken(0.1f), Offset(cx - w * 0.17f, browY + w * brow), Offset(cx - w * 0.07f, browY), strokeWidth = w * 0.018f, cap = StrokeCap.Round)
        drawLine(look.hair.darken(0.1f), Offset(cx + w * 0.07f, browY), Offset(cx + w * 0.17f, browY + w * brow), strokeWidth = w * 0.018f, cap = StrokeCap.Round)

        // 眼睛
        val eyeY = w * 0.5f
        for (dx in listOf(-0.115f, 0.115f)) {
            drawOval(Color.White, Offset(cx + w * dx - w * 0.045f, eyeY - w * 0.04f), Size(w * 0.09f, w * 0.08f))
            drawCircle(Color(0xFF2B2F3A), radius = w * 0.022f, center = Offset(cx + w * dx + w * 0.006f, eyeY))
        }
        // 鼻子
        drawCircle(look.skin.darken(0.08f), radius = w * 0.016f, center = Offset(cx, w * 0.575f))

        // 嘴（风格影响弧度）
        val smile = when (style) {
            "playful" -> 0.075f
            "warm" -> 0.055f
            "formal" -> 0.012f
            else -> 0.03f
        }
        val mouth = Path().apply {
            moveTo(cx - w * 0.07f, w * 0.63f)
            quadraticTo(cx, w * (0.63f + smile), cx + w * 0.07f, w * 0.63f)
        }
        drawPath(mouth, Color(0xFF8A3B3B), style = Stroke(width = w * 0.016f, cap = StrokeCap.Round))

        // 腮红
        drawCircle(Color(0x33FF6B6B), radius = w * 0.04f, center = Offset(cx - w * 0.19f, w * 0.58f))
        drawCircle(Color(0x33FF6B6B), radius = w * 0.04f, center = Offset(cx + w * 0.19f, w * 0.58f))

        // 眼镜（部分形象）
        if (look.glasses) {
            val stroke = Stroke(width = w * 0.014f)
            drawCircle(Color(0xFF2E7C8A), radius = w * 0.075f, center = Offset(cx - w * 0.115f, eyeY), style = stroke)
            drawCircle(Color(0xFF2E7C8A), radius = w * 0.075f, center = Offset(cx + w * 0.115f, eyeY), style = stroke)
            drawLine(Color(0xFF2E7C8A), Offset(cx - w * 0.04f, eyeY), Offset(cx + w * 0.04f, eyeY), strokeWidth = w * 0.014f)
        }
    }
}

/** 由名字稳定生成的外观。 */
private data class AvatarLook(
    val skin: Color,
    val hair: Color,
    val cloth: Color,
    val clothLight: Color,
    val curly: Boolean,
    val glasses: Boolean,
) {
    companion object {
        private val skins = listOf(0xFFF4C9A5, 0xFFE9B48E, 0xFFF1D1B5, 0xFF9FC3E6, 0xFFD9A47E, 0xFFFFD9BE).map(::Color)
        private val hairs = listOf(0xFFEF8C3A, 0xFF3B2A20, 0xFF6B4A3A, 0xFFE3A6C3, 0xFF2F3B52, 0xFFC95C3B).map(::Color)
        private val cloths = listOf(0xFFF3EDE3, 0xFF7FB3E6, 0xFFEFA9A0, 0xFFA9D8C0, 0xFFCDB7EC, 0xFFF6D28B).map(::Color)

        fun of(name: String): AvatarLook {
            val h = abs(name.hashCode()) + 7
            return AvatarLook(
                skin = skins[h % skins.size],
                hair = hairs[(h / 7) % hairs.size],
                cloth = cloths[(h / 49) % cloths.size],
                clothLight = Color.White.copy(alpha = 0.55f),
                curly = (h / 343) % 2 == 0,
                glasses = (h / 686) % 2 == 0,
            )
        }
    }
}

private fun Color.darken(f: Float) = Color((red * (1 - f)).coerceIn(0f, 1f), (green * (1 - f)).coerceIn(0f, 1f), (blue * (1 - f)).coerceIn(0f, 1f), alpha)
private fun Color.lighten(f: Float) = Color((red + (1 - red) * f).coerceIn(0f, 1f), (green + (1 - green) * f).coerceIn(0f, 1f), (blue + (1 - blue) * f).coerceIn(0f, 1f), alpha)
