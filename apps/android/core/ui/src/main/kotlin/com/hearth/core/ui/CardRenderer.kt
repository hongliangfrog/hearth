package com.hearth.core.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Flight
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hearth.core.designsystem.component.BriefMetric
import com.hearth.core.designsystem.component.BriefRow
import com.hearth.core.designsystem.component.FocusBlock
import com.hearth.core.designsystem.component.MetricsBlock
import com.hearth.core.designsystem.component.NoteBlock
import com.hearth.core.designsystem.component.PrimaryPillButton
import com.hearth.core.designsystem.component.RowsBlock
import com.hearth.core.designsystem.component.SecondaryPillButton
import com.hearth.core.designsystem.component.StatusBlock
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Tone
import com.hearth.core.model.CardBlockDto
import com.hearth.core.model.CardDto
import com.hearth.core.model.TimeChipDto

/*
 * 卡片渲染器（R06 B-8）：CardDto → BriefCard 外壳 + BriefBlocks 内容块 + 按钮行。
 * 未知块类型解析阶段就被 CardParser 跳过了，这里遇到未知也只是不画，绝不崩。
 *
 * 所有「给主人看的文字」渲染前都过 TextSanitizer.sanitize()（App 侧最后兜底）。
 * 动态状态（按钮点了之后的回写 / 处理中 / 待算 / 可撤销）由调用方以参数传入，默认全空，
 * 所以 CardView(card, onAction, onDismiss) 这个核心签名照旧可用。
 */

@Composable
fun CardView(
    card: CardDto,
    onAction: (index: Int) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    /** 按钮执行后的回写文案（来自服务端 result 或本地状态）；非空才在底部显示。 */
    resultText: String? = null,
    /** 有撤销项时显示「撤销」。 */
    undoAvailable: Boolean = false,
    onUndo: () -> Unit = {},
    /** 请求已发出、结果还没回来。 */
    busy: Boolean = false,
    /** deep 类动作：先占位提示，异步算好再回填 resultText。 */
    pendingText: String? = null,
    /** R06 M7 B-11：非空则在按钮行加「专家建议」入口；badge 为已有版本号（0 表示还没有）。 */
    onAdvise: (() -> Unit)? = null,
    adviceVersion: Int = 0,
) {
    val g = HearthTheme.glass
    val tone = toneFromName(card.tone)
    BriefCard(
        tag = TextSanitizer.sanitize(card.tag.label),
        tagIcon = iconFromName(card.tag.icon),
        tone = tone,
        headline = TextSanitizer.sanitize(card.headline),
        modifier = modifier,
        detail = card.detail?.let { TextSanitizer.sanitize(it) },
        compact = true,
        body = {
            card.blocks.forEach { block -> BlockView(block, tone) }
            // 出处（D4）：这张卡的数字从哪来，主人一眼能核对
            CardEvidenceText.line(card.evidence.map { it.label })?.let {
                Text(it, style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp), color = g.inkSoft, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
            footer(g, busy, pendingText, resultText?.let { TextSanitizer.sanitize(it) }, undoAvailable, onUndo)
        },
        actions = {
            // 按钮放不下就换行（真机 20261031：「调整计划 / 这步做完了 / 没用 / 收起」挤成一排，最后一个被压成半个字的圆点）
            @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                card.actions.forEachIndexed { i, action ->
                    val label = TextSanitizer.sanitize(action.label)
                    if (action.style == "secondary") {
                        SecondaryPillButton(label, onClick = { onAction(i) }, enabled = !busy)
                    } else {
                        PrimaryPillButton(label, onClick = { onAction(i) }, enabled = !busy)
                    }
                }
                // 收起：永远给一个可读入口（无障碍要求按钮有文字）
                SecondaryPillButton("收起", onClick = onDismiss, enabled = !busy)
                // R06 M7 B-11：卡片绑定了对象（kind=card），点它进专家建议页
                onAdvise?.let {
                    SecondaryPillButton(if (adviceVersion > 0) "专家建议·第${adviceVersion}版" else "专家建议", onClick = it, enabled = true)
                }
            }
        },
    )
}

