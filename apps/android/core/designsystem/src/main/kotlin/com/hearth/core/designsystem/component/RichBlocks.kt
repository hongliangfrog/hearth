package com.hearth.core.designsystem.component

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hearth.core.designsystem.theme.GlassTheme
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Tone

/*
 * Today 卡片的富内容块（V3 3.7）：进度、趋势、倒计时、清单、时间轴、回忆、缩略图、对比。
 *
 * 规矩与 BriefBlocks 相同：只吃原始值 + 主题色，不依赖 core:model；块圆角 18dp、底色 g.inset；
 * 不新造颜色体系（只用 Tone / HearthTheme.glass）；图表用 Canvas 自己画，不引入图表库。
 * 每块都给读屏器一句完整说法——状态不只靠颜色和图形。
 * 这些块只负责「画」，不带任何按钮或手势（铁律 A：不增加交互）。
 */

private val Shape = RoundedCornerShape(18.dp)

@Composable
private fun Caption(text: String, tone: Tone) {
    if (text.isBlank()) return
    Text(text, style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold), color = GlassTheme.tone(tone).content)
}

/** 数字的展示：整数不带小数点，其余保留一位。 */
fun prettyNumber(v: Double): String = if (v == Math.floor(v) && kotlin.math.abs(v) < 1e12) v.toLong().toString() else String.format("%.1f", v)

// ---------------- 进度 ----------------

/** 进度条：caption + 粗百分比 + 条 + 「3 / 8 次」。超过目标按满格画，文字照实写。 */
@Composable
fun ProgressBlock(caption: String, value: Double, target: Double, unit: String, text: String?, tone: Tone, modifier: Modifier = Modifier) {
    if (target <= 0.0) return
    val g = HearthTheme.glass
    val c = GlassTheme.tone(tone)
    val ratio = (value / target).coerceIn(0.0, 1.0).toFloat()
    val pct = Math.round(value / target * 100)
    val amount = "${prettyNumber(value)} / ${prettyNumber(target)}${if (unit.isBlank()) "" else " $unit"}"
    Column(
        modifier.fillMaxWidth().background(g.inset, Shape).padding(horizontal = 16.dp, vertical = 14.dp)
            .clearAndSetSemantics { contentDescription = "$caption 完成 $pct%，$amount${text?.let { "，$it" }.orEmpty()}" },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Column(Modifier.weight(1f)) {
                Caption(caption, tone)
                Text(amount, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp), color = g.inkSoft)
            }
            Text("$pct%", style = MaterialTheme.typography.titleLarge.copy(fontSize = 26.sp, fontWeight = FontWeight.SemiBold), color = c.content)
        }
        Box(Modifier.fillMaxWidth().height(10.dp).clip(CircleShape).background(c.container)) {
            Box(Modifier.fillMaxWidth(ratio).fillMaxHeight().clip(CircleShape).background(c.content))
        }
        if (!text.isNullOrBlank()) Text(text, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 21.sp), color = g.ink)
    }
}

// ---------------- 趋势 ----------------

/**
 * 趋势小图：折线（style=line，带面积淡填充）或柱状（style=bar）。最后一个点高亮，
 * 首尾标签写在图下；highlight 写在右上角（例如「本周 ¥420」）。
 */
