package com.hearth.core.signals.device

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint

/** OCR 文字块 + 包围盒（与 ML Kit 解耦，纯数据便于单测）。 */
data class OcrBlock(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int)

/**
 * E2b-07 端侧打码：证件号、卡号、验证码区域在上传前用实心矩形盖掉。
 * 判定规则与 packages/core/src/tier.ts 的 p0Regex / maskRegex / p0Patterns 对拍（同一套口径）。
 * [maskRegions] 是纯函数（给文字块、返回要盖黑块的区域）；[applyMask] 才碰 Bitmap。
 */
object ImageMask {
    private val p0Res = listOf(
        Regex("(?<!\\d)\\d{15,19}(?!\\d)"),
        Regex("(?<!\\d)\\d{17}[\\dXx](?!\\d)"),
    )
    private val maskRes = listOf(Regex("(?<!\\d)(\\d{4})\\d{7,11}(\\d{4})(?!\\d)"))
    private val p0Words = listOf("验证码", "校验码", "动态码", "动态密码", "登录密码", "支付密码")

    /** 这个文字块是否命中涉敏规则（整块盖掉，不做局部——图上切不准）。 */
    fun isSensitive(text: String): Boolean =
        p0Words.any { text.contains(it) } || p0Res.any { it.containsMatchIn(text) } || maskRes.any { it.containsMatchIn(text) }

    fun maskRegions(blocks: List<OcrBlock>): List<OcrBlock> = blocks.filter { isSensitive(it.text) }

    /** 在图上涂黑命中区域（外扩 2px 防边缘残留），返回原图（就地画）。 */
    fun applyMask(bitmap: Bitmap, regions: List<OcrBlock>): Bitmap {
        if (regions.isEmpty()) return bitmap
        val canvas = Canvas(bitmap)
        val paint = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }
        for (r in regions) {
            canvas.drawRect(
                (r.left - 2).coerceAtLeast(0).toFloat(),
                (r.top - 2).coerceAtLeast(0).toFloat(),
                (r.right + 2).coerceAtMost(bitmap.width).toFloat(),
                (r.bottom + 2).coerceAtMost(bitmap.height).toFloat(),
                paint,
            )
        }
        return bitmap
    }
}
