package com.hearth.feature.butler

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Rule
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.MindRepository
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.component.ButtonStyle
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.component.rememberHaptics
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.network.DecisionMemo
import com.hearth.core.network.Insight
import com.hearth.core.ui.HomeNavigator
import com.hearth.core.ui.HomeSection
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class MindHomeState(
    val insights: List<Insight> = emptyList(),
    val decisions: List<DecisionMemo> = emptyList(),
    /** 正在提交的条目 ID */
    val busy: Set<String> = emptySet(),
    val message: String? = null,
)

/** 发现与决策（今天页区块和“管家发现”页共用）。 */
@HiltViewModel
class MindHomeViewModel @Inject constructor(private val mind: MindRepository) : ViewModel() {
    private val _state = MutableStateFlow(MindHomeState())
    val state: StateFlow<MindHomeState> = _state.asStateFlow()

    fun load() {
        viewModelScope.launch {
            val i = async { mind.insights() }
            val d = async { mind.decisions() }
            val insights = i.await().getOrNull()
            val decisions = d.await().getOrNull()
            _state.update {
                it.copy(
                    insights = insights ?: it.insights,
                    decisions = decisions?.filter { m -> m.open } ?: it.decisions,
                )
            }
        }
    }

    /** 有用 / 没用 / 别再提：没用和别再提立即从列表收起，管家据此调整这类发现的权重。 */
    fun feedback(insight: Insight, verdict: String) {
        if (verdict != "useful") _state.update { s -> s.copy(insights = s.insights.filterNot { it.id == insight.id }) }
        viewModelScope.launch {
            mind.insightFeedback(insight.id, verdict)
                .onSuccess {
                    toast(
                        when (verdict) {
                            "useful" -> "收到，这类发现会多留意"
                            "never" -> "以后不再提这类"
                            else -> "已收起"
                        },
                    )
                }
                .onFailure { e -> toast(e.message ?: "反馈没有送达") }
        }
    }

    fun act(insight: Insight, index: Int) {
        _state.update { it.copy(busy = it.busy + insight.id) }
        viewModelScope.launch {
            mind.actOnInsight(insight.id, index)
                .onSuccess {
                    _state.update { s -> s.copy(busy = s.busy - insight.id, insights = s.insights.filterNot { it.id == insight.id }) }
                    toast("已交给管家：${insight.actions.getOrNull(index)?.label ?: insight.title}")
                }
                .onFailure { e ->
                    _state.update { it.copy(busy = it.busy - insight.id) }
                    toast(e.message ?: "没有交出去，稍后再试")
                }
        }
    }

    fun choose(memo: DecisionMemo, option: String, note: String?) {
        _state.update { it.copy(busy = it.busy + memo.id) }
        viewModelScope.launch {
            mind.choose(memo.id, option, note)
                .onSuccess {
                    _state.update { s -> s.copy(busy = s.busy - memo.id, decisions = s.decisions.filterNot { it.id == memo.id }) }
                    val title = memo.memo.options.firstOrNull { it.id == option }?.title ?: option
                    toast("定了：$title。管家接着办")
                }
                .onFailure { e ->
                    _state.update { it.copy(busy = it.busy - memo.id) }
                    toast(e.message ?: "没有提交成功")
                    load()
                }
        }
    }

    fun scan() {
        viewModelScope.launch {
            mind.scan()
                .onSuccess { n ->
                    toast(if (n > 0) "新发现 $n 件事" else "暂时没有新发现")
                    load()
                }
                .onFailure { e -> toast(e.message ?: "检查失败") }
        }
    }

    private fun toast(text: String) {
        _state.update { it.copy(message = text) }
        viewModelScope.launch {
            delay(3_000)
            _state.update { if (it.message == text) it.copy(message = null) else it }
        }
    }
}

/**
 * 今天页“等你决定 + 管家发现”区块（order 140：在“需要你处理”之后、管家简报之前）。
 * 没有内容时不占位置。
 */
class InsightSection @Inject constructor() : HomeSection {
    override val key = "mind-insights"
    override val order = 140

