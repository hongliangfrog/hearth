package com.hearth.feature.butler

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.TrendingDown
import androidx.compose.material.icons.automirrored.rounded.TrendingUp
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.outlined.CreditCard
import androidx.compose.material.icons.outlined.Event
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.LocalHospital
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Snooze
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material.icons.outlined.Train
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.component.rememberHaptics
import com.hearth.core.designsystem.theme.HearthShape
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.BriefingItem
import com.hearth.core.model.ButlerAlert
import com.hearth.core.model.FeedbackVerdict
import com.hearth.core.model.NudgeAction
import com.hearth.core.model.SnoozeOption
import com.hearth.core.model.Spending
import com.hearth.core.ui.ActionChips
import com.hearth.core.ui.ActionExecutor
import com.hearth.core.ui.ActionOutcome
import com.hearth.core.ui.HomeNavigator
import com.hearth.core.ui.HomeSection
import com.hearth.core.ui.LocalSessionUi
import javax.inject.Inject

/**
 * “今天”页的管家区块（order 150：在“需要你处理”之后、“今日安排”之前）：
 * 一句话概要 → 待办事务卡片（带一键动作）→ 提醒 → 本周支出。没内容时只显示一行安静的状态。
 */
class BriefingSection @Inject constructor() : HomeSection {
    override val key = "butler-briefing"
    override val order = 150

    @Composable
    override fun Content(refreshKey: Int, navigator: HomeNavigator) {
        val vm: BriefingViewModel = hiltViewModel()
        val state by vm.state.collectAsStateWithLifecycle()
        LaunchedEffect(refreshKey) { vm.load() }
        val context = LocalContext.current
        val tz = LocalSessionUi.current.timezone
        val haptics = rememberHaptics()

        val onAction: (BriefingTarget, NudgeAction) -> Unit = { target, action ->
            when (val r = ActionExecutor.execute(context, action, tz)) {
                is ActionOutcome.MatterDone -> {
                    haptics.confirm()
                    vm.completeMatter(r.matterId)
                }
                is ActionOutcome.Ask -> navigator.newConversation(prefill = r.prompt)
                is ActionOutcome.Grant -> navigator.openSteward(r.capability)
                is ActionOutcome.Done -> {
                    vm.acted(target)
                    r.message?.let(vm::toast)
                }
                is ActionOutcome.Failed -> vm.toast(r.message)
            }
        }

        val b = state.briefing
        var capturing by remember { mutableStateOf(false) }
        if (capturing) {
            CaptureSheet(initialText = "", source = "manual", onDismiss = {
                capturing = false
                vm.load()
            })
        }
        Column(Modifier.fillMaxWidth().animateContentSize()) {
            // 未入职时先引导，但已经识别到的事务照常展示
            if (state.needsSetup) SetupPrompt(onClick = navigator::openButlerSetup)
            if (b == null) return@Column
            val hasContent = b.items.isNotEmpty() || b.alerts.isNotEmpty()
            Row(Modifier.fillMaxWidth().padding(top = Spacing.md), verticalAlignment = Alignment.CenterVertically) {
                SectionHeader(
                    "管家",
                    count = (b.items.size + b.alerts.size).takeIf { it > 0 },
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { capturing = true }) { Text("记一笔") }
                TextButton(onClick = navigator::openPlans) { Text("计划") }
                TextButton(onClick = navigator::openGoals, modifier = Modifier.padding(end = Spacing.xs)) { Text("目标") }
            }
            // 什么都没有时，这一行只会把顶部那张卡的「今天没有要操心的」再说一遍，不画
            if (hasContent || b.focusGoals.isNotEmpty() || b.spending != null) {
                Headline(b.headline, focus = b.focusGoals.map { it.title })
            }
            b.yesterday?.let { y -> YesterdayRow(y.summary, onClick = navigator::openJournal) }
            if (hasContent) {
                Column(Modifier.padding(horizontal = Spacing.page), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    b.items.forEach { item ->
                        key(item.id) {
                            MatterCard(
                                item,
                                onAction = { onAction(BriefingTarget(item.nudgeId), it) },
                                onFeedback = { v -> item.nudgeId?.let { vm.feedback(it, v) } },
                                onSnooze = { o -> item.nudgeId?.let { vm.snooze(it, o) } },
                                onStep = { i, done -> vm.toggleStep(item.id, i, done) },
                            )
                        }
                    }
                    b.alerts.forEach { a ->
                        key(a.id) {
                            AlertCard(
                                a,
                                onAction = { onAction(BriefingTarget(a.id), it) },
                                onFeedback = { v -> vm.feedback(a.id, v) },
                                onSnooze = { o -> vm.snooze(a.id, o) },
                            )
                        }
                    }
                }
            }
            b.spending?.let { SpendingCard(it, onClick = navigator::openFinance) }
            AnimatedVisibility(state.message != null) {
                Text(
                    state.message.orEmpty(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = Spacing.page, vertical = Spacing.xxs),
                )
            }
        }
    }
}

