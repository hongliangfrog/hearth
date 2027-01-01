package com.hearth.feature.chat

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import com.hearth.core.designsystem.theme.HearthShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.ChatRepository
import com.hearth.core.designsystem.component.ContentWidth
import com.hearth.core.designsystem.component.EmptyState
import com.hearth.core.designsystem.component.ErrorState
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.LargeTitleHeader
import com.hearth.core.designsystem.component.RoundIconButton
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.Conversation
import com.hearth.core.ui.LocalSessionUi
import com.hearth.core.ui.engineLabel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ChatsUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val conversations: List<Conversation> = emptyList(),
    val error: String? = null,
    /** 搜索（docs/BENCHMARK.md T7）：有关键词时显示搜索结果 */
    val query: String = "",
    val hits: List<com.hearth.core.model.ConversationHit> = emptyList(),
    val searching: Boolean = false,
    /** 端侧管家：会话列表来自本机 */
    val local: Boolean = false,
    /** 删不掉时给主人看的一句话（提示条） */
    val message: String? = null,
    /** 撤销过几次：放回来的行换一个列表 key，重新画（否则会复用正在淡出、已滑走的那一行，看不见——真机 20261031） */
    val restored: Map<String, Int> = emptyMap(),
    /** 智能体团队（端侧管家）：每位智能体一个会话 + 群聊，老会话归档 */
    val team: Boolean = false,
    val threads: List<com.hearth.core.data.agent.ChatThread> = emptyList(),
    val topicCount: Int = 0,
    val newGroup: Boolean = false,
)

