package com.hearth.feature.butler

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.ThumbDown
import androidx.compose.material.icons.rounded.ThumbUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.ButlerRepository
import com.hearth.core.designsystem.component.EmptyState
import com.hearth.core.designsystem.component.ErrorState
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.HearthShape
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.JournalEntry
import com.hearth.core.ui.LocalSessionUi
import com.hearth.core.ui.engineLabel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class JournalUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val entries: List<JournalEntry> = emptyList(),
    val error: String? = null,
    val message: String? = null,
    /** 最近一次每周复盘的结论（docs/LEAP.md L4.3） */
    val review: String? = null,
)

@HiltViewModel
class JournalViewModel @Inject constructor(private val butler: ButlerRepository) : ViewModel() {
    private val _state = MutableStateFlow(JournalUiState())
    val state: StateFlow<JournalUiState> = _state.asStateFlow()

    init {
        load()
    }

    fun load(pull: Boolean = false) {
        _state.update { it.copy(refreshing = pull, error = null) }
        viewModelScope.launch {
            butler.feedbackSummary(7).onSuccess { s -> _state.update { it.copy(review = s.lastReview) } }
        }
        viewModelScope.launch {
            butler.journal(days = 14)
                .onSuccess { list -> _state.update { it.copy(loading = false, refreshing = false, entries = list) } }
                .onFailure { e -> _state.update { it.copy(loading = false, refreshing = false, error = e.message) } }
        }
    }

    /** 反馈（docs/LEAP.md L4.1）：先在本地更新，失败再回滚，按钮不等网络。 */
    fun rate(e: JournalEntry, signal: String, note: String? = null) {
        val before = e.verdict
        setVerdict(e.id, signal)
        viewModelScope.launch {
            butler.rateJournal(e.id, signal, note)
                .onSuccess { _state.update { it.copy(message = if (signal == "never") "记住了，以后不这样做" else "谢谢，管家会参考") } }
                .onFailure { err ->
                    setVerdict(e.id, before)
                    _state.update { it.copy(message = err.message ?: "没发出去") }
                }
        }
    }

    fun messageShown() = _state.update { it.copy(message = null) }

    private fun setVerdict(id: String, verdict: String?) =
        _state.update { s -> s.copy(entries = s.entries.map { if (it.id == id) it.copy(verdict = verdict) else it }) }
}

/**
 * 管家日志（docs/BUTLER_UPGRADE.md 3.3）：管家帮你做过的每一件事，按天分组。
 * 信任来自可见：主人看得到管家在干活，也能发现它做错的地方。
 */
@Composable
fun JournalRoute(onBack: () -> Unit, viewModel: JournalViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val error = state.error
    val snackbar = remember { SnackbarHostState() }
    var rating by remember { mutableStateOf<JournalEntry?>(null) }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            viewModel.messageShown()
        }
    }
    rating?.let { e ->
        FeedbackSheet(e, onDismiss = { rating = null }, onRate = { signal, note ->
            rating = null
            viewModel.rate(e, signal, note)
        })
    }
    Scaffold(topBar = { HearthTopBar("管家日志", onBack = onBack) }, snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        when {
            state.loading -> SkeletonList(Modifier.padding(padding))
            error != null && state.entries.isEmpty() -> ErrorState(error, { viewModel.load() }, Modifier.padding(padding))
            state.entries.isEmpty() -> EmptyState(
                icon = Icons.Rounded.AutoAwesome,
                title = "管家还没开始干活",
                body = "开启短信和通知后，它会自动记账、跟进快递和账单，每一件都记在这里",
                modifier = Modifier.padding(padding),
            )
            else -> PullToRefreshBox(state.refreshing, { viewModel.load(pull = true) }, Modifier.padding(padding).fillMaxSize()) {
                JournalList(state.entries, review = state.review, onRate = { rating = it })
            }
        }
    }
}

