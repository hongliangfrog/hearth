package com.hearth.feature.butler

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.RemoveCircleOutline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.TaskRepository
import com.hearth.core.designsystem.component.ButtonStyle
import com.hearth.core.designsystem.component.EmptyState
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.ButlerTask
import com.hearth.core.model.TaskStatus
import com.hearth.core.ui.LocalSessionUi
import com.hearth.core.ui.MarkdownText
import com.hearth.core.ui.engineLabel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

data class TasksUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val tasks: List<ButlerTask> = emptyList(),
    val sending: Boolean = false,
    val error: String? = null,
) {
    val active: List<ButlerTask> get() = tasks.filter { it.status.active }
    val finished: List<ButlerTask> get() = tasks.filterNot { it.status.active }
}

@HiltViewModel
class TasksViewModel @Inject constructor(private val repo: TaskRepository) : ViewModel() {
    private val _state = MutableStateFlow(TasksUiState())
    val state: StateFlow<TasksUiState> = _state.asStateFlow()
    private val messages = Channel<String>(Channel.BUFFERED)
    val messageFlow = messages.receiveAsFlow()
    private var poll: Job? = null

    init {
        load()
    }

    fun load(pull: Boolean = false) {
        _state.update { it.copy(refreshing = pull) }
        viewModelScope.launch {
            repo.list()
                .onSuccess { list -> _state.update { it.copy(loading = false, refreshing = false, tasks = list, error = null) } }
                .onFailure { e -> _state.update { it.copy(loading = false, refreshing = false, error = e.message) } }
            ensurePolling()
        }
    }

    /** 有进行中的任务时每 5 秒刷新一次，全部结束后停止。 */
    private fun ensurePolling() {
        if (_state.value.active.isEmpty() || poll?.isActive == true) return
        poll = viewModelScope.launch {
            while (isActive && _state.value.active.isNotEmpty()) {
                delay(5_000)
                repo.list().onSuccess { list -> _state.update { it.copy(tasks = list) } }
            }
        }
    }

    fun create(prompt: String, onCreated: () -> Unit) {
        if (prompt.isBlank()) return
        _state.update { it.copy(sending = true) }
        viewModelScope.launch {
            repo.create(prompt)
                .onSuccess { t ->
                    _state.update { s -> s.copy(sending = false, tasks = listOf(t) + s.tasks.filterNot { it.id == t.id }) }
                    onCreated()
                    messages.send("已交给管家，办好了会通知你")
                    ensurePolling()
                }
                .onFailure { e ->
                    _state.update { it.copy(sending = false) }
                    messages.send(e.message ?: "没交出去，稍后再试")
                }
        }
    }

    fun cancel(t: ButlerTask) {
        viewModelScope.launch {
            repo.cancel(t.id)
                .onSuccess { updated -> _state.update { s -> s.copy(tasks = s.tasks.map { if (it.id == updated.id) updated else it }) } }
                .onFailure { e -> messages.send(e.message ?: "取消失败") }
        }
    }
}

/**
 * 交代的事（docs/GAP_ANALYSIS.md 3.1）：把一件需要查资料、多步处理的事交给管家在后台办，
 * 不用守在对话里。办好后推送通知，结果在这里和对应的会话里都能看到，也可以接着追问。
 */