@HiltViewModel
class ChatsViewModel @Inject constructor(
    private val chat: ChatRepository,
    private val session: com.hearth.core.data.session.SessionStore,
    private val localAgent: com.hearth.core.data.agent.LocalAgent,
    private val localChats: com.hearth.core.data.agent.LocalChatStore,
    private val teamHub: com.hearth.core.data.team.TeamHub,
    val roster: com.hearth.core.data.team.AgentRoster,
) : ViewModel() {
    private val _state = MutableStateFlow(ChatsUiState())
    val state: StateFlow<ChatsUiState> = _state.asStateFlow()
    private var searchJob: kotlinx.coroutines.Job? = null

    /** 输入停 300ms 后搜索。 */
    fun onQuery(q: String) {
        _state.update { it.copy(query = q, hits = if (q.isBlank()) emptyList() else it.hits) }
        searchJob?.cancel()
        if (q.isBlank()) return
        searchJob = viewModelScope.launch {
            kotlinx.coroutines.delay(300)
            _state.update { it.copy(searching = true) }
            if (_state.value.team) {
                // 本机搜：所有会话（含历史对话）里的原话
                val hits = runCatching { localChats.search(q.trim()) }.getOrDefault(emptyList()).map { h ->
                    com.hearth.core.model.ConversationHit(com.hearth.core.model.Conversation(id = h.convId, engineId = "device", title = roster.ofThread(h.convId)?.name ?: h.title, createdAt = h.at, updatedAt = h.at), h.snippet, h.at)
                }
                _state.update { it.copy(searching = false, hits = hits) }
                return@launch
            }
            chat.search(q.trim())
                .onSuccess { list -> _state.update { it.copy(searching = false, hits = list) } }
                .onFailure { _state.update { it.copy(searching = false) } }
        }
    }

    /** 左滑删掉、还在等「撤销」的会话：刷新列表时也不显示 */
    private val hidden = LinkedHashMap<String, Conversation>()

    /** 左滑：先从列表里拿掉，提示条上可以撤销；提示条消失后才真删（[commitDelete]）。 */
    fun hide(c: Conversation) {
        hidden[c.id] = c
        _state.update { s -> s.copy(conversations = s.conversations.filterNot { it.id == c.id }) }
    }

    fun undoDelete(c: Conversation) {
        hidden.remove(c.id) ?: return
        _state.update { s -> s.copy(conversations = (s.conversations + c).sortedByDescending { it.updatedAt }, restored = s.restored + (c.id to (s.restored[c.id] ?: 0) + 1)) }
    }

    fun commitDelete(c: Conversation) {
        if (hidden[c.id] == null) return
        viewModelScope.launch {
            val r = if (_state.value.local) runCatching { localChats.delete(c.id) } else chat.delete(c.id)
            hidden.remove(c.id)
            r.onFailure { e ->
                // 删不掉（家里那边正在进行一轮对话 / 有后台任务 / 绑定了专家建议）：放回列表，说清原因
                _state.update { s -> s.copy(conversations = (s.conversations + c).sortedByDescending { it.updatedAt }, message = "没删掉：${e.message ?: "请稍后再试"}", restored = s.restored + (c.id to (s.restored[c.id] ?: 0) + 1)) }
            }
        }
    }

    fun messageShown() = _state.update { it.copy(message = null) }

    // ---------------- 智能体团队 ----------------
    /**
     * 左滑清空 / 删除了、提示条还在的会话：当场就在库里清掉了，这里留着清掉的东西，点「撤销」放回。
     * 以前是先在列表上藏起来、提示条消失才真清：这 10 秒里点进会话看到的还是老消息，App 被关掉记录就一直留着
     * （真机 20261101：主人说左滑清空失效）。
     */
    private val pendingClears = LinkedHashMap<String, kotlinx.coroutines.Deferred<com.hearth.core.data.agent.LocalChatStore.Removed?>>()

    /** 左滑：群聊整个删掉，智能体会话清空聊天记录（会话留着）。当场就清，提示条上可以撤销。 */
    fun hideThread(t: com.hearth.core.data.agent.ChatThread) {
        val group = t.kind == com.hearth.core.data.agent.ThreadKind.GROUP
        _state.update { s ->
            // 智能体会话留在列表里：换一个 key，滑走的那一行重新画（不然它停在滑走的位置，看不见）
            s.copy(
                threads = if (group) s.threads.filterNot { it.id == t.id } else s.threads.map { if (it.id == t.id) it.copy(preview = "", unread = 0) else it },
                restored = if (group) s.restored else s.restored + (t.id to (s.restored[t.id] ?: 0) + 1),
            )
        }
        pendingClears[t.id] = viewModelScope.async {
            runCatching { localChats.removeForUndo(t.id, deleteThread = group) }
                .onFailure { e ->
                    _state.update { it.copy(message = "没清掉：${e.message ?: "请稍后再试"}") }
                    refresh()
                }
                .getOrNull()
        }
    }

    fun undoThread(t: com.hearth.core.data.agent.ChatThread) {
        val pending = pendingClears.remove(t.id) ?: return
        viewModelScope.launch {
            pending.await()?.let { removed ->
                runCatching { localChats.restore(removed) }
                    .onFailure { e -> _state.update { it.copy(message = "没放回去：${e.message ?: "请稍后再试"}") } }
            }
            // 从库里重读：最后一句、未读数、群聊那一行都回来
            _state.update { s -> s.copy(restored = s.restored + (t.id to (s.restored[t.id] ?: 0) + 1)) }
            refresh()
        }
    }

    /** 提示条消失、没撤销：库里早清好了，扔掉留着的备份就行。 */
    fun commitThread(t: com.hearth.core.data.agent.ChatThread) {
        pendingClears.remove(t.id)
    }

    fun togglePin(t: com.hearth.core.data.agent.ChatThread) {
        viewModelScope.launch {
            localChats.setPinned(t.id, !t.pinned)
            refresh()
        }
    }

    fun showNewGroup(show: Boolean) = _state.update { it.copy(newGroup = show) }

    fun createGroup(members: List<String>, name: String, onCreated: (String) -> Unit) {
        viewModelScope.launch {
            val defs = members.mapNotNull(roster::get)
            val all = listOf(com.hearth.core.data.team.AgentRoster.CHIEF) + members
            val title = name.ifBlank { com.hearth.core.data.team.GroupRules.defaultTitle(defs) }
            val id = localChats.createGroup(title, all, "你邀请 " + defs.joinToString("、") { it.name } + " 加入了群聊，大总管也在")
            _state.update { it.copy(newGroup = false) }
            onCreated(id)
        }
    }

    fun refresh(pull: Boolean = false) {
        _state.update { it.copy(refreshing = pull, error = null) }
        viewModelScope.launch {
            if (localAgent.enabled()) {
                // 智能体团队：每位上岗的智能体一个会话（没有就建，带自我介绍），群聊，老会话进「历史对话」
                runCatching { teamHub.ensureThreads() }
                // 刚滑掉、库里还没删完的群聊先不显示（删通常几毫秒就完，这里只是防一闪）
                val threads = localChats.threads().filterNot { it.id in pendingClears && it.kind == com.hearth.core.data.agent.ThreadKind.GROUP && pendingClears[it.id]?.isCompleted == false }
                    .filter { t -> t.kind != com.hearth.core.data.agent.ThreadKind.AGENT || roster.get(t.agentId)?.onDuty == true }
                val topics = runCatching { localChats.topics().size }.getOrDefault(0)
                _state.update { it.copy(loading = false, refreshing = false, local = true, team = true, threads = threads, topicCount = topics) }
                return@launch
            }
            // 访客模式（未配对）：会话列表在家里主机上，这里不报错，只显空列表
            if (session.current() == null) {
                _state.update { it.copy(loading = false, refreshing = false, conversations = emptyList()) }
                return@launch
            }
            chat.conversations()
                .onSuccess { list -> _state.update { it.copy(loading = false, refreshing = false, conversations = list.filterNot { c -> c.id in hidden }) } }
                .onFailure { e -> _state.update { it.copy(loading = false, refreshing = false, error = e.message) } }
        }
    }
}

