package com.hearth.core.designsystem.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hearth.core.designsystem.theme.GlassShape
import com.hearth.core.designsystem.theme.GlassTheme
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Tone

/*
 * 卡片内容块（R06 B-7，SPEC §6）：简报卡的五种呈现块 + 时间胶囊。
 *
 * 这些组件只吃「原始字符串 + 主题色」，不依赖 core:model 的 DTO——那样设计系统才不必新增
 * core:model 依赖。DTO→组件的映射在 core/ui 的 CardRenderer 里做（B-8）。
 *
 * 视觉参数（对齐参考图，SPEC §6）：块圆角 18dp、底色是比卡片深一点的冷灰（g.inset，2026-11-01 前是更亮一层的玻璃 g.cardStrong）；
 * rows 左标签 15sp 主题色 SemiBold、宽 56dp、行间细分隔线；TimeChip 高 32dp、全圆角、13sp SemiBold；
 * focus 用 Tone.Blue 容器底、caption 13sp 主题色。不新造颜色体系，全部复用 Tone / HearthTheme.glass。
 */

/** rows 块里的一行：左标签 + 右正文 + 可选时间胶囊。chip* 为空则该行不画胶囊。 */
@Immutable
data class BriefRow(
    val label: String,
    val text: String,
    val chipText: String? = null,
    val chipUrgency: String = "normal",
    /** 时间胶囊给读屏器的完整说法（如「截止 10 月 15 日 24 时」），不能只靠颜色区分紧迫度。 */
    val chipDescription: String? = null,
)

/** metrics 块里的一格：数字 + 标签 + 可选趋势（up / down / flat）。 */
@Immutable
data class BriefMetric(val label: String, val value: String, val trend: String? = null)

private val BlockShape = RoundedCornerShape(18.dp)

/** urgency 字符串 → 主题色；未知值退灰，服务端加一档也不崩。状态不只靠颜色（同时有文字）。 */
private fun urgencyTone(urgency: String): Tone = when (urgency) {
    "overdue" -> Tone.Red
    "soon" -> Tone.Orange
    else -> Tone.Gray
}

/** 时间胶囊：高 28dp、全圆角、12.5sp SemiBold；有胶囊说法时读屏念完整说法而非只读数字。 */
@Composable
fun TimeChip(text: String, urgency: String, contentDescription: String?, modifier: Modifier = Modifier) {
    val c = GlassTheme.tone(urgencyTone(urgency))
    val desc = contentDescription ?: text
    Surface(shape = GlassShape.Pill, color = c.container, contentColor = c.content, modifier = modifier.height(28.dp)) {
        Box(
            modifier = Modifier.padding(horizontal = 10.dp).clearAndSetSemantics { this.contentDescription = desc },
            contentAlignment = Alignment.Center,
        ) {
            Text(text, style = MaterialTheme.typography.labelLarge.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), maxLines = 1)
        }
    }
}

/** 一行放得下标签 + 正文、又没有时间胶囊时，才左右并排；否则上下排（见 [RowsBlock]）。 */
internal fun rowsSideBySide(rows: List<BriefRow>): Boolean =
    rows.none { it.chipText != null || it.text.length > SIDE_BY_SIDE_TEXT || it.label.length > 4 }

private const val SIDE_BY_SIDE_TEXT = 16

