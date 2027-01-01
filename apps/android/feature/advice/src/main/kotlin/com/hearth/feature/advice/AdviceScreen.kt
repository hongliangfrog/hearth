package com.hearth.feature.advice

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.HelpOutline
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hearth.core.designsystem.component.ContentWidth
import com.hearth.core.designsystem.component.ErrorState
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.SkeletonBlock
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.GlassShape
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.AdviceViewDto
import com.hearth.core.ui.TextSanitizer

/** 建议页路由：收集 ViewModel 状态与事件。 */
@Composable
fun AdviceRoute(
    onBack: () -> Unit,
    onDiscuss: (AdviceDiscuss) -> Unit,
    viewModel: AdviceViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) {
        viewModel.eventFlow.collect { e ->
            when (e) {
                is AdviceEvent.Message -> snackbar.showSnackbar(TextSanitizer.sanitize(e.text))
            }
        }
    }
    AdviceScreen(
        state = state,
        snackbar = snackbar,
        onBack = onBack,
        onRetry = { viewModel.open(regenerate = false) },
        onRegenerate = viewModel::regenerate,
        onSelectVersion = viewModel::selectVersion,
        onTogglePerspective = viewModel::togglePerspective,
        onToggleEvidence = viewModel::toggleEvidence,
        onRunStep = viewModel::runPlan,
        onRunAll = viewModel::runAll,
        onDiscuss = { q ->
            viewModel.discussionTarget(q)?.let { (cid, prefill) ->
                onDiscuss(
                    AdviceDiscuss(
                        conversationId = cid,
                        prefill = prefill,
                        kind = state.view?.subject?.kind.orEmpty(),
                        id = state.view?.subject?.id,
                        title = state.view?.subject?.title.orEmpty(),
                        version = state.selectedVersion,
                    ),
                )
            }
        },
    )
}

@Composable
fun AdviceScreen(
    state: AdviceUiState,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onRegenerate: () -> Unit,
    onSelectVersion: (Int) -> Unit,
    onTogglePerspective: (Int) -> Unit,
    onToggleEvidence: () -> Unit,
    onRunStep: (Int) -> Unit,
    onRunAll: () -> Unit,
    onDiscuss: (String?) -> Unit,
) {
    val view = state.view
    val canDiscuss = (state.conversationId.ifBlank { view?.conversationId.orEmpty() }).isNotBlank()
    Scaffold(
        containerColor = Color.Transparent,
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (state.phase == AdvicePhase.Ready && view != null && canDiscuss) {
                DiscussBar(
                    busy = false,
                    onContinue = { onDiscuss(null) },
                )
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            AdviceHeader(
                title = if (view != null) subjectKindLabel(view.subject.kind) else "专家建议",
                version = view?.version ?: 0,
                versions = view?.versions.orEmpty(),
                selected = state.selectedVersion,
                onSelect = onSelectVersion,
                onBack = onBack,
            )
            when (state.phase) {
                AdvicePhase.Opening -> SkeletonBody(count = 4, caption = "正在打开专家建议…")
                AdvicePhase.Skeleton -> SkeletonBody(
                    count = 5,
                    caption = if (state.timedOut) "还在整理，好了会通知你" else "正在请几位专业顾问一起看…",
                )
                AdvicePhase.Failed -> ErrorState(state.error ?: "这件事现在取不到专家建议", onRetry)
                AdvicePhase.Ready -> if (view == null || view.current == null) {
                    ErrorState("这份建议还没有内容", onRetry)
                } else {
                    AdviceBody(
                        view = view,
                        state = state,
                        onRegenerate = onRegenerate,
                        onTogglePerspective = onTogglePerspective,
                        onToggleEvidence = onToggleEvidence,
                        onRunStep = onRunStep,
                        onRunAll = onRunAll,
                        onQuestion = { onDiscuss(it) },
                    )
                }
            }
        }
    }
}