@Composable
fun ChatsRoute(
    onOpen: (String) -> Unit,
    onNew: () -> Unit,
    onSettings: () -> Unit,
    onNewOnDevice: () -> Unit = {},
    onTasks: () -> Unit = {},
    onNewPhoneHarness: () -> Unit = {},
    /** 访客模式：未配对，对话走内置云端模型 */
    guest: Boolean = false,
    onOpenPairing: () -> Unit = {},
    onOpenTopics: () -> Unit = {},
    viewModel: ChatsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    // 从会话页返回时刷新（标题、更新时间可能已变化）
    LifecycleResumeEffect(Unit) {
        viewModel.refresh()
        onPauseOrDispose { }
    }
    ChatsScreen(
        state, onOpen, onNew, onSettings, onRefresh = { viewModel.refresh(pull = true) }, onRetry = { viewModel.refresh() },
        onNewOnDevice = onNewOnDevice, onTasks = onTasks, onNewPhoneHarness = onNewPhoneHarness, onQuery = viewModel::onQuery,
        guest = guest, onOpenPairing = onOpenPairing,
        onHide = viewModel::hide, onUndoDelete = viewModel::undoDelete, onCommitDelete = viewModel::commitDelete, onMessageShown = viewModel::messageShown,
        roster = viewModel.roster,
        onHideThread = viewModel::hideThread, onUndoThread = viewModel::undoThread, onCommitThread = viewModel::commitThread, onTogglePin = viewModel::togglePin,
        onNewGroup = { viewModel.showNewGroup(true) }, onOpenTopics = onOpenTopics,
    )
    if (state.newGroup) NewGroupSheet(
        agents = viewModel.roster.onDuty(),
        onDismiss = { viewModel.showNewGroup(false) },
        onCreate = { ids, name -> viewModel.createGroup(ids, name, onOpen) },
    )
}