@Composable
fun TrendBlock(caption: String, points: List<Double>, labels: List<String>, unit: String, highlight: String?, style: String, tone: Tone, modifier: Modifier = Modifier) {
    if (points.size < 2) return
    val g = HearthTheme.glass
    val c = GlassTheme.tone(tone)
    val max = points.max().takeIf { it > 0 } ?: 1.0
    val min = if (style == "bar") 0.0 else points.min().coerceAtMost(max * 0.6)
    val span = (max - min).takeIf { it > 0 } ?: 1.0
    val reading = "$caption，共 ${points.size} 个数据，最高 ${prettyNumber(points.max())}$unit，最近 ${prettyNumber(points.last())}$unit${highlight?.let { "，$it" }.orEmpty()}"
    Column(
        modifier.fillMaxWidth().background(g.inset, Shape).padding(horizontal = 16.dp, vertical = 14.dp).clearAndSetSemantics { contentDescription = reading },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Caption(caption, tone) }
            if (!highlight.isNullOrBlank()) Text(highlight, style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold), color = g.ink)
        }
        val line = c.content
        val fill = c.container
        val track = g.cardStroke
        Canvas(Modifier.fillMaxWidth().height(76.dp)) {
            val w = size.width
            val h = size.height
            val n = points.size
            // 底线
            drawLine(track, Offset(0f, h), Offset(w, h), strokeWidth = 1.dp.toPx())
            if (style == "bar") {
                val gap = 4.dp.toPx()
                val bw = ((w - gap * (n - 1)) / n).coerceAtLeast(2f)
                points.forEachIndexed { i, v ->
                    val bh = ((v - min) / span * (h - 4.dp.toPx())).toFloat().coerceAtLeast(2f)
                    drawRoundRect(
                        if (i == n - 1) line else fill,
                        topLeft = Offset(i * (bw + gap), h - bh),
                        size = Size(bw, bh),
                        cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                    )
                }
            } else {
                val dx = w / (n - 1)
                fun y(v: Double) = (h - 6.dp.toPx() - ((v - min) / span) * (h - 12.dp.toPx())).toFloat()
                val path = Path().apply { points.forEachIndexed { i, v -> if (i == 0) moveTo(0f, y(v)) else lineTo(i * dx, y(v)) } }
                val area = Path().apply { addPath(path); lineTo(w, h); lineTo(0f, h); close() }
                drawPath(area, fill)
                drawPath(path, line, style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                drawCircle(line, radius = 4.5.dp.toPx(), center = Offset(w, y(points.last())))
            }
        }
        if (labels.isNotEmpty()) Row {
            Text(labels.first(), style = MaterialTheme.typography.labelSmall, color = g.inkSoft, modifier = Modifier.weight(1f))
            if (labels.size > 1) Text(labels.last(), style = MaterialTheme.typography.labelSmall, color = g.inkSoft)
        }
    }
}

// ---------------- 倒计时 ----------------

