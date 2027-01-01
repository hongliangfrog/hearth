package com.hearth.core.designsystem.component

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 品牌标识：一团火苗（矢量绘制，无位图资源）。animated = true 时火苗轻轻呼吸，用于欢迎页。
 */
@Composable
fun HearthFlame(modifier: Modifier = Modifier, size: Dp = 72.dp, animated: Boolean = false) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val scale = if (animated) {
        val t = rememberInfiniteTransition(label = "flame")
        t.animateFloat(0.94f, 1.04f, infiniteRepeatable(tween(1600), RepeatMode.Reverse), label = "flameScale").value
    } else {
        1f
    }
    Canvas(modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height * scale
        val top = this.size.height - h
        val outer = Path().apply {
            moveTo(w * 0.5f, top)
            cubicTo(w * 0.78f, top + h * 0.28f, w * 0.98f, top + h * 0.52f, w * 0.9f, top + h * 0.74f)
            cubicTo(w * 0.82f, top + h * 0.95f, w * 0.64f, top + h, w * 0.5f, top + h)
            cubicTo(w * 0.36f, top + h, w * 0.18f, top + h * 0.95f, w * 0.1f, top + h * 0.74f)
            cubicTo(w * 0.02f, top + h * 0.52f, w * 0.26f, top + h * 0.34f, w * 0.34f, top + h * 0.12f)
            cubicTo(w * 0.42f, top + h * 0.3f, w * 0.44f, top + h * 0.12f, w * 0.5f, top)
            close()
        }
        drawPath(outer, Brush.verticalGradient(listOf(tertiary, primary), startY = top, endY = top + h))
        val inner = Path().apply {
            moveTo(w * 0.5f, top + h * 0.45f)
            cubicTo(w * 0.66f, top + h * 0.6f, w * 0.7f, top + h * 0.78f, w * 0.62f, top + h * 0.9f)
            cubicTo(w * 0.56f, top + h * 0.97f, w * 0.44f, top + h * 0.97f, w * 0.38f, top + h * 0.9f)
            cubicTo(w * 0.3f, top + h * 0.78f, w * 0.38f, top + h * 0.62f, w * 0.5f, top + h * 0.45f)
            close()
        }
        drawPath(inner, Brush.radialGradient(listOf(tertiary.copy(alpha = 0.95f), primary.copy(alpha = 0.2f)), center = Offset(w * 0.5f, top + h * 0.82f), radius = w * 0.3f))
    }
}