@Composable
fun ChatsScreen(
    state: ChatsUiState,
    onOpen: (String) -> Unit,
    onNew: () -> Unit,
    onSettings: () -> Unit,
    onRefresh: () -> Unit,
    onRetry: () -> Unit,
    onNewOnDevice: () -> Unit = {},
    onTasks: () -> Unit = {},
    onNewPhoneHarness: () -> Unit = {},
    onQuery: (String) -> Unit = {},
    guest: Boolean = false,
    onOpenPairing: () -> Unit = {},
    /** 左滑删除：先藏起来 → 提示条「撤销」→ 没撤销才真删 */
    onHide: (Conversation) -> Unit = {},
    onUndoDelete: (Conversation) -> Unit = {},
    onCommitDelete: (Conversation) -> Unit = {},
    onMessageShown: () -> Unit = {},
    roster: com.hearth.core.data.team.AgentRoster? = null,
    onHideThread: (com.hearth.core.data.agent.ChatThread) -> Unit = {},
    onUndoThread: (com.hearth.core.data.agent.ChatThread) -> Unit = {},
    onCommitThread: (com.hearth.core.data.agent.ChatThread) -> Unit = {},
    onTogglePin: (com.hearth.core.data.agent.ChatThread) -> Unit = {},
    onNewGroup: () -> Unit = {},
    onOpenTopics: () -> Unit = {},
) {
    var menu by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val latest by androidx.compose.runtime.rememberUpdatedState(state)
    LaunchedEffect(state.message) {
        state.message?.let { snackbar.showSnackbar(it); onMessageShown() }
    }
    val delete: (Conversation) -> Unit = { c ->
        onHide(c)
        scope.launch {
            var undone = false
            try {
                undone = snackbar.showSnackbar(
                    "已删除「${(c.title ?: "新对话").take(16)}」", actionLabel = "撤销", duration = SnackbarDuration.Long, // 10 秒：4 秒来不及点撤销
                ) == SnackbarResult.ActionPerformed
            } finally {
                // 离开页面时提示条被取消：按没撤销处理，照删
                if (undone) {
                    onUndoDelete(c)
                    // 列表按「第一行的 key」保持滚动位置：放回来的行如果排在它前面，就在屏幕上方看不见（真机 20261031）。滚回去
                    kotlinx.coroutines.delay(80)
                    val i = latest.conversations.indexOfFirst { it.id == c.id }
                    if (i >= 0 && i <= listState.firstVisibleItemIndex) listState.animateScrollToItem(i)
                } else onCommitDelete(c)
            }
        }
    }
    val clearThread: (com.hearth.core.data.agent.ChatThread) -> Unit = { t ->
        onHideThread(t)
        scope.launch {
            var undone = false
            try {
                val group = t.kind == com.hearth.core.data.agent.ThreadKind.GROUP
                val name = if (group) t.title else roster?.get(t.agentId)?.name ?: t.title
                undone = snackbar.showSnackbar(
                    if (group) "已删除群聊「${name.take(12)}」" else "已清空和${name}的聊天记录", actionLabel = "撤销", duration = SnackbarDuration.Long,
                ) == SnackbarResult.ActionPerformed
            } finally {
                if (undone) onUndoThread(t) else onCommitThread(t)
            }
        }
    }
    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        // 底部悬浮栏（输入条 + 标签）盖住屏幕下方约 190dp，提示条要抬到它上面（同 HearthApp 的提示条）。
        // 真机 20261030：不抬就被盖住，主人看不到「撤销」
        snackbarHost = { SnackbarHost(snackbar, Modifier.padding(bottom = 190.dp)) },
    ) { padding ->
        ContentWidth(Modifier.padding(padding)) {
        Column(Modifier.fillMaxSize()) {
            LargeTitleHeader("聊天") {
                // 后台交代的事（需要家里主机，访客模式不显）
                if (!guest) RoundIconButton(Icons.Rounded.TaskAlt, "交代的事", onTasks)
                if (state.team) RoundIconButton(Icons.Rounded.Add, "发起群聊", onNewGroup) else RoundIconButton(Icons.Rounded.Add, "新对话", onNew)
                Box {
                    RoundIconButton(Icons.Rounded.MoreVert, "更多", { menu = true })
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("手机直连云端对话") },
                            leadingIcon = { Icon(Icons.Rounded.PhoneAndroid, null) },
                            onClick = {
                                menu = false
                                onNewOnDevice()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("手机上的 DeepSeek Harness") },
                            leadingIcon = { Icon(Icons.Rounded.Memory, null) },
                            onClick = {
                                menu = false
                                onNewPhoneHarness()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("设置") },
                            leadingIcon = { Icon(Icons.Rounded.Settings, null) },
                            onClick = {
                                menu = false
                                onSettings()
                            },
                        )
                    }
                }
            }
        // 端侧管家的说明卡和「切换大脑 / 模型」挪到了「设置 → 大脑与模型」（主人 20261031：聊天页只放对话）
        if (guest && !state.local) {
            HearthCard(modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page).padding(top = Spacing.xs)) {
                Column(Modifier.padding(Spacing.sm)) {
                    Text("手机云端模式", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "还没连家里的主机，对话直接走内置的千问（按量付费）；复杂任务可在右上角用 DeepSeek Harness",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = onOpenPairing, modifier = Modifier.align(Alignment.End)) { Text("连接家里的主机") }
                }
            }
        }
        SearchBox(state.query, onQuery)
        PullToRefreshBox(isRefreshing = state.refreshing, onRefresh = onRefresh, modifier = Modifier.fillMaxSize()) {
            when {
                state.query.isNotBlank() -> SearchResults(state, onOpen)
                state.loading -> SkeletonList()
                state.team && roster != null -> LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(start = Spacing.page, end = Spacing.page, top = Spacing.xs, bottom = 200.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(state.threads, key = { it.id + "#" + (state.restored[it.id] ?: 0) }) { t ->
                        SwipeToDelete(onDelete = { clearThread(t) }, label = if (t.kind == com.hearth.core.data.agent.ThreadKind.GROUP) "删除" else "清空", modifier = Modifier.animateItem()) {
                            ThreadRow(t, roster, onClick = { onOpen(t.id) }, onPin = { onTogglePin(t) }, onClear = { clearThread(t) })
                        }
                    }
                    if (state.topicCount > 0) item(key = "topics") { TopicsFolderRow(state.topicCount, onOpenTopics) }
                }
                state.error != null && state.conversations.isEmpty() -> ErrorState(state.error.orEmpty(), onRetry)
                state.conversations.isEmpty() -> EmptyState(
                    icon = Icons.Rounded.ChatBubbleOutline,
                    title = "还没有对话",
                    body = "问问家里的事，或者让它帮你记下点什么",
                    action = { HearthButton("开始第一次对话", onClick = onNew) },
                )
                else -> LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(start = Spacing.page, end = Spacing.page, top = Spacing.xs, bottom = 200.dp),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm),
                ) {
                    items(state.conversations, key = { it.id + "#" + (state.restored[it.id] ?: 0) }) { c ->
                        SwipeToDelete(onDelete = { delete(c) }, modifier = Modifier.animateItem()) {
                            ConversationRow(
                                c, onClick = { onOpen(c.id) }, showEngine = !state.local,
                                modifier = Modifier.semantics { customActions = listOf(CustomAccessibilityAction("删除对话") { delete(c); true }) },
                            )
                        }
                    }
                }
            }
        }
        }
        }
    }
}

