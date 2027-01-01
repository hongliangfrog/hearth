package com.hearth.feature.butler

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hearth.core.designsystem.component.ErrorState
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.Goal
import com.hearth.core.model.GoalTier
import com.hearth.core.ui.LocalSessionUi

/**
 * 家庭目标（docs/BUTLER_VISION.md 第 2–3 章）：
 * 重点（主动推进）/ 守望（留意异常）/ 休眠（能力或数据还不够）三层；
 * 每个目标展示“管家会做什么”“需要哪些信息”“还缺什么能力”。只有管理员可以调整层级。
 */
@Composable
fun GoalsRoute(onBack: () -> Unit, viewModel: GoalsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) { viewModel.messageFlow.collect { snackbar.showSnackbar(it) } }
    val error = state.error
    Scaffold(
        topBar = { HearthTopBar("家庭目标", onBack = onBack, subtitle = { TopSubtitle(state) }) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        when {
            state.loading -> SkeletonList(Modifier.padding(padding))
            error != null -> ErrorState(error, viewModel::load, Modifier.padding(padding))
            else -> GoalsList(state, Modifier.padding(padding), onTier = viewModel::setTier)
        }
    }
}

@Composable
private fun TopSubtitle(state: GoalsUiState) {
    if (state.loading) return
    Text(
        "重点 ${state.focusCount}/${state.maxFocus} · 共 ${state.goals.size} 个目标",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun GoalsList(state: GoalsUiState, modifier: Modifier, onTier: (Goal, GoalTier?) -> Unit) {
    val admin = LocalSessionUi.current.isAdmin
    LazyColumn(
        modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        item {
            Text(
                "这些目标是管家的“宪章”：它围绕重点目标主动做事，对守望目标只在有异常时提醒。能力还不够的目标会先休眠，等模型或数据准备好再唤醒。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.page, vertical = Spacing.xs),
            )
        }
        if (state.wakeable.isNotEmpty() && admin) {
            item(key = "wake-h") { SectionHeader("可以唤醒", count = state.wakeable.size, modifier = Modifier.padding(top = Spacing.sm)) }
            items(state.wakeable, key = { "w-${it.id}" }) { g ->
                WakeCard(g, busy = g.id in state.busy, onWake = { onTier(g, GoalTier.Watch) }, modifier = Modifier.padding(horizontal = Spacing.page))
            }
        }
        GoalTier.entries.forEach { tier ->
            val list = state.byTier(tier)
            if (list.isEmpty()) return@forEach
            item(key = "h-$tier") {
                SectionHeader(tierTitle(tier), count = list.size, modifier = Modifier.padding(top = Spacing.md))
            }
            items(list, key = { it.id }) { g ->
                GoalCard(
                    goal = g,
                    domain = state.domains[g.domain] ?: g.domain,
                    editable = admin,
                    busy = g.id in state.busy,
                    onTier = { t -> onTier(g, t) },
                    modifier = Modifier.padding(horizontal = Spacing.page).animateItem(),
                )
            }
        }
    }
}

private fun tierTitle(t: GoalTier) = when (t) {
    GoalTier.Focus -> "重点 · 主动推进"
    GoalTier.Watch -> "守望 · 有异常才提醒"
    GoalTier.Dormant -> "休眠 · 等能力就绪"
}

private fun tierIcon(t: GoalTier): ImageVector = when (t) {
    GoalTier.Focus -> Icons.Rounded.Flag
    GoalTier.Watch -> Icons.Rounded.Visibility
    GoalTier.Dormant -> Icons.Rounded.Bedtime
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GoalCard(
    goal: Goal,
    domain: String,
    editable: Boolean,
    busy: Boolean,
    onTier: (GoalTier?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by rememberSaveable(goal.id) { mutableStateOf(false) }
    val focus = goal.effectiveTier == GoalTier.Focus
    HearthCard(
        onClick = { expanded = !expanded },
        color = if (focus) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.semantics { stateDescription = if (expanded) "已展开" else "已收起" },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Icon(
                tierIcon(goal.effectiveTier),
                contentDescription = goal.effectiveTier.label,
                tint = if (focus) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(goal.title, style = MaterialTheme.typography.titleSmall)
                val activity = goal.activity
                Text(
                    listOfNotNull(
                        domain,
                        goal.owner.takeIf { it != "household" },
                        activity?.takeIf { it.open + it.done > 0 }?.let { "进行中 ${it.open} · 已完成 ${it.done}" },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        AnimatedVisibility(expanded) {
            Column(Modifier.padding(top = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                goal.why?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (goal.does.isNotEmpty()) {
                    Label("管家会做")
                    goal.does.forEach { d ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("·", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                            Text(d, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                if (goal.sources.isNotEmpty()) {
                    Label("需要的信息")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        goal.sources.forEach { Tag(sourceLabel(it)) }
                    }
                }
                if (goal.missing.isNotEmpty()) {
                    Label("还缺的能力")
                    goal.missing.forEach { m ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Rounded.Lock, null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                m.label + (m.score?.let { " · 当前 ${(it * 100).toInt()} 分" } ?: " · 未评测"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (editable) {
                    Spacer(Modifier.height(Spacing.xxs))
                    TierPicker(goal, busy, onTier)
                }
            }
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = Spacing.xxs))
}

/** 三段式层级选择；缺能力时只能休眠（按钮禁用并说明原因）。 */
@Composable
private fun TierPicker(goal: Goal, busy: Boolean, onTier: (GoalTier?) -> Unit) {
    val locked = goal.missing.isNotEmpty()
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        GoalTier.entries.forEachIndexed { i, t ->
            SegmentedButton(
                selected = goal.effectiveTier == t,
                onClick = { if (goal.effectiveTier != t) onTier(t) },
                enabled = !busy && (!locked || t == GoalTier.Dormant),
                shape = SegmentedButtonDefaults.itemShape(i, GoalTier.entries.size),
                modifier = Modifier.semantics { role = Role.RadioButton },
                label = { Text(t.label) },
            )
        }
    }
    if (goal.declaredTier != goal.effectiveTier && !locked) {
        TextButton(onClick = { onTier(null) }, enabled = !busy) { Text("恢复默认（${goal.declaredTier.label}）") }
    }
}

@Composable
private fun WakeCard(goal: Goal, busy: Boolean, onWake: () -> Unit, modifier: Modifier = Modifier) {
    val s = HearthTheme.semantic
    HearthCard(color = s.safeContainer.copy(alpha = 0.6f), modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Icon(Icons.Rounded.CheckCircle, null, tint = s.safe)
            Column(Modifier.weight(1f)) {
                Text(goal.title, style = MaterialTheme.typography.titleSmall)
                Text("需要的能力已经达标，可以开始留意", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = onWake, enabled = !busy) { Text("唤醒") }
        }
    }
}

internal fun sourceLabel(id: String): String = when (id) {
    "sms" -> "短信"
    "notification" -> "系统通知"
    "calendar" -> "日历"
    "photos" -> "相册"
    "share" -> "分享"
    "usage" -> "应用使用"
    "location" -> "到家离家"
    "health" -> "健康数据"
    "contacts" -> "联系人"
    "call_log" -> "通话记录"
    "email" -> "邮箱"
    "manual" -> "手动记录"
    else -> id
}