@Composable
fun TasksRoute(onBack: () -> Unit, onOpenConversation: (String) -> Unit, viewModel: TasksViewModel = hiltViewModel()) {
    val snackbar = remember { SnackbarHostState() }
    Scaffold(
        topBar = { HearthTopBar("交代的事", onBack = onBack) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        TasksContent(onOpenConversation, viewModel, snackbar, Modifier.padding(padding), showComposer = true)
    }
}

/**
 * 任务列表内容（无顶栏）：任务中心的“任务”分段复用。
 * 按 “正在办 / 今天 / 更早” 分组；showComposer 为 false 时不显示顶部的输入框（输入由全局输入胶囊承担）。
 */
@Composable
fun TasksContent(
    onOpenConversation: (String) -> Unit,
    viewModel: TasksViewModel = hiltViewModel(),
    snackbar: SnackbarHostState = remember { SnackbarHostState() },
    modifier: Modifier = Modifier,
    showComposer: Boolean = false,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) { viewModel.messageFlow.collect { snackbar.showSnackbar(it) } }
    var draft by rememberSaveable { mutableStateOf("") }
    val time = LocalSessionUi.current.time
    val todayFinished = remember(state.finished) {
        state.finished.partition { t -> (t.finishedAt ?: t.createdAt).let { time.parse(it)?.toLocalDate() == time.today() } }
    }

    Box(modifier.fillMaxSize()) {
        PullToRefreshBox(state.refreshing, { viewModel.load(pull = true) }, Modifier.fillMaxSize()) {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = if (showComposer) Spacing.xl else 200.dp),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs),
            ) {
                if (showComposer) item(key = "composer") {
                    Column(Modifier.padding(horizontal = Spacing.page, vertical = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        Text(
                            "需要查资料、比较、整理的事交给管家，它会在后台慢慢办，办好了通知你。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = draft,
                            onValueChange = { draft = it.take(4000) },
                            placeholder = { Text("例如：帮我比较一下孩子暑假的三个夏令营，按价格和口碑排个序") },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
                            maxLines = 6,
                        )
                        HearthButton(
                            "交给管家",
                            onClick = { viewModel.create(draft) { draft = "" } },
                            icon = Icons.AutoMirrored.Rounded.Send,
                            enabled = draft.isNotBlank(),
                            loading = state.sending,
                            modifier = Modifier.align(Alignment.End),
                        )
                    }
                }
                if (!state.loading && state.tasks.isEmpty()) {
                    item(key = "empty") {
                        EmptyState(
                            icon = Icons.Rounded.HourglassTop,
                            title = "还没有交代过事情",
                            body = state.error ?: "适合花时间的事：查政策、比价、做计划、整理资料",
                        )
                    }
                }
                if (state.active.isNotEmpty()) {
                    item(key = "active-h") { SectionHeader("正在办", count = state.active.size, modifier = Modifier.padding(top = Spacing.sm)) }
                    items(state.active, key = { it.id }) { t ->
                        TaskCard(t, onOpen = { onOpenConversation(t.conversationId) }, onCancel = { viewModel.cancel(t) }, modifier = Modifier.padding(horizontal = Spacing.page).animateItem())
                    }
                }
                if (todayFinished.first.isNotEmpty()) {
                    item(key = "today-h") { SectionHeader("今天", modifier = Modifier.padding(top = Spacing.md)) }
                    items(todayFinished.first, key = { it.id }) { t ->
                        TaskCard(t, onOpen = { onOpenConversation(t.conversationId) }, onCancel = null, modifier = Modifier.padding(horizontal = Spacing.page).animateItem())
                    }
                }
                if (todayFinished.second.isNotEmpty()) {
                    item(key = "earlier-h") { SectionHeader("更早", modifier = Modifier.padding(top = Spacing.md)) }
                    items(todayFinished.second, key = { it.id }) { t ->
                        TaskCard(t, onOpen = { onOpenConversation(t.conversationId) }, onCancel = null, modifier = Modifier.padding(horizontal = Spacing.page).animateItem())
                    }
                }
            }
        }
        // 嵌入任务中心时没有外层 Scaffold，提示条由这里承载；独立页面由 Scaffold 承载
        if (!showComposer) SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = 180.dp))
    }
}

@Composable
private fun TaskCard(t: ButlerTask, onOpen: () -> Unit, onCancel: (() -> Unit)?, modifier: Modifier = Modifier) {
    val time = LocalSessionUi.current.time
    val s = HearthTheme.semantic
    var expanded by rememberSaveable(t.id) { mutableStateOf(t.status == TaskStatus.Done) }
    HearthCard(onClick = { if (t.result != null) expanded = !expanded else onOpen() }, modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            when (t.status) {
                TaskStatus.Queued, TaskStatus.Running -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                TaskStatus.Done -> Icon(Icons.Rounded.CheckCircle, "已完成", tint = s.safe)
                TaskStatus.Failed -> Icon(Icons.Rounded.ErrorOutline, "失败", tint = MaterialTheme.colorScheme.error)
                TaskStatus.Cancelled -> Icon(Icons.Rounded.RemoveCircleOutline, "已取消", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // 引擎名并进下面那行灰字（以前是行尾一个标签，标题被挤短）
            Column(Modifier.weight(1f)) {
                Text(t.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(
                        when (t.status) {
                            TaskStatus.Queued -> "排队中"
                            TaskStatus.Running -> "正在办" + if (t.toolCalls > 0) " · 已查 ${t.toolCalls} 次" else ""
                            TaskStatus.Done -> "办好了"
                            TaskStatus.Failed -> "没办成"
                            TaskStatus.Cancelled -> "已取消"
                        },
                        time.ago(t.finishedAt ?: t.createdAt).takeIf { it.isNotBlank() },
                        engineLabel(t.engineId).takeIf { it.isNotBlank() },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        t.error?.takeIf { t.status == TaskStatus.Failed }?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = Spacing.xs))
        }
        AnimatedVisibility(expanded && t.result != null) {
            Column(Modifier.padding(top = Spacing.sm)) {
                MarkdownText(t.result.orEmpty())
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = Spacing.xxs), horizontalArrangement = Arrangement.End) {
            if (onCancel != null) TextButton(onClick = onCancel) { Text("取消") }
            HearthButton(if (t.status == TaskStatus.Done) "接着问" else "查看过程", onOpen, style = ButtonStyle.Text)
        }
    }
}