/** 动作来源：执行后回报“已处理”，用于主动引擎学习。 */
data class BriefingTarget(val nudgeId: String?)

/** “昨天帮你记了 5 笔账、跟进了 2 件新的事” —— 让主人看见管家在干活，点开是管家日志。 */
@Composable
private fun YesterdayRow(text: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = HearthShape.Chip,
        color = HearthTheme.semantic.safeContainer.copy(alpha = 0.6f),
        modifier = Modifier.padding(horizontal = Spacing.page, vertical = Spacing.xxs),
    ) {
        Row(
            Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            Icon(Icons.Rounded.TaskAlt, null, tint = HearthTheme.semantic.safe, modifier = Modifier.size(16.dp))
            Text(text, style = MaterialTheme.typography.labelLarge, color = HearthTheme.semantic.safe, modifier = Modifier.weight(1f, fill = false))
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = HearthTheme.semantic.safe, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun Headline(text: String, focus: List<String>) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Icon(Icons.Rounded.AutoAwesome, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
        Column(Modifier.weight(1f)) {
            Text(text, style = MaterialTheme.typography.bodyLarge)
            if (focus.isNotEmpty()) {
                Text(
                    "正在盯：" + focus.joinToString("、"),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// 线条图标（Outlined），放在 IconTile 里
private fun kindIcon(kind: String): ImageVector = when (kind) {
    "parcel" -> Icons.Outlined.Inventory2
    "bill" -> Icons.Outlined.CreditCard
    "trip" -> Icons.Outlined.Train
    "appointment" -> Icons.Outlined.LocalHospital
    else -> Icons.Outlined.Event
}

@Composable
private fun MatterCard(
    item: BriefingItem,
    onAction: (NudgeAction) -> Unit,
    onFeedback: (FeedbackVerdict) -> Unit,
    onSnooze: (SnoozeOption) -> Unit,
    onStep: (Int, Boolean) -> Unit = { _, _ -> },
) {
    val s = HearthTheme.semantic
    val overdue = item.why == "已过期" || item.why == "已逾期"
    HearthCard {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            // 浅色图标方块（2026-11-01 精装修）：过期红、要紧蓝、其余灰
            com.hearth.core.designsystem.component.IconTile(
                kindIcon(item.kind),
                when {
                    overdue -> com.hearth.core.designsystem.theme.Tone.Red
                    item.urgent -> com.hearth.core.designsystem.theme.Tone.Blue
                    else -> com.hearth.core.designsystem.theme.Tone.Gray
                },
                size = 36.dp,
            )
            // 标题占满一行；「已逾期」「计划里程碑」这类标签放到标题下面。
            // 以前标签排在标题右边，标题只剩一半宽，「梳理并归档现有11项产出，按上层交互、…」两行就截断（真机 20261101）
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(item.title, style = MaterialTheme.typography.titleSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                item.why?.let {
                    Tag(
                        it,
                        container = if (overdue) s.overdue.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                        content = if (overdue) s.overdue else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                item.detail?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 4, overflow = TextOverflow.Ellipsis)
                }
            }
            if (item.nudgeId != null) FeedbackMenu(onFeedback, onSnooze)
        }
        if (item.steps.isNotEmpty()) {
            Spacer(Modifier.height(Spacing.xs))
            StepList(item.steps, onToggle = onStep)
        }
        if (item.actions.isNotEmpty()) {
            Spacer(Modifier.height(Spacing.xs))
            ActionChips(item.actions, onAction)
        }
    }
}

/** 事务步骤（V6）：进度条 + 可勾选的清单。勾选有触感和划线。 */
@Composable
private fun StepList(steps: List<com.hearth.core.model.MatterStep>, onToggle: (Int, Boolean) -> Unit) {
    val haptics = rememberHaptics()
    val done = steps.count { it.done }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            androidx.compose.material3.LinearProgressIndicator(
                progress = { done.toFloat() / steps.size },
                modifier = Modifier.weight(1f).height(4.dp),
            )
            Text("$done/${steps.size}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        steps.forEachIndexed { i, s ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = s.done,
                        role = Role.Checkbox,
                        onValueChange = { checked ->
                            if (checked) haptics.confirm() else haptics.tick()
                            onToggle(i, checked)
                        },
                    )
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                androidx.compose.material3.Checkbox(checked = s.done, onCheckedChange = null)
                Text(
                    s.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (s.done) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    textDecoration = if (s.done) androidx.compose.ui.text.style.TextDecoration.LineThrough else null,
                )
            }
        }
    }
}

@Composable
private fun AlertCard(
    a: ButlerAlert,
    onAction: (NudgeAction) -> Unit,
    onFeedback: (FeedbackVerdict) -> Unit,
    onSnooze: (SnoozeOption) -> Unit,
) {
    HearthCard {
        com.hearth.core.designsystem.component.CategoryTag("管家提醒", Icons.Rounded.NotificationsActive, com.hearth.core.designsystem.theme.Tone.Orange)
        Spacer(Modifier.height(Spacing.xs))
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Icon(Icons.Rounded.NotificationsActive, null, tint = com.hearth.core.designsystem.theme.GlassTheme.tone(com.hearth.core.designsystem.theme.Tone.Orange).content, modifier = Modifier.padding(top = 2.dp).size(20.dp))
            Column(Modifier.weight(1f)) {
                Text(a.title, style = MaterialTheme.typography.titleSmall)
                a.body?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            FeedbackMenu(onFeedback, onSnooze)
        }
        if (a.actions.isNotEmpty()) {
            Spacer(Modifier.height(Spacing.xs))
            ActionChips(a.actions, onAction)
        }
    }
}

/** 每条推送都能反馈：稍后提醒 / 有用 / 没用 / 别再提醒这类。管家据此调整打扰程度。 */
@Composable
private fun FeedbackMenu(onFeedback: (FeedbackVerdict) -> Unit, onSnooze: (SnoozeOption) -> Unit) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }, modifier = Modifier.size(32.dp).semantics { contentDescription = "反馈" }) {
        Icon(Icons.Rounded.MoreHoriz, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        SnoozeOption.entries.forEach { o ->
            DropdownMenuItem(
                text = { Text("${o.label}再说") },
                leadingIcon = { Icon(Icons.Rounded.Snooze, null, modifier = Modifier.size(18.dp)) },
                onClick = {
                    open = false
                    onSnooze(o)
                },
            )
        }
        HorizontalDivider()
        listOf(
            FeedbackVerdict.Useful to "有用",
            FeedbackVerdict.Useless to "没用，先收起",
            FeedbackVerdict.Mute to "别再提醒这类",
        ).forEach { (v, label) ->
            DropdownMenuItem(text = { Text(label) }, onClick = {
                open = false
                onFeedback(v)
            })
        }
    }
}

