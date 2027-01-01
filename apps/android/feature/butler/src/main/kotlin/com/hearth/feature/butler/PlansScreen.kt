package com.hearth.feature.butler

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.StewardRepository
import com.hearth.core.designsystem.component.EmptyState
import com.hearth.core.designsystem.component.ErrorState
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.component.rememberHaptics
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.Plan
import com.hearth.core.ui.LocalSessionUi
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import javax.inject.Inject

@Serializable
data object PlansDestination

data class PlansUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val filter: String = "active",
    val plans: List<Plan> = emptyList(),
    val error: String? = null,
)

@HiltViewModel
class PlansViewModel @Inject constructor(private val repo: StewardRepository) : ViewModel() {
    private val _state = MutableStateFlow(PlansUiState())
    val state: StateFlow<PlansUiState> = _state.asStateFlow()

    fun load(filter: String = _state.value.filter, pull: Boolean = false) {
        _state.update { it.copy(filter = filter, refreshing = pull, error = null) }
        viewModelScope.launch {
            repo.plans(filter)
                .onSuccess { list -> _state.update { it.copy(loading = false, refreshing = false, plans = list) } }
                .onFailure { e -> _state.update { it.copy(loading = false, refreshing = false, error = e.message) } }
        }
    }

    /** 勾选里程碑（乐观更新）。 */
    fun toggle(plan: Plan, index: Int, done: Boolean) {
        _state.update { s ->
            s.copy(plans = s.plans.map { p -> if (p.id != plan.id) p else p.copy(milestones = p.milestones.mapIndexed { i, m -> if (i == index) m.copy(done = done) else m }) })
        }
        viewModelScope.launch {
            repo.toggleMilestone(plan.id, index, done)
                .onSuccess { p -> _state.update { s -> s.copy(plans = s.plans.map { if (it.id == p.id) p else it }) } }
                .onFailure { load() }
        }
    }

    fun setStatus(plan: Plan, status: String) {
        viewModelScope.launch { repo.setPlanStatus(plan.id, status).onSuccess { load() } }
    }
}

/**
 * 计划（docs/BENCHMARK_MUSE.md M1）：一个目标拆成里程碑，由管家推进。
 * 每张卡片：进度条、下一步、里程碑清单（可勾）、最近进展；新计划在对话里说一句就行。
 */
@Composable
fun PlansRoute(onBack: () -> Unit, onNewPlan: () -> Unit, viewModel: PlansViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.load() }
    Scaffold(
        topBar = { HearthTopBar("计划", onBack = onBack) },
        floatingActionButton = {
            ExtendedFloatingActionButton(onClick = onNewPlan, icon = { Icon(Icons.Rounded.Flag, null) }, text = { Text("定个新计划") })
        },
    ) { padding ->
        PullToRefreshBox(state.refreshing, { viewModel.load(pull = true) }, Modifier.padding(padding).fillMaxSize()) {
            LazyColumn(
                contentPadding = PaddingValues(start = Spacing.page, end = Spacing.page, top = Spacing.xs, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
                modifier = Modifier.fillMaxSize(),
            ) {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        listOf("active" to "进行中", "done" to "已完成", "all" to "全部").forEach { (id, label) ->
                            FilterChip(selected = state.filter == id, onClick = { viewModel.load(id) }, label = { Text(label) })
                        }
                    }
                }
                when {
                    state.loading -> item { SkeletonList() }
                    state.error != null && state.plans.isEmpty() -> item { ErrorState(state.error.orEmpty(), { viewModel.load() }) }
                    state.plans.isEmpty() -> item {
                        EmptyState(
                            icon = Icons.Rounded.Flag,
                            title = "还没有计划",
                            body = "跟管家说一个需要一段时间才能达成的结果，比如“今年存下 5 万”“孩子期末数学到 90”，它会拆成里程碑并帮你推进。",
                        )
                    }
                    else -> items(state.plans, key = { it.id }) { p ->
                        PlanCard(p, onToggle = { i, d -> viewModel.toggle(p, i, d) }, onStatus = { viewModel.setStatus(p, it) }, modifier = Modifier.animateItem())
                    }
                }
            }
        }
    }
}

@Composable
private fun PlanCard(plan: Plan, onToggle: (Int, Boolean) -> Unit, onStatus: (String) -> Unit, modifier: Modifier = Modifier) {
    val haptics = rememberHaptics()
    val time = LocalSessionUi.current.time
    var menu by remember { mutableStateOf(false) }
    val total = plan.milestones.size.coerceAtLeast(1)
    HearthCard(modifier = modifier.animateContentSize()) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(plan.title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f, fill = false))
                    when (plan.status) {
                        "done" -> Tag("已完成", container = HearthTheme.semantic.safeContainer, content = HearthTheme.semantic.safe)
                        "paused" -> Tag("暂停")
                        "dropped" -> Tag("已放弃")
                    }
                }
                plan.why?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, contentDescription = "更多操作") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (plan.status == "active") DropdownMenuItem(text = { Text("暂停") }, onClick = { menu = false; onStatus("paused") })
                if (plan.status == "paused") DropdownMenuItem(text = { Text("继续") }, onClick = { menu = false; onStatus("active") })
                if (plan.status != "dropped") DropdownMenuItem(text = { Text("放弃") }, onClick = { menu = false; onStatus("dropped") })
            }
        }
        Row(Modifier.padding(top = Spacing.xs), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            LinearProgressIndicator(progress = { plan.doneCount.toFloat() / total }, modifier = Modifier.weight(1f).height(6.dp))
            Text("${plan.doneCount}/${plan.milestones.size}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        plan.next?.takeIf { plan.status == "active" }?.let {
            Text("下一步：$it", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = Spacing.xs))
        }
        Column(Modifier.padding(top = Spacing.xs)) {
            plan.milestones.forEachIndexed { i, m ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .toggleable(value = m.done, role = Role.Checkbox, onValueChange = { d ->
                            if (d) haptics.confirm() else haptics.tick()
                            onToggle(i, d)
                        }),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = m.done, onCheckedChange = null)
                    Text(
                        m.title,
                        style = MaterialTheme.typography.bodyMedium,
                        textDecoration = if (m.done) TextDecoration.LineThrough else null,
                        color = if (m.done) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    m.due?.let { Text(it.drop(5), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
        plan.progress.lastOrNull()?.let { pr ->
            Text(
                "${time.ago(pr.at)}：${pr.note}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = Spacing.xs),
            )
        }
    }
}