@Composable
private fun SearchBox(query: String, onQuery: (String) -> Unit) {
    androidx.compose.material3.TextField(
        value = query,
        onValueChange = onQuery,
        placeholder = { Text("搜索聊过的内容") },
        leadingIcon = { Icon(Icons.Rounded.Search, null) },
        trailingIcon = {
            if (query.isNotEmpty()) IconButton(onClick = { onQuery("") }) { Icon(Icons.Rounded.Clear, contentDescription = "清除") }
        },
        singleLine = true,
        shape = com.hearth.core.designsystem.theme.HearthShape.Input,
        colors = androidx.compose.material3.TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
            unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
        ),
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = Spacing.xs),
    )
}

@Composable
private fun SearchResults(state: ChatsUiState, onOpen: (String) -> Unit) {
    val time = LocalSessionUi.current.time
    when {
        state.searching && state.hits.isEmpty() -> SkeletonList(rows = 3)
        state.hits.isEmpty() -> EmptyState(icon = Icons.Rounded.Search, title = "没有找到", body = "换个关键词试试")
        else -> LazyColumn(
            contentPadding = PaddingValues(start = Spacing.page, end = Spacing.page, top = Spacing.xs, bottom = 200.dp),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            items(state.hits, key = { it.conversation.id }) { h ->
                HearthCard(onClick = { onOpen(h.conversation.id) }) {
                    Text(h.conversation.title ?: "对话", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(h.snippet, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(time.ago(h.at), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** 向左滑过一半松手就删（只认从右往左）；背景是红底垃圾桶。 */
@Composable
private fun SwipeToDelete(onDelete: () -> Unit, modifier: Modifier = Modifier, label: String = "删除", content: @Composable () -> Unit) {
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    // 不用 rememberSwipeToDismissBoxState（它会按会话 id 存下「已滑走」，撤销后行回来还是滑走的、看不见——真机 20261031）。
    // 普通 remember：行离开列表再回来就是新的、归位的状态
    val density = androidx.compose.ui.platform.LocalDensity.current
    val swipe = remember {
        androidx.compose.material3.SwipeToDismissBoxState(
            initialValue = SwipeToDismissBoxValue.Settled,
            density = density,
            confirmValueChange = { v ->
                if (v == SwipeToDismissBoxValue.EndToStart) {
                    haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                    onDelete()
                    true
                } else false
            },
            positionalThreshold = { total -> total * 0.4f },
        )
    }
    SwipeToDismissBox(
        state = swipe,
        enableDismissFromStartToEnd = false,
        modifier = modifier,
        backgroundContent = {
            // 只在真的往左滑时才画背景：卡片是半透明的，背景常驻会透出来，整列对话都染色（真机 20261031）。
            // 也不用红色：主人觉得扎眼，换成和页面同色系的深灰，滑过线时稍亮一点
            if (swipe.dismissDirection != SwipeToDismissBoxValue.EndToStart) return@SwipeToDismissBox
            val armed = swipe.targetValue == SwipeToDismissBoxValue.EndToStart
            val bg by animateColorAsState(
                if (armed) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainerHigh,
                label = "deleteBg",
            )
            val fg = if (armed) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
            Box(
                Modifier.fillMaxSize().clip(HearthShape.Card).background(bg).padding(horizontal = Spacing.lg),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Icon(Icons.Rounded.Delete, contentDescription = null, tint = fg)
                    Text(label, style = MaterialTheme.typography.labelLarge, color = fg)
                }
            }
        },
    ) { content() }
}

@Composable
private fun ConversationRow(c: Conversation, onClick: () -> Unit, modifier: Modifier = Modifier, showEngine: Boolean = true) {
    val time = LocalSessionUi.current.time
    HearthCard(onClick = onClick, modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Column(Modifier.weight(1f)) {
                Text(
                    c.title ?: "新对话",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    time.ago(c.updatedAt),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // 端侧模式下每条都是「手机上的管家」，标签没有区分作用，不显示
            if (showEngine) Tag(engineLabel(c.engineId))
        }
    }
}