@Composable
private fun JournalList(entries: List<JournalEntry>, review: String?, onRate: (JournalEntry) -> Unit) {
    val time = LocalSessionUi.current.time
    // 按本地日期分组；“提醒了你”这类投放记录不算“做了事”，折叠到当天末尾
    val groups = remember(entries) {
        entries.groupBy { e -> time.parse(e.createdAt)?.toLocalDate() }
            .entries
            .sortedByDescending { it.key }
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
    ) {
        if (!review.isNullOrBlank()) {
            item(key = "review") {
                Surface(
                    shape = HearthShape.Card,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.padding(horizontal = Spacing.page, vertical = Spacing.sm),
                ) {
                    Column(Modifier.padding(Spacing.card), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                        Text("这周我学到了", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                        Text(review, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                }
            }
        }
        item(key = "hint") {
            Text(
                "点一条可以告诉管家做得好不好，它会据此调整。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.page),
            )
        }
        groups.forEach { (date, list) ->
            val work = list.count { it.kind != "nudge.sent" }
            item(key = "h-$date") {
                SectionHeader(
                    date?.let(time::relativeDay) ?: "更早",
                    count = work.takeIf { it > 0 },
                    modifier = Modifier.padding(top = Spacing.md, bottom = Spacing.xxs),
                )
            }
            items(list.sortedBy { it.kind == "nudge.sent" }, key = { it.id }) { e ->
                JournalRow(e, onRate = { onRate(e) }, modifier = Modifier.padding(horizontal = Spacing.page).animateItem())
            }
        }
    }
}

private data class KindStyle(val icon: ImageVector, val label: String)

@Composable
private fun kindStyle(kind: String): Pair<KindStyle, Color> {
    val s = HearthTheme.semantic
    val c = MaterialTheme.colorScheme
    return when (kind) {
        "txn.recorded" -> KindStyle(Icons.AutoMirrored.Rounded.ReceiptLong, "记账") to c.tertiary
        "matter.created" -> KindStyle(Icons.AutoMirrored.Rounded.PlaylistAdd, "跟进") to c.primary
        "matter.closed" -> KindStyle(Icons.Rounded.TaskAlt, "结案") to s.safe
        "nudge.sent" -> KindStyle(Icons.Rounded.NotificationsActive, "提醒") to c.onSurfaceVariant
        "insight" -> KindStyle(Icons.Rounded.Lightbulb, "发现") to s.overdue
        "goal.progress" -> KindStyle(Icons.Rounded.Flag, "进展") to c.primary
        "capture" -> KindStyle(Icons.Rounded.Inbox, "收下") to c.secondary
        else -> KindStyle(Icons.Rounded.AutoAwesome, "其他") to c.onSurfaceVariant
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun JournalRow(e: JournalEntry, onRate: () -> Unit, modifier: Modifier = Modifier) {
    val time = LocalSessionUi.current.time
    val (style, tint) = kindStyle(e.kind)
    val quiet = e.kind == "nudge.sent"
    // 主人自己做的事不需要评价
    val rateable = !e.actor.startsWith("member:")
    Row(
        modifier
            .then(
                if (rateable) Modifier.combinedClickable(onClick = onRate, onClickLabel = "评价这件事", onLongClick = onRate) else Modifier,
            )
            .padding(vertical = Spacing.xxs),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        Surface(shape = HearthShape.Chip, color = tint.copy(alpha = if (quiet) 0.06f else 0.12f)) {
            Icon(style.icon, contentDescription = style.label, tint = tint, modifier = Modifier.padding(6.dp).size(18.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(
                e.summary,
                style = MaterialTheme.typography.bodyMedium,
                color = if (quiet) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
                Text(time.time(e.createdAt), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                // 每条都标来源（R2.3）；旧服务端没有 source 时按 actor 兜底
                val source = e.source ?: when {
                    e.actor.startsWith("engine:") -> engineLabel(e.actor.removePrefix("engine:"))
                    e.actor.startsWith("member:") -> "你自己"
                    else -> null
                }
                source?.let { Tag(it) }
                when (e.verdict) {
                    "useful" -> Icon(Icons.Rounded.ThumbUp, "有用", tint = HearthTheme.semantic.safe, modifier = Modifier.size(14.dp))
                    "useless" -> Icon(Icons.Rounded.ThumbDown, "没用", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
                    "never" -> Icon(Icons.Rounded.Block, "别再这样", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(14.dp))
                }
            }
        }
    }
}

/** 对一件事的反馈：有用 / 没用 / 别再这样（可写原因，会变成管家必须遵守的规矩）。 */
@Composable
private fun FeedbackSheet(e: JournalEntry, onDismiss: () -> Unit, onRate: (String, String?) -> Unit) {
    var never by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("这件事做得怎么样？") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(e.summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!never) {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        FilterChip(selected = e.verdict == "useful", onClick = { onRate("useful", null) }, label = { Text("有用") },
                            leadingIcon = { Icon(Icons.Rounded.ThumbUp, null, Modifier.size(16.dp)) })
                        FilterChip(selected = e.verdict == "useless", onClick = { onRate("useless", null) }, label = { Text("没用") },
                            leadingIcon = { Icon(Icons.Rounded.ThumbDown, null, Modifier.size(16.dp)) })
                        FilterChip(selected = e.verdict == "never", onClick = { never = true }, label = { Text("别再这样") },
                            leadingIcon = { Icon(Icons.Rounded.Block, null, Modifier.size(16.dp)) })
                    }
                } else {
                    OutlinedTextField(
                        value = note,
                        onValueChange = { note = it.take(200) },
                        label = { Text("哪里不对？例如“快递不用每次都提醒”") },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("写下原因后，管家会把它记成规矩，以后都遵守。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            if (never) TextButton(onClick = { onRate("never", note) }) { Text("告诉管家") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (never) "取消" else "关闭") } },
    )
}