    @Composable
    override fun Content(refreshKey: Int, navigator: HomeNavigator) {
        val vm: MindHomeViewModel = hiltViewModel()
        val state by vm.state.collectAsStateWithLifecycle()
        LaunchedEffect(refreshKey) { vm.load() }
        if (state.insights.isEmpty() && state.decisions.isEmpty() && state.message == null) return

        Column(Modifier.fillMaxWidth().padding(top = Spacing.md).animateContentSize()) {
            if (state.decisions.isNotEmpty()) {
                SectionHeader("等你决定", count = state.decisions.size)
                Column(Modifier.padding(horizontal = Spacing.page, vertical = Spacing.xs), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    state.decisions.take(3).forEach { m ->
                        key(m.id) { DecisionCard(m, busy = m.id in state.busy, onChoose = { o, n -> vm.choose(m, o, n) }) }
                    }
                }
            }
            if (state.insights.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().padding(top = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
                    SectionHeader("管家发现", count = state.insights.size, modifier = Modifier.weight(1f))
                    TextButton(onClick = { navigator.openMind() }, modifier = Modifier.padding(end = Spacing.xs)) { Text("全部") }
                }
                Column(Modifier.padding(horizontal = Spacing.page, vertical = Spacing.xs), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    state.insights.take(3).forEach { i ->
                        key(i.id) {
                            InsightCard(i, busy = i.id in state.busy, onAct = { vm.act(i, it) }, onFeedback = { vm.feedback(i, it) })
                        }
                    }
                }
            }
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

/** 一条发现：标题、说明、依据、建议动作（点一下交给管家办）、反馈菜单。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun InsightCard(i: Insight, busy: Boolean, onAct: (Int) -> Unit, onFeedback: (String) -> Unit, modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    HearthCard(modifier = modifier.animateContentSize(), onClick = { expanded = !expanded }) {
        com.hearth.core.designsystem.component.CategoryTag("管家发现", Icons.Rounded.Lightbulb, com.hearth.core.designsystem.theme.Tone.Purple)
        Spacer(Modifier.height(Spacing.xs))
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Icon(Icons.Rounded.Lightbulb, null, tint = MaterialTheme.colorScheme.secondary, modifier = Modifier.padding(top = 2.dp).size(20.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(i.title, style = MaterialTheme.typography.titleSmall)
                Text(
                    i.body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (expanded && i.evidence.isNotEmpty()) {
                    Text("依据", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    i.evidence.take(5).forEach { e ->
                        Text("· ${e.text ?: e.ref}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            InsightMenu(onFeedback)
        }
        if (i.actions.isNotEmpty()) {
            FlowRow(Modifier.padding(top = Spacing.xs), horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                i.actions.take(3).forEachIndexed { idx, a ->
                    AssistChip(onClick = { if (!busy) onAct(idx) }, enabled = !busy, label = { Text(a.label) })
                }
            }
        }
    }
}

@Composable
private fun InsightMenu(onFeedback: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }, modifier = Modifier.size(32.dp).semantics { contentDescription = "反馈" }) {
        Icon(Icons.Rounded.MoreHoriz, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        listOf("useful" to "有用", "useless" to "没用，先收起", "never" to "别再提这类").forEach { (v, label) ->
            DropdownMenuItem(text = { Text(label) }, onClick = {
                open = false
                onFeedback(v)
            })
        }
    }
}

/**
 * 决策卡：目标、选项（利弊 / 花费 / 用时 / 风险）、推荐与理由、事实与假设。
 * 主人点一个选项（可附一句话）→ 管家按选择继续推进。
 */
@Composable
internal fun DecisionCard(m: DecisionMemo, busy: Boolean, onChoose: (String, String?) -> Unit, modifier: Modifier = Modifier) {
    val haptics = rememberHaptics()
    val c = m.memo
    var selected by remember(m.id) { mutableStateOf(c.recommend) }
    var note by remember(m.id) { mutableStateOf("") }
    var details by remember(m.id) { mutableStateOf(false) }
    HearthCard(modifier = modifier.animateContentSize()) {
        com.hearth.core.designsystem.component.CategoryTag("等你决定", Icons.Rounded.Rule, com.hearth.core.designsystem.theme.Tone.Blue)
        Spacer(Modifier.height(Spacing.xs))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            Icon(Icons.Rounded.Rule, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            Text(c.goal, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        }
        if (c.constraints.isNotEmpty()) {
            Text("约束：" + c.constraints.joinToString("；"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(Modifier.padding(top = Spacing.xs), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            c.options.forEach { o ->
                val isSel = selected == o.id
                HearthCard(
                    onClick = { haptics.tick(); selected = o.id },
                    color = if (isSel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        Text("${o.id}. ${o.title}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f, fill = false))
                        if (o.id == c.recommend) Tag("推荐", container = HearthTheme.semantic.safeContainer, content = HearthTheme.semantic.safe)
                    }
                    val meta = listOfNotNull(o.cost, o.time, o.risk?.let { "风险：$it" })
                    if (meta.isNotEmpty()) Text(meta.joinToString(" · "), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (o.pros.isNotEmpty()) Text("＋ " + o.pros.joinToString("；"), style = MaterialTheme.typography.bodySmall, color = HearthTheme.semantic.safe)
                    if (o.cons.isNotEmpty()) Text("－ " + o.cons.joinToString("；"), style = MaterialTheme.typography.bodySmall, color = HearthTheme.semantic.overdue)
                }
            }
        }
        if (c.why.isNotBlank()) {
            Text("为什么推荐 ${c.recommend}：${c.why}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = Spacing.xs))
        }
        if (c.facts.isNotEmpty() || c.assumptions.isNotEmpty() || c.risks.isNotEmpty()) {
            TextButton(onClick = { details = !details }) { Text(if (details) "收起依据" else "看依据、假设和风险") }
            if (details) {
                c.facts.forEach { f -> Text("事实：${f.text}（${f.source}）", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                c.assumptions.forEach { Text("假设：$it", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                c.risks.forEach { Text("风险：$it", style = MaterialTheme.typography.labelMedium, color = HearthTheme.semantic.overdue) }
            }
        }
        OutlinedTextField(
            value = note,
            onValueChange = { note = it.take(200) },
            placeholder = { Text("补充一句（可选）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = Spacing.xs),
        )
        HearthButton(
            text = "就选 $selected",
            onClick = {
                haptics.confirm()
                onChoose(selected, note)
            },
            enabled = selected.isNotBlank(),
            loading = busy,
            style = ButtonStyle.Filled,
            modifier = Modifier.fillMaxWidth().padding(top = Spacing.xs),
        )
    }
}
