package com.hearth.core.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.Snooze
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.component.rememberHaptics
import com.hearth.core.designsystem.theme.HearthShape
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.Reminder
import com.hearth.core.model.ReminderStatus

/**
 * 提醒行：左侧圆圈点按完成，整行左滑也能完成。
 * 无障碍：提供“标记为完成”的自定义操作，不依赖滑动手势。
 */
@Composable
fun ReminderRow(
    reminder: Reminder,
    onComplete: () -> Unit,
    modifier: Modifier = Modifier,
    showDate: Boolean = false,
    /** 非空时开启右滑推迟（R002） */
    onSnooze: (() -> Unit)? = null,
    /** 自动标签（缴费、孩子、快递……），由调用方按内容认出 */
    tags: List<String> = emptyList(),
    /** R06 M7 B-11：非空则在行尾加「专家建议」图标（kind=reminder）；adviceVersion>0 时带版本号 */
    onAdvise: (() -> Unit)? = null,
    adviceVersion: Int = 0,
) {
    val done = reminder.status == ReminderStatus.Done
    val haptics = rememberHaptics()
    val complete = {
        haptics.confirm()
        onComplete()
    }
    val snooze = {
        haptics.tick()
        onSnooze?.invoke()
        Unit
    }
    if (done) {
        ReminderContent(reminder, done = true, onToggle = {}, showDate = showDate, tags = tags, onAdvise = null, adviceVersion = adviceVersion, modifier = modifier)
        return
    }
    val swipe = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            when (value) {
                SwipeToDismissBoxValue.EndToStart -> complete()
                SwipeToDismissBoxValue.StartToEnd -> if (onSnooze != null) snooze()
                else -> Unit
            }
            false // 由数据变化驱动行消失，避免状态与服务端不一致
        },
    )
    SwipeToDismissBox(
        state = swipe,
        enableDismissFromStartToEnd = onSnooze != null,
        modifier = modifier,
        backgroundContent = {
            val target = swipe.targetValue
            val toDone = target == SwipeToDismissBoxValue.EndToStart
            val toSnooze = target == SwipeToDismissBoxValue.StartToEnd
            val bg by animateColorAsState(
                when {
                    toDone -> HearthTheme.semantic.safe
                    toSnooze -> MaterialTheme.colorScheme.tertiary
                    else -> MaterialTheme.colorScheme.surfaceContainerHigh
                },
                label = "swipeBg",
            )
            val scale by animateFloatAsState(if (toDone || toSnooze) 1.15f else 0.9f, label = "swipeIcon")
            // 按当前拖动方向决定图标位置
            val snoozeSide = swipe.dismissDirection == SwipeToDismissBoxValue.StartToEnd
            Box(
                Modifier.fillMaxSize().clip(HearthShape.Card).background(bg).padding(horizontal = Spacing.lg),
                contentAlignment = if (snoozeSide) Alignment.CenterStart else Alignment.CenterEnd,
            ) {
                Icon(
                    if (snoozeSide) Icons.Rounded.Snooze else Icons.Rounded.Check,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.scale(scale),
                )
            }
        },
    ) {
        ReminderContent(
            reminder,
            done = false,
            onToggle = complete,
            showDate = showDate,
            tags = tags,
            onAdvise = onAdvise,
            adviceVersion = adviceVersion,
            modifier = Modifier.semantics {
                customActions = buildList {
                    add(CustomAccessibilityAction("标记为完成") { complete(); true })
                    if (onSnooze != null) add(CustomAccessibilityAction("推迟 1 小时") { snooze(); true })
                }
            },
        )
    }
}

@Composable
private fun ReminderContent(
    reminder: Reminder,
    done: Boolean,
    onToggle: () -> Unit,
    showDate: Boolean,
    tags: List<String> = emptyList(),
    onAdvise: (() -> Unit)? = null,
    adviceVersion: Int = 0,
    modifier: Modifier = Modifier,
) {
    val time = LocalSessionUi.current.time
    val overdue = !done && time.isOverdue(reminder.dueAt)
    val timeColor = when {
        done -> MaterialTheme.colorScheme.onSurfaceVariant
        overdue -> HearthTheme.semantic.overdue
        else -> MaterialTheme.colorScheme.tertiary
    }
    Surface(shape = HearthShape.Card, color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(horizontal = Spacing.md, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            CheckCircle(done = done, onClick = onToggle)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    reminder.title,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textDecoration = if (done) TextDecoration.LineThrough else null,
                    color = if (done) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                )
                // 时间和标签放不下就换行（以前是一行 Row，标签一多就把时间挤没了）
                @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
                androidx.compose.foundation.layout.FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        if (showDate) time.dueLabel(reminder.dueAt) else time.time(reminder.dueAt),
                        style = MaterialTheme.typography.labelMedium,
                        color = timeColor,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                    reminder.repeat.label()?.let { Tag(it, icon = Icons.Rounded.Repeat, modifier = Modifier.align(Alignment.CenterVertically)) }
                    tags.forEach { Tag(it, modifier = Modifier.align(Alignment.CenterVertically)) }
                }
                reminder.note?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            // R06 M7 B-11：行尾「专家建议」入口（已完成的提醒不给入口）
            onAdvise?.let {
                IconButton(onClick = it) {
                    Icon(
                        Icons.Rounded.AutoAwesome,
                        contentDescription = if (adviceVersion > 0) "专家建议·第${adviceVersion}版" else "专家建议",
                        tint = HearthTheme.glass.accent,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun CheckCircle(done: Boolean, onClick: () -> Unit) {
    val fill by animateColorAsState(if (done) MaterialTheme.colorScheme.primary else Color.Transparent, label = "checkFill")
    Surface(
        onClick = onClick,
        enabled = !done,
        shape = CircleShape,
        color = Color.Transparent,
        modifier = Modifier.size(48.dp), // 触控区域 48dp
    ) {
        Box(contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(fill)
                    .border(2.dp, if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (done) Icon(Icons.Rounded.Check, contentDescription = "已完成", tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(16.dp))
            }
        }
    }
}