@Composable
private fun SpendingCard(s: Spending, onClick: () -> Unit) {
    HearthCard(onClick = onClick, modifier = Modifier.padding(horizontal = Spacing.page, vertical = Spacing.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Column(Modifier.weight(1f)) {
                Text("本周支出", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(money(s.weekOut), style = MaterialTheme.typography.headlineSmall)
                Text(
                    listOfNotNull(s.topCategory?.let { "$it 最多" }, "本月 ${money(s.monthOut)}").joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            s.weekVsAvg?.let { TrendTag(it) }
        }
    }
}

@Composable
internal fun TrendTag(ratio: Double) {
    val up = ratio > 0
    val pct = "${kotlin.math.abs(ratio * 100).toInt()}%"
    val semantic = HearthTheme.semantic
    Tag(
        text = if (up) "比平时多 $pct" else "比平时少 $pct",
        icon = if (up) Icons.AutoMirrored.Rounded.TrendingUp else Icons.AutoMirrored.Rounded.TrendingDown,
        container = if (up) semantic.overdue.copy(alpha = 0.12f) else semantic.safeContainer,
        content = if (up) semantic.overdue else semantic.safe,
    )
}

@Composable
private fun SetupPrompt(onClick: () -> Unit) {
    HearthCard(
        onClick = onClick,
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.padding(horizontal = Spacing.page, vertical = Spacing.xs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Icon(Icons.Rounded.AutoAwesome, null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
            Column(Modifier.weight(1f)) {
                Text("让管家开始工作", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                Text(
                    "告诉它家里的情况和目标，再开启需要的信息来源，大约 3 分钟",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                )
            }
        }
    }
}

internal fun money(v: Double): String =
    if (v >= 10_000) "¥%.1f万".format(v / 10_000) else "¥%,.2f".format(v).removeSuffix(".00")