/** 顶部：返回 + 「专家建议」+ 版本下拉。 */
@Composable
private fun AdviceHeader(
    title: String,
    version: Int,
    versions: List<com.hearth.core.model.AdviceVersionInfoDto>,
    selected: Int,
    onSelect: (Int) -> Unit,
    onBack: () -> Unit,
) {
    val g = HearthTheme.glass
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = Spacing.xs, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回", tint = g.ink)
        }
        Column(Modifier.weight(1f)) {
            Text("专家建议", style = MaterialTheme.typography.titleMedium, color = g.ink)
            Text(title, style = MaterialTheme.typography.labelMedium, color = g.inkSoft)
        }
        if (version > 0) {
            Box {
                TextButton(onClick = { menu = versions.size > 1 }) {
                    Text("第 $selected 版", color = g.accent)
                    Icon(Icons.Outlined.ExpandMore, null, tint = g.accent, modifier = Modifier.size(18.dp))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    versions.forEach { v ->
                        val note = v.changeNote?.let { " · $it" }.orEmpty()
                        DropdownMenuItem(
                            text = { Text("第 ${v.version} 版$note") },
                            onClick = { menu = false; onSelect(v.version) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AdviceBody(
    view: AdviceViewDto,
    state: AdviceUiState,
    onRegenerate: () -> Unit,
    onTogglePerspective: (Int) -> Unit,
    onToggleEvidence: () -> Unit,
    onRunStep: (Int) -> Unit,
    onRunAll: () -> Unit,
    onQuestion: (String) -> Unit,
) {
    val cur = view.current ?: return
    val g = HearthTheme.glass
    val labelOf = remember(cur.disciplines) { cur.disciplines.associate { it.id to it.label } }
    val listPadding = PaddingValues(start = Spacing.page, end = Spacing.page, top = Spacing.xs, bottom = 24.dp)
    LazyColumn(contentPadding = listPadding, verticalArrangement = Arrangement.spacedBy(Spacing.sm), modifier = Modifier.fillMaxSize()) {
        item { SubjectTagLine("${subjectKindLabel(view.subject.kind)} · ${TextSanitizer.sanitize(view.subject.title)}") }

        if (view.stale) {
            item { StaleBanner(onRegenerate) }
        }

        // ② 综合结论卡
        item {
            HearthCard {
                Text("综合结论", style = MaterialTheme.typography.labelMedium, color = g.inkSoft)
                Text(
                    TextSanitizer.sanitize(cur.summary),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = g.ink,
                    modifier = Modifier.padding(top = 4.dp),
                )
                if (cur.because.isNotEmpty()) {
                    Text("因为你", style = MaterialTheme.typography.labelMedium, color = g.inkSoft, modifier = Modifier.padding(top = Spacing.sm))
                    cur.because.forEach { b ->
                        Text("· ${TextSanitizer.sanitize(b)}", style = MaterialTheme.typography.bodyMedium, color = g.inkSoft, modifier = Modifier.padding(top = 2.dp))
                    }
                }
            }
        }

        // ③ 专业视角
        item { SectionHeader("专业视角", count = cur.perspectives.size, modifier = Modifier.padding(top = Spacing.sm)) }
        items(cur.perspectives.size) { idx ->
            val p = cur.perspectives[idx]
            PerspectiveCard(
                label = labelOf[p.discipline] ?: p.discipline,
                accent = disciplineColor(p.discipline),
                headline = TextSanitizer.sanitize(p.headline),
                points = p.points.map { TextSanitizer.sanitize(it) },
                risk = p.risk?.let { TextSanitizer.sanitize(it) },
                expanded = idx in state.expanded,
                onToggle = { onTogglePerspective(idx) },
            )
        }

        // ④ 取舍
        if (cur.tradeoffs.isNotEmpty()) {
            item { SectionHeader("取舍", modifier = Modifier.padding(top = Spacing.sm)) }
            items(cur.tradeoffs.size) { i ->
                val t = cur.tradeoffs[i]
                HearthCard {
                    val left = t.between.joinToString(" × ") { labelOf[it] ?: it }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        Text(left, style = MaterialTheme.typography.labelLarge, color = g.accent, modifier = Modifier.widthIn(min = 72.dp))
                        Text(TextSanitizer.sanitize(t.text), style = MaterialTheme.typography.bodyMedium, color = g.ink, modifier = Modifier.weight(1f))
                    }
                }
            }
        }

        // ⑤ 行动计划
        if (cur.plan.isNotEmpty()) {
            item { SectionHeader("行动计划", count = cur.plan.size, modifier = Modifier.padding(top = Spacing.sm)) }
            items(cur.plan.size) { i ->
                val step = cur.plan[i]
                PlanStepCard(
                    index = i + 1,
                    step = TextSanitizer.sanitize(step.step),
                    who = whoLabel(step.who),
                    due = step.due,
                    actionable = step.actionable,
                    busy = i in state.busySteps,
                    onRun = { onRunStep(i) },
                )
            }
            if (actionableStepIndexes(view).isNotEmpty()) {
                item {
                    Button(onClick = onRunAll, enabled = !state.runningAll, modifier = Modifier.fillMaxWidth()) {
                        if (state.runningAll) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        else Icon(Icons.Outlined.AutoAwesome, null, modifier = Modifier.size(16.dp))
                        Text(if (state.runningAll) "正在排…" else "  一键排好", modifier = Modifier.padding(start = 4.dp))
                    }
                }
            }
        }

        // ⑥ 待你回答
        if (cur.questions.isNotEmpty()) {
            item { SectionHeader("待你回答", modifier = Modifier.padding(top = Spacing.sm)) }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs), modifier = Modifier.fillMaxWidth()) {
                    cur.questions.forEach { q ->
                        AssistChip(
                            onClick = { onQuestion(q) },
                            label = { Text(TextSanitizer.sanitize(q), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            leadingIcon = { Icon(Icons.Rounded.HelpOutline, null, modifier = Modifier.size(16.dp)) },
                        )
                    }
                }
            }
        }

        // ⑦ 依据与免责声明
        item {
            HearthCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                    modifier = Modifier.clickable { onToggleEvidence() }.fillMaxWidth(),
                ) {
                    Text("依据", style = MaterialTheme.typography.titleSmall, color = g.ink, modifier = Modifier.weight(1f))
                    Icon(if (state.showEvidence) Icons.Rounded.Check else Icons.Outlined.ExpandMore, null, tint = g.inkSoft, modifier = Modifier.size(18.dp))
                }
                if (state.showEvidence) {
                    if (cur.evidence.isEmpty()) Text("这次没有额外引用来源", style = MaterialTheme.typography.bodyMedium, color = g.inkSoft, modifier = Modifier.padding(top = 4.dp))
                    cur.evidence.forEach { e ->
                        val at = e.at?.let { " · $it" }.orEmpty()
                        Text("· ${TextSanitizer.sanitize(e.label)}$at", style = MaterialTheme.typography.bodySmall, color = g.inkSoft, modifier = Modifier.padding(top = 2.dp))
                    }
                }
                cur.disclaimer?.let {
                    Text(TextSanitizer.sanitize(it), style = MaterialTheme.typography.bodySmall, color = g.inkSoft, modifier = Modifier.padding(top = Spacing.sm))
                }
            }
        }
    }
}

@Composable
private fun SubjectTagLine(text: String) {
    val g = HearthTheme.glass
    Tag(text, container = g.cardStrong, content = g.inkSoft)
}

@Composable
private fun StaleBanner(onRegenerate: () -> Unit) {
    val g = HearthTheme.glass
    HearthCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Column(Modifier.weight(1f)) {
                Text("情况有变 · 重新看一下", style = MaterialTheme.typography.titleSmall, color = HearthTheme.semantic.overdue)
                Text("这件事的信息有更新，建议可能已经不是最新", style = MaterialTheme.typography.bodySmall, color = g.inkSoft)
            }
            TextButton(onClick = onRegenerate) { Text("重新生成", color = g.accent) }
        }
    }
}

