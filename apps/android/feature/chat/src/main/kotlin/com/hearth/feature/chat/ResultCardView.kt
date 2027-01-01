package com.hearth.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddAlert
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hearth.core.designsystem.component.rememberHaptics
import com.hearth.core.designsystem.theme.GlassShape
import com.hearth.core.designsystem.theme.GlassTheme
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Tone
import com.hearth.core.model.ResultCardDto
import com.hearth.core.ui.LocalSessionUi

/*
 * 结果卡（需求 11.3、11.4）：一轮结束后把「已办 / 等你决定 / 下一步」摊开给主人看。
 * 三块都为空时不渲染（调用方用 shouldRender 判断）。
 * 已办项都经过服务端与审计的核对，所以这里可以放心地写成“做完了”。
 */

@Composable
internal fun ResultCardView(
    card: ResultCardDto,
    /** 条目键（doneKey / decideKey）→ 处理结果文案；有值表示这一行已经点过 */
    states: Map<String, String> = emptyMap(),
    /** 正在处理的那一行的键（显示一个小转圈，避免重复点） */
    busyKey: String? = null,
    onUndo: (String) -> Unit = {},
    onConfirm: (String, Boolean) -> Unit = { _, _ -> },
    onChoose: (String, String) -> Unit = { _, _ -> },
    onOpenMemory: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val done = card.done
    val decide = card.decide
    val next = card.next
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // 办成的事：每件一行（图标 + 做了什么 + 撤销），不再套色块和标题，扫一眼就知道干了啥
        if (done.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().padding(start = 4.dp), verticalArrangement = Arrangement.spacedBy(0.dp)) {
                done.forEach { item ->
                    DoneRow(item, states[doneKey(item)], busyKey != null && busyKey == doneKey(item), onUndo = onUndo, onOpenMemory = onOpenMemory)
                }
            }
        }
        if (decide.isNotEmpty()) {
            Section(tone = Tone.Orange, title = "等你决定", count = decide.size) {
                decide.forEachIndexed { i, item ->
                    DecideRow(
                        item,
                        states[decideKey(item)],
                        busyKey != null && busyKey == decideKey(item),
                        onConfirm = onConfirm,
                        onChoose = onChoose,
                        modifier = if (i > 0) Modifier.padding(top = 6.dp) else Modifier,
                    )
                }
            }
        }
        if (next.isNotEmpty()) {
            Section(tone = Tone.Blue, title = "下一步", count = null) {
                val tf = runCatching { LocalSessionUi.current.time }.getOrNull()
                next.forEach { n ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(n.text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f, fill = false))
                        val at = n.at?.let { a -> tf?.dueLabel(a)?.takeIf { it.isNotBlank() } }
                        if (at != null) Text(at, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                    }
                }
            }
        }
        // 没能做成的事：如实写在最后，不粉饰（需求 11.4）
        if (card.issues.isNotEmpty()) {
            Text(
                text = if (card.issues.size == 1) card.issues[0] else "有 ${card.issues.size} 件事没能确认做成：" + card.issues.joinToString("；"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 一块：分类标签 + 内容，用淡色底区分（已办=绿、等你决定=橙、下一步=蓝）。 */
@Composable
private fun Section(tone: Tone, title: String, count: Int?, content: @Composable () -> Unit) {
    val c = GlassTheme.tone(tone)
    Surface(shape = GlassShape.Tile, color = c.container.copy(alpha = 0.5f), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, style = MaterialTheme.typography.labelLarge, color = c.content)
                if (count != null) Text("$count 项", style = MaterialTheme.typography.labelSmall, color = c.content)
            }
            content()
        }
    }
}

@Composable
private fun DoneRow(item: ResultCardDto.DoneItem, resolved: String?, busy: Boolean, onUndo: (String) -> Unit, onOpenMemory: (String) -> Unit) {
    val haptics = rememberHaptics()
    val key = doneKey(item)
    Row(
        Modifier.fillMaxWidth().semantics { contentDescription = "已办：${item.title}" + (item.subtitle?.let { "，$it" } ?: "") },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.CheckCircle, null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.size(6.dp))
        val sub = resolved ?: item.subtitle
        Text(
            item.title + (sub?.let { " · $it" } ?: ""),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        when {
            busy -> CircularProgressIndicator(Modifier.padding(8.dp).size(16.dp), strokeWidth = 2.dp)
            resolved != null -> Unit
            key != null -> TextButton(onClick = {
                haptics.tick()
                onUndo(item.undo!!)
            }) { Text("撤销", style = MaterialTheme.typography.labelLarge) }
            // 记忆类条目没有日志 ID 时，至少让主人能跳过去看一眼
            item.kind == "memory" -> TextButton(onClick = { onOpenMemory(item.title) }) {
                Text("看看", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun DecideRow(item: ResultCardDto.DecideItem, resolved: String?, busy: Boolean, onConfirm: (String, Boolean) -> Unit, onChoose: (String, String) -> Unit, modifier: Modifier = Modifier) {
    val haptics = rememberHaptics()
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(item.title, style = MaterialTheme.typography.bodyMedium)
        val sub = resolved ?: item.subtitle
        if (sub != null) Text(sub, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        when {
            busy -> CircularProgressIndicator(Modifier.padding(vertical = 6.dp).size(16.dp), strokeWidth = 2.dp)
            resolved != null -> Text(resolved, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            // 决定题：选项直接点
            item.options.isNotEmpty() && item.matterId != null -> Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                item.options.take(3).forEach { opt ->
                    Surface(
                        onClick = {
                            haptics.confirm()
                            onChoose(item.matterId!!, opt)
                        },
                        shape = GlassShape.Pill,
                        color = HearthTheme.glass.cardStrong,
                    ) {
                        Text(opt, style = MaterialTheme.typography.labelLarge, color = HearthTheme.glass.accent, modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp))
                    }
                }
            }
            // 待确认操作：确认 / 不用
            item.pendingId != null -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = {
                    haptics.tick()
                    onConfirm(item.pendingId!!, false)
                }) { Text("不用") }
                FilledTonalButton(onClick = {
                    haptics.confirm()
                    onConfirm(item.pendingId!!, true)
                }) { Text("确认") }
            }
        }
    }
}

private fun iconOf(kind: String): ImageVector = when (kind) {
    "reminder" -> Icons.Rounded.AddAlert
    "memory" -> Icons.Rounded.Bookmark
    "matter", "decision" -> Icons.Rounded.TaskAlt
    "goal" -> Icons.Rounded.Flag
    else -> Icons.Rounded.CheckCircle
}