/** 块按 sealed 类型分派；未知类型解析层已过滤。V3 3.7 新增的八种富块只负责画，不带任何操作。 */
@Composable
private fun ColumnScope.BlockView(block: CardBlockDto, tone: Tone) {
    when (block) {
        is CardBlockDto.Rows -> RowsBlock(
            rows = block.rows.map { r ->
                BriefRow(
                    label = TextSanitizer.sanitize(r.label),
                    text = TextSanitizer.sanitize(r.text),
                    chipText = r.chip?.text?.let { TextSanitizer.sanitize(it) },
                    chipUrgency = r.chip?.urgency ?: "normal",
                    chipDescription = r.chip?.let { chipReading(it) },
                )
            },
            tone = tone,
        )
        is CardBlockDto.Status -> StatusBlock(
            caption = TextSanitizer.sanitize(block.caption),
            title = TextSanitizer.sanitize(block.title),
            sub = block.sub?.let { TextSanitizer.sanitize(it) },
            tone = tone,
        )
        is CardBlockDto.Focus -> FocusBlock(
            caption = TextSanitizer.sanitize(block.caption),
            title = TextSanitizer.sanitize(block.title),
            sub = block.sub?.let { TextSanitizer.sanitize(it) },
        )
        is CardBlockDto.Note -> NoteBlock(TextSanitizer.sanitize(block.text))
        is CardBlockDto.Metrics -> MetricsBlock(
            items = block.items.map { BriefMetric(TextSanitizer.sanitize(it.label), TextSanitizer.sanitize(it.value), it.trend) },
            tone = tone,
        )
        is CardBlockDto.Progress -> com.hearth.core.designsystem.component.ProgressBlock(
            TextSanitizer.sanitize(block.caption), block.value, block.target, block.unit, block.text?.let { TextSanitizer.sanitize(it) }, tone,
        )
        is CardBlockDto.Trend -> com.hearth.core.designsystem.component.TrendBlock(
            TextSanitizer.sanitize(block.caption), block.points, block.labels.map { TextSanitizer.sanitize(it) }, block.unit,
            block.highlight?.let { TextSanitizer.sanitize(it) }, block.style, tone,
        )
        is CardBlockDto.Countdown -> com.hearth.core.designsystem.component.CountdownBlock(
            TextSanitizer.sanitize(block.title), block.days, block.sub?.let { TextSanitizer.sanitize(it) },
        )
        is CardBlockDto.Checklist -> com.hearth.core.designsystem.component.ChecklistBlock(
            block.items.map { com.hearth.core.designsystem.component.CheckLine(TextSanitizer.sanitize(it.text), it.done) }, tone,
        )
        is CardBlockDto.Timeline -> com.hearth.core.designsystem.component.TimelineBlock(
            block.items.map { com.hearth.core.designsystem.component.TimelineLine(TextSanitizer.sanitize(it.time), TextSanitizer.sanitize(it.title), it.state, it.sub?.let { s -> TextSanitizer.sanitize(s) }) }, tone,
        )
        is CardBlockDto.Memory -> com.hearth.core.designsystem.component.MemoryBlock(
            TextSanitizer.sanitize(block.date), TextSanitizer.sanitize(block.text), block.source?.let { TextSanitizer.sanitize(it) }, tone,
        )
        is CardBlockDto.Thumb -> {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            val img by androidx.compose.runtime.produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, block.uri) {
                value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { CardImages.load(ctx, block.uri) }
            }
            com.hearth.core.designsystem.component.ThumbBlock(img, block.caption?.let { TextSanitizer.sanitize(it) })
        }
        is CardBlockDto.Compare -> com.hearth.core.designsystem.component.CompareBlock(
            TextSanitizer.sanitize(block.caption), TextSanitizer.sanitize(block.leftLabel), TextSanitizer.sanitize(block.leftValue),
            TextSanitizer.sanitize(block.rightLabel), TextSanitizer.sanitize(block.rightValue), block.delta?.let { TextSanitizer.sanitize(it) }, block.direction, tone,
        )
    }
}

/** 卡片缩略图解码：按 600px 采样，读不到（图被删、没权限）返回 null，块里只显示说明。 */
internal object CardImages {
    fun load(context: android.content.Context, uri: String): androidx.compose.ui.graphics.ImageBitmap? = runCatching {
        val u = android.net.Uri.parse(uri)
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(u)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 600) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        context.contentResolver.openInputStream(u)?.use { android.graphics.BitmapFactory.decodeStream(it, null, opts) }?.asImageBitmap()
    }.getOrNull()
}

/** 块下方状态区：处理中 / 待算占位 / 结果 + 撤销。 */
@Composable
private fun ColumnScope.footer(
    g: com.hearth.core.designsystem.theme.GlassColors,
    busy: Boolean,
    pendingText: String?,
    resultText: String?,
    undoAvailable: Boolean,
    onUndo: () -> Unit,
) {
    if (busy) {
        Text("处理中…", style = MaterialTheme.typography.bodyMedium, color = g.inkSoft)
    } else if (pendingText != null) {
        Text(pendingText, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp), color = g.inkSoft)
    } else if (resultText != null) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                resultText,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                color = g.ink,
            )
            if (undoAvailable) SecondaryPillButton("撤销", onClick = onUndo)
        }
        Spacer(Modifier.height(2.dp))
    }
}

/** tone 字符串 → 主题色；未知退蓝（不新增颜色体系）。 */
private fun toneFromName(name: String): Tone = when (name) {
    "teal" -> Tone.Teal
    "green" -> Tone.Green
    "orange", "amber" -> Tone.Orange
    "purple" -> Tone.Purple
    "red" -> Tone.Red
    "gray" -> Tone.Gray
    else -> Tone.Blue
}

/** tag.icon 字符串 → 图标；未知退 spark（CardParser 缺省已填 spark）。 */
private fun iconFromName(name: String): ImageVector = when (name) {
    "clock" -> Icons.Rounded.Schedule
    "target" -> Icons.Rounded.Flag
    "wallet" -> Icons.Rounded.AccountBalanceWallet
    "calendar" -> Icons.Rounded.CalendarMonth
    "family" -> Icons.Rounded.Groups
    "alert" -> Icons.Rounded.Warning
    "travel" -> Icons.Rounded.Flight
    "health" -> Icons.Rounded.Favorite
    "home" -> Icons.Rounded.Home
    else -> Icons.Rounded.AutoAwesome
}

/**
 * 时间胶囊给读屏器的完整说法（SPEC §6 无障碍）：「截止 10 月 15 日 24 时」这种，
 * 状态不只靠颜色——overdue/soon 在文字里也念出来。`at` 解析失败退可视化文字，不崩。
 */
fun chipReading(chip: TimeChipDto): String {
    val due = chip.at?.let(::formatDue)
    val body = due ?: TextSanitizer.sanitize(chip.text)
    return when (chip.urgency) {
        "overdue" -> "已逾期，$body"
        "soon" -> "临近，$body"
        else -> "截止 $body"
    }
}

private fun formatDue(at: String): String? = runCatching {
    val z = java.time.ZonedDateTime.parse(at).withZoneSameInstant(java.time.ZoneId.systemDefault())
    "${z.monthValue} 月 ${z.dayOfMonth} 日 ${z.hour} 时"
}.getOrNull()