@Composable
private fun PerspectiveCard(
    label: String,
    accent: Color,
    headline: String,
    points: List<String>,
    risk: String?,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val g = HearthTheme.glass
    HearthCard {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle),
        ) {
            Box(Modifier.size(8.dp).background(accent, RoundedCornerShape(4.dp)))
            Tag(label, container = accent.copy(alpha = 0.16f), content = accent)
            Text(headline, style = MaterialTheme.typography.titleSmall, color = g.ink, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Outlined.ExpandMore, null, tint = g.inkSoft, modifier = Modifier.size(18.dp))
        }
        if (expanded) {
            points.forEach { p ->
                Text("· $p", style = MaterialTheme.typography.bodyMedium, color = g.ink, modifier = Modifier.padding(top = 6.dp))
            }
            risk?.let {
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Rounded.HelpOutline, null, tint = HearthTheme.semantic.overdue, modifier = Modifier.size(16.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = HearthTheme.semantic.overdue, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun PlanStepCard(
    index: Int,
    step: String,
    who: String,
    due: String?,
    actionable: Boolean,
    busy: Boolean,
    onRun: () -> Unit,
) {
    val g = HearthTheme.glass
    HearthCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Box(Modifier.size(24.dp).background(g.accent, CircleShape), contentAlignment = Alignment.Center) {
                Text("$index", color = g.accentOn, style = MaterialTheme.typography.labelMedium)
            }
            Column(Modifier.weight(1f)) {
                Text(step, style = MaterialTheme.typography.bodyMedium, color = g.ink)
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs), modifier = Modifier.padding(top = 4.dp)) {
                    Tag(who, container = g.cardStrong, content = g.inkSoft)
                    due?.let { Tag(it, container = g.cardStrong, content = g.inkSoft) }
                }
            }
            if (actionable) {
                OutlinedButton(onClick = onRun, enabled = !busy) {
                    if (busy) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                    else Icon(Icons.Rounded.PlayArrow, null, modifier = Modifier.size(16.dp))
                    Text(if (busy) " " else "  办", color = g.accent)
                }
            }
        }
    }
}

