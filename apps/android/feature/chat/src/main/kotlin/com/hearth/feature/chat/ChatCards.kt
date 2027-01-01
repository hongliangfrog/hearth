package com.hearth.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddAlert
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hearth.core.designsystem.component.rememberHaptics
import com.hearth.core.designsystem.theme.HearthShape

/**
 * 动作卡片（docs/ITERATIONS.md V2）：管家做成的事在对话里以卡片呈现。
 * - 做成的事：图标 + 标题 + 时间，右侧“撤销”；
 * - 需要确认的事：右侧“确认 / 不用”，不必跳到待办页；
 * - 处理后变淡并显示结果，防止重复点。
 */
@Composable
internal fun ActionCards(
    cards: List<CardState>,
    onUndo: (Int) -> Unit,
    onDecide: (Int, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (cards.isEmpty()) return
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        cards.forEachIndexed { i, c -> ActionCardRow(c, onUndo = { onUndo(i) }, onDecide = { onDecide(i, it) }) }
    }
}

@Composable
private fun ActionCardRow(state: CardState, onUndo: () -> Unit, onDecide: (Boolean) -> Unit) {
    val card = state.card
    val pending = card.kind == "pending"
    val haptics = rememberHaptics()
    // 卡片出现时轻微上浮淡入
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    AnimatedVisibility(visible = shown, enter = fadeIn() + slideInVertically { it / 3 }) {
        Surface(
            shape = com.hearth.core.designsystem.theme.GlassShape.Tile,
            color = if (pending) com.hearth.core.designsystem.theme.GlassTheme.tone(com.hearth.core.designsystem.theme.Tone.Orange).container else com.hearth.core.designsystem.theme.HearthTheme.glass.cardStrong,
            contentColor = if (pending) com.hearth.core.designsystem.theme.GlassTheme.tone(com.hearth.core.designsystem.theme.Tone.Orange).content else com.hearth.core.designsystem.theme.HearthTheme.glass.ink,
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize()
                .alpha(if (state.resolved != null) 0.6f else 1f)
                .semantics { contentDescription = "${label(card.kind)}：${card.title}" + (card.subtitle?.let { "，$it" } ?: "") },
        ) {
            Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(iconOf(card.kind), null, modifier = Modifier.size(20.dp), tint = if (pending) com.hearth.core.designsystem.theme.GlassTheme.tone(com.hearth.core.designsystem.theme.Tone.Orange).content else com.hearth.core.designsystem.theme.HearthTheme.glass.accent)
                Spacer(Modifier.size(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        card.title,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textDecoration = if (state.resolved == "已撤销") TextDecoration.LineThrough else null,
                    )
                    val sub = state.resolved ?: card.subtitle
                    if (sub != null) {
                        Text(sub, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                when {
                    state.busy -> CircularProgressIndicator(Modifier.padding(12.dp).size(18.dp), strokeWidth = 2.dp)
                    state.resolved != null -> Unit
                    pending -> Row {
                        TextButton(onClick = {
                            haptics.tick()
                            onDecide(false)
                        }) { Text("不用") }
                        FilledTonalButton(onClick = {
                            haptics.confirm()
                            onDecide(true)
                        }) { Text("确认") }
                    }
                    card.undo != null -> TextButton(onClick = {
                        haptics.tick()
                        onUndo()
                    }) { Text("撤销") }
                }
            }
        }
    }
}

/**
 * 「已思考 · 查了日程、建了提醒」（需求 11.2）：本轮调用过工具才显示，默认收起。
 * 展开后逐项列出工具在做什么（文案复用 [ToolPresentations]，与生成时的小胶囊一致）。
 */
@Composable
internal fun ThinkingFold(summary: String, names: List<String>, modifier: Modifier = Modifier) {
    var open by rememberSaveable(summary) { mutableStateOf(false) }
    val g = com.hearth.core.designsystem.theme.HearthTheme.glass
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Surface(
            onClick = { open = !open },
            shape = com.hearth.core.designsystem.theme.GlassShape.Pill,
            color = g.card,
            border = androidx.compose.foundation.BorderStroke(1.dp, g.cardStroke),
        ) {
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = g.inkSoft, modifier = Modifier.size(16.dp))
                Text(
                    if (open) "已思考" else "已思考 · $summary",
                    style = MaterialTheme.typography.labelMedium,
                    color = g.inkSoft,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        }
        AnimatedVisibility(visible = open) {
            Column(Modifier.padding(start = 14.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                names.distinct().forEach { n ->
                    Text("· " + com.hearth.core.ui.ToolPresentations.of(n).done, style = MaterialTheme.typography.labelSmall, color = g.inkSoft)
                }
            }
        }
    }
}

/** 「记忆已更新：xxx ›」（需求 11.2）：一行入口，点了跳到记忆页并把标题当搜索词。 */
@Composable
internal fun MemoryUpdatedRow(title: String, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val g = com.hearth.core.designsystem.theme.HearthTheme.glass
    Surface(
        onClick = onOpen,
        shape = com.hearth.core.designsystem.theme.GlassShape.Pill,
        color = androidx.compose.ui.graphics.Color.Transparent,
        contentColor = g.accent,
        modifier = modifier.semantics { contentDescription = "记忆已更新：$title，点开看" },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(Icons.Rounded.Bookmark, null, tint = g.accent, modifier = Modifier.size(14.dp))
            Text("记忆已更新：" + title.take(18) + " ›", style = MaterialTheme.typography.labelMedium)
        }
    }
}

/** “接着问”：横向滚动的建议胶囊，点按即发送。 */
@Composable
internal fun SuggestionChips(items: List<String>, onPick: (String) -> Unit, modifier: Modifier = Modifier) {
    if (items.isEmpty()) return
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(items) { shown = true }
    AnimatedVisibility(visible = shown, enter = fadeIn() + slideInVertically { it / 2 }) {
        Row(
            modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items.forEach { s ->
                Surface(
                    onClick = { onPick(s) },
                    shape = com.hearth.core.designsystem.theme.GlassShape.Pill,
                    color = com.hearth.core.designsystem.theme.HearthTheme.glass.cardStrong,
                    border = androidx.compose.foundation.BorderStroke(1.dp, com.hearth.core.designsystem.theme.HearthTheme.glass.cardStroke),
                ) {
                    Text(
                        s,
                        style = MaterialTheme.typography.labelLarge,
                        color = com.hearth.core.designsystem.theme.HearthTheme.glass.accent,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                    )
                }
            }
        }
    }
}

private fun iconOf(kind: String): ImageVector = when (kind) {
    "reminder" -> Icons.Rounded.AddAlert
    "memory" -> Icons.Rounded.Bookmark
    "matter" -> Icons.Rounded.TaskAlt
    "goal" -> Icons.Rounded.Flag
    else -> Icons.Rounded.HourglassTop
}

private fun label(kind: String): String = when (kind) {
    "reminder" -> "已建提醒"
    "memory" -> "已记住"
    "matter" -> "已接下"
    "goal" -> "已记录目标进展"
    else -> "待你确认"
}