/**
 * 对照行块，行间细分隔线。两种排法，一块里所有行用同一种：
 * - 并排：左标签（主题色）+ 右正文，适合「加油 | 300 元 · 1 笔」这种短的；
 * - 上下：正文占满一行（最多 3 行），下面一行是标签和时间胶囊。
 *   真机 20261101：「计划 | 计划：建立每日家庭高质量陪伴时段并记录反馈 | 已逾期，10月25日 18:00」三栏并排，
 *   中间正文只剩 75dp 宽，一句话被折成七八行，整张卡拉得老长。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RowsBlock(rows: List<BriefRow>, tone: Tone, modifier: Modifier = Modifier) {
    if (rows.isEmpty()) return
    val g = HearthTheme.glass
    val c = GlassTheme.tone(tone)
    val sideBySide = rowsSideBySide(rows)
    Column(
        modifier = modifier.fillMaxWidth().background(g.inset, BlockShape).padding(horizontal = 14.dp, vertical = 4.dp),
    ) {
        rows.forEachIndexed { i, row ->
            if (i > 0) HorizontalDivider(color = g.cardStroke, thickness = 1.dp)
            if (sideBySide) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        row.label,
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                        color = c.content,
                        maxLines = 1,
                        modifier = Modifier.width(64.dp),
                    )
                    Text(
                        row.text,
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp),
                        color = g.ink,
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                Column(Modifier.fillMaxWidth().padding(vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        row.text,
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp),
                        color = g.ink,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (row.label.isNotBlank() || row.chipText != null) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (row.label.isNotBlank()) {
                                Text(
                                    row.label,
                                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                                    color = c.content,
                                    maxLines = 1,
                                    modifier = Modifier.align(Alignment.CenterVertically),
                                )
                            }
                            if (row.chipText != null) {
                                TimeChip(row.chipText, row.chipUrgency, row.chipDescription, Modifier.align(Alignment.CenterVertically))
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 状态块：小标题（主题色）+ 粗结论 + 灰说明。 */
@Composable
fun StatusBlock(caption: String, title: String, sub: String?, tone: Tone, modifier: Modifier = Modifier) {
    val g = HearthTheme.glass
    val c = GlassTheme.tone(tone)
    Column(
        modifier = modifier.fillMaxWidth().background(g.inset, BlockShape).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(caption, style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold), color = c.content)
        Text(title, style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold), color = g.ink)
        if (!sub.isNullOrBlank()) {
            Text(sub, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 21.sp), color = g.inkSoft)
        }
    }
}

/** 焦点块：整块用蓝容器打底，caption 13sp 主题色。 */
@Composable
fun FocusBlock(caption: String, title: String, sub: String?, modifier: Modifier = Modifier) {
    val blue = GlassTheme.tone(Tone.Blue)
    Column(
        modifier = modifier.fillMaxWidth().background(blue.container, BlockShape).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(caption, style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold), color = blue.content)
        Text(title, style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold), color = HearthTheme.glass.ink)
        if (!sub.isNullOrBlank()) {
            Text(sub, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 21.sp), color = HearthTheme.glass.inkSoft)
        }
    }
}

/** 便签块：一段说明文字。 */
@Composable
fun NoteBlock(text: String, modifier: Modifier = Modifier) {
    if (text.isBlank()) return
    val g = HearthTheme.glass
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 23.sp),
        color = g.inkSoft,
        modifier = modifier.fillMaxWidth().background(g.inset, BlockShape).padding(horizontal = 14.dp, vertical = 12.dp),
    )
}

/** 数字格块：2–4 格并排，趋势用文字 + 箭头双通道（不只靠颜色）。 */
@Composable
fun MetricsBlock(items: List<BriefMetric>, tone: Tone, modifier: Modifier = Modifier) {
    if (items.isEmpty()) return
    val g = HearthTheme.glass
    val c = GlassTheme.tone(tone)
    Row(
        modifier = modifier.fillMaxWidth().background(g.inset, BlockShape).padding(horizontal = 14.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items.forEach { m ->
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(m.value, style = MaterialTheme.typography.titleLarge.copy(fontSize = 22.sp, fontWeight = FontWeight.SemiBold), color = c.content)
                Text(m.label, style = MaterialTheme.typography.labelMedium, color = g.inkSoft)
                val trend = trendLabel(m.trend)
                if (trend != null) Text(trend, style = MaterialTheme.typography.labelSmall, color = g.inkSoft)
            }
        }
    }
}

/** 趋势 → 文字（含方向字），保证不只靠颜色；未知/无趋势返回 null 不画。 */
private fun trendLabel(trend: String?): String? = when (trend) {
    "up" -> "↑ 上升"
    "down" -> "↓ 下降"
    "flat" -> "— 持平"
    else -> null
}