/** 倒计时：左边大号天数，右边事项与说明。已过期用红、7 天内用橙，文字同时写明。 */
@Composable
fun CountdownBlock(title: String, days: Int, sub: String?, modifier: Modifier = Modifier) {
    val g = HearthTheme.glass
    val tone = when { days < 0 -> Tone.Red; days <= 7 -> Tone.Orange; days <= 30 -> Tone.Blue; else -> Tone.Gray }
    val c = GlassTheme.tone(tone)
    val (big, small) = when {
        days < 0 -> "${-days}" to "天前到期"
        days == 0 -> "今天" to "到期"
        else -> "$days" to "天后到期"
    }
    Row(
        modifier.fillMaxWidth().background(g.inset, Shape).padding(horizontal = 16.dp, vertical = 12.dp)
            .clearAndSetSemantics { contentDescription = "$title，${if (days < 0) "已过期 ${-days} 天" else if (days == 0) "今天到期" else "还有 $days 天到期"}${sub?.let { "，$it" }.orEmpty()}" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(
            Modifier.width(76.dp).background(c.container, RoundedCornerShape(14.dp)).padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(big, style = MaterialTheme.typography.headlineSmall.copy(fontSize = if (big.length > 3) 20.sp else 26.sp, fontWeight = FontWeight.Bold), color = c.content, maxLines = 1)
            Text(small, style = MaterialTheme.typography.labelSmall, color = c.content)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold), color = g.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!sub.isNullOrBlank()) Text(sub, style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp), color = g.inkSoft, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

// ---------------- 清单 ----------------

@Immutable
data class CheckLine(val text: String, val done: Boolean)

/** 清单：勾过的变灰；只展示，不在卡片上勾选（勾选在原来的页面里做）。 */
@Composable
fun ChecklistBlock(items: List<CheckLine>, tone: Tone, modifier: Modifier = Modifier) {
    if (items.isEmpty()) return
    val g = HearthTheme.glass
    val c = GlassTheme.tone(tone)
    Column(
        modifier.fillMaxWidth().background(g.inset, Shape).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items.forEach { it ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = (if (it.done) "已完成：" else "未完成：") + it.text },
            ) {
                Icon(if (it.done) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked, null, tint = if (it.done) c.content else g.inkSoft, modifier = Modifier.size(20.dp))
                Text(it.text, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp), color = if (it.done) g.inkSoft else g.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

// ---------------- 时间轴 ----------------

@Immutable
data class TimelineLine(val time: String, val title: String, val state: String, val sub: String? = null)

/** 竖向时间轴：过去的灰、正在的实心主题色、接下来的空心。 */
@Composable
fun TimelineBlock(items: List<TimelineLine>, tone: Tone, modifier: Modifier = Modifier) {
    if (items.isEmpty()) return
    val g = HearthTheme.glass
    val c = GlassTheme.tone(tone)
    Column(modifier.fillMaxWidth().background(g.inset, Shape).padding(horizontal = 14.dp, vertical = 10.dp)) {
        items.forEachIndexed { i, it ->
            val past = it.state == "past"
            val now = it.state == "now"
            Row(
                Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
                    contentDescription = "${it.time} ${it.title}${if (past) "，已过" else if (now) "，正在进行" else ""}${it.sub?.let { s -> "，$s" }.orEmpty()}"
                },
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(it.time, style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold), color = if (past) g.inkSoft else c.content, modifier = Modifier.width(48.dp).padding(top = 2.dp))
                Column(Modifier.width(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    val dot = if (past) g.cardStroke else c.content
                    Canvas(Modifier.size(12.dp).padding(top = 2.dp)) {
                        if (now || past) drawCircle(dot) else drawCircle(dot, style = Stroke(width = 2.dp.toPx()))
                    }
                    if (i < items.lastIndex) Box(Modifier.width(2.dp).height(if (it.sub.isNullOrBlank()) 22.dp else 38.dp).background(g.cardStroke))
                }
                Column(Modifier.weight(1f).padding(bottom = 6.dp)) {
                    Text(it.title, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, fontWeight = if (now) FontWeight.SemiBold else FontWeight.Normal), color = if (past) g.inkSoft else g.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!it.sub.isNullOrBlank()) Text(it.sub, style = MaterialTheme.typography.bodySmall, color = g.inkSoft, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

// ---------------- 回忆 ----------------

/** 回忆：左侧主题色竖条 + 引文 + 「2025 年 10 月 18 日 · 日记」。 */
@Composable
fun MemoryBlock(date: String, text: String, source: String?, tone: Tone, modifier: Modifier = Modifier) {
    if (text.isBlank()) return
    val g = HearthTheme.glass
    val c = GlassTheme.tone(tone)
    Row(modifier.fillMaxWidth().background(g.inset, Shape).padding(horizontal = 14.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.width(3.dp).height(64.dp).clip(CircleShape).background(c.content))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("“$text”", style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 23.sp), color = g.ink, maxLines = 5, overflow = TextOverflow.Ellipsis)
            val meta = listOf(date, source.orEmpty()).filter { it.isNotBlank() }.joinToString(" · ")
            if (meta.isNotBlank()) Text(meta, style = MaterialTheme.typography.labelSmall, color = g.inkSoft)
        }
    }
}

// ---------------- 缩略图 ----------------

/** 缩略图：图在就画（圆角裁切、限高 160dp），不在就只写说明。图由调用方解码好传入。 */
@Composable
fun ThumbBlock(image: ImageBitmap?, caption: String?, modifier: Modifier = Modifier) {
    val g = HearthTheme.glass
    if (image == null && caption.isNullOrBlank()) return
    Column(modifier.fillMaxWidth().background(g.inset, Shape).padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (image != null) Image(
            image, contentDescription = caption ?: "图片",
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxWidth().height(160.dp).clip(RoundedCornerShape(12.dp)),
        )
        if (!caption.isNullOrBlank()) Text(caption, style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp), color = g.inkSoft, modifier = Modifier.padding(horizontal = 4.dp))
    }
}

// ---------------- 对比 ----------------

/** 两数对比：左（本期）粗、右（上期）细，中间写差额与方向（↑↓ 加文字，不只靠颜色）。 */
@Composable
fun CompareBlock(caption: String, leftLabel: String, leftValue: String, rightLabel: String, rightValue: String, delta: String?, direction: String?, tone: Tone, modifier: Modifier = Modifier) {
    val g = HearthTheme.glass
    val c = GlassTheme.tone(tone)
    val arrow = when (direction) { "up" -> "↑"; "down" -> "↓"; "flat" -> "—"; else -> "" }
    Column(
        modifier.fillMaxWidth().background(g.inset, Shape).padding(horizontal = 16.dp, vertical = 14.dp)
            .clearAndSetSemantics { contentDescription = "$caption：$leftLabel $leftValue，$rightLabel $rightValue${delta?.let { "，$it" }.orEmpty()}" },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Caption(caption, tone)
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(leftValue, style = MaterialTheme.typography.titleLarge.copy(fontSize = 24.sp, fontWeight = FontWeight.SemiBold), color = c.content, maxLines = 1)
                Text(leftLabel, style = MaterialTheme.typography.labelMedium, color = g.inkSoft)
            }
            Column(Modifier.weight(1f)) {
                Text(rightValue, style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp), color = g.ink, maxLines = 1)
                Text(rightLabel, style = MaterialTheme.typography.labelMedium, color = g.inkSoft)
            }
        }
        if (!delta.isNullOrBlank()) Text("$arrow $delta".trim(), style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold), color = g.ink)
    }
}