@Composable
private fun DiscussBar(busy: Boolean, onContinue: () -> Unit) {
    val g = HearthTheme.glass
    Surface(color = g.solid, tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
        Button(onClick = onContinue, enabled = !busy, modifier = Modifier.fillMaxWidth().padding(Spacing.sm)) {
            Icon(Icons.Outlined.AutoAwesome, null, modifier = Modifier.size(18.dp))
            Text("  继续讨论", modifier = Modifier.padding(start = 4.dp))
        }
    }
}

@Composable
private fun SkeletonBody(count: Int, caption: String) {
    val g = HearthTheme.glass
    Column(Modifier.fillMaxSize().padding(horizontal = Spacing.page, vertical = Spacing.sm)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm), modifier = Modifier.padding(bottom = Spacing.md)) {
            Icon(Icons.Outlined.AutoAwesome, null, tint = g.accent)
            Text(caption, style = MaterialTheme.typography.bodyMedium, color = g.inkSoft)
        }
        repeat(count) { SkeletonBlock(Modifier.padding(bottom = Spacing.sm), height = (72 + it * 8).dp) }
    }
}

// ---------------- 颜色 ----------------

/** 专业固定配色（SPEC §13.10：颜色按专业固定映射）。深浅色都可读的中间饱和色。 */
private fun disciplineColor(discipline: String): Color = when (discipline) {
    "planning" -> Color(0xFF3B82F6)
    "finance" -> Color(0xFF0EA5E9)
    "travel" -> Color(0xFF14B8A6)
    "health" -> Color(0xFFEF4444)
    "nutrition" -> Color(0xFF22C55E)
    "psychology" -> Color(0xFFA855F7)
    "family" -> Color(0xFFEC4899)
    "education" -> Color(0xFF6366F1)
    "career" -> Color(0xFFF59E0B)
    "law" -> Color(0xFF64748B)
    "tax" -> Color(0xFF0D9488)
    "investment" -> Color(0xFFCA8A04)
    "home" -> Color(0xFF84CC16)
    "vehicle" -> Color(0xFF06B6D4)
    "social" -> Color(0xFFFB7185)
    "risk" -> Color(0xFFF97316)
    else -> Color(0xFF3B82F6)
}
