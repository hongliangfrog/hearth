package com.hearth.feature.memory

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.BatteryStd
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.WorkspacePremium
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import androidx.compose.material.icons.automirrored.outlined.DirectionsWalk
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.BatteryStd
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.WorkspacePremium
import com.hearth.core.data.repository.FactRepository
import com.hearth.core.data.repository.MemoryRepository
import com.hearth.core.data.team.AgentDef
import com.hearth.core.designsystem.component.ContentWidth
import com.hearth.core.designsystem.component.EmptyState
import com.hearth.core.designsystem.component.ErrorState
import com.hearth.core.designsystem.component.FolderTile
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.IconTile
import com.hearth.core.designsystem.component.LargeTitleHeader
import com.hearth.core.designsystem.component.LocalWindowClass
import com.hearth.core.designsystem.component.PortraitTile
import com.hearth.core.designsystem.component.RoundIconButton
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.component.StatTile
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.HearthShape
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.designsystem.theme.Tone
import com.hearth.core.model.Fact
import com.hearth.core.model.FactDomain
import com.hearth.core.model.Memory
import com.hearth.core.model.Visibility
import com.hearth.core.network.PatchFactBody
import com.hearth.core.ui.LocalDeviceMetrics
import com.hearth.core.ui.LocalSessionUi
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import javax.inject.Inject

/** 记忆页。query 非空时进来就按这个词检索（从对话里的“记忆已更新”跳过来）。 */
@Serializable
data class MemoryDestination(val query: String? = null)

fun NavGraphBuilder.memoryScreen(
    onRemember: () -> Unit,
    onSettings: () -> Unit,
    onOpenTraits: () -> Unit = {},
    onOpenPermissions: () -> Unit = {},
    onOpenFinance: () -> Unit = {},
) {
    composable<MemoryDestination> { entry ->
        MemoryRoute(
            onRemember,
            onSettings,
            onOpenTraits,
            onOpenPermissions,
            onOpenFinance = onOpenFinance,
            initialQuery = entry.toRoute<MemoryDestination>().query,
        )
    }
}

data class MemoryUiState(
    val query: String = "",
    val memories: List<Memory> = emptyList(),
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val error: String? = null,
    /** 当前选中的分组（null 为全部） */
    val group: String? = null,
    /** "我的"账本（E3-15） */
    val ledger: LedgerUiState = LedgerUiState(),
) {
    /** 按分组过滤后的记忆 */
    val visible: List<Memory> get() = group?.let { g -> memories.filter { memoryGroup(it) == g } } ?: memories

    /** 实际出现过的分组，按固定顺序 */
    val groups: List<String> get() = MEMORY_GROUPS.filter { g -> memories.any { memoryGroup(it) == g } }
}

/** 台账页状态：level 0 概览 / 1 域列表 / 2 详情（状态放 VM，进程重建后自然回概览）。 */
data class LedgerUiState(
    val domains: List<FactDomain> = emptyList(),
    val level: Int = 0,
    val domain: String? = null,
    val facts: List<Fact> = emptyList(),
    val detail: Fact? = null,
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val error: String? = null,
)

/** 记忆分组（docs/ITERATIONS.md V5）：按标签与内容里的称谓归类。 */
internal val MEMORY_GROUPS = listOf("家人", "健康", "偏好", "居家", "孩子", "其他")

private val FAMILY_WORDS = Regex("老婆|老公|妈|爸|爷爷|奶奶|外公|外婆|岳父|岳母|婆婆|公公|生日|纪念日")
private val HEALTH_WORDS = Regex("过敏|药|血压|血糖|医院|医生|体检|病")
private val PREF_WORDS = Regex("喜欢|不吃|爱吃|口味|尺码|偏好")
private val HOME_WORDS = Regex("车|物业|电话|户号|wifi|Wi-Fi|密码|保险|房")
private val KID_WORDS = Regex("孩子|儿子|女儿|学校|老师|班主任|年级")

internal fun memoryGroup(m: Memory): String {
    m.tags.firstOrNull { it in MEMORY_GROUPS }?.let { return it }
    val t = m.content
    return when {
        HEALTH_WORDS.containsMatchIn(t) -> "健康"
        KID_WORDS.containsMatchIn(t) -> "孩子"
        PREF_WORDS.containsMatchIn(t) -> "偏好"
        FAMILY_WORDS.containsMatchIn(t) -> "家人"
        HOME_WORDS.containsMatchIn(t) -> "居家"
        else -> "其他"
    }
}

@HiltViewModel
class MemoryViewModel @Inject constructor(
    private val repo: MemoryRepository,
    private val factsRepo: FactRepository,
    private val roster: com.hearth.core.data.team.AgentRoster,
) : ViewModel() {
    private val _state = MutableStateFlow(MemoryUiState())
    val state: StateFlow<MemoryUiState> = _state.asStateFlow()

    /** 「我对你的了解」卡由大总管来说（它什么都知道一点） */
    val chief: AgentDef get() = roster.chief
    private val messages = Channel<String>(Channel.BUFFERED)
    val messageFlow = messages.receiveAsFlow()

    init {
        // 输入停止 300ms 后检索
        viewModelScope.launch {
            _state.map { it.query }.distinctUntilChanged().debounce(300).collectLatest { load(it) }
        }
        // 概览的账本完整度（E3-15）
        viewModelScope.launch { loadDomains() }
    }

    fun onQuery(q: String) = _state.update { it.copy(query = q) }

    fun refresh() {
        _state.update { it.copy(refreshing = true) }
        viewModelScope.launch { load(_state.value.query) }
        viewModelScope.launch { loadDomains() }
    }

    private suspend fun load(q: String) {
        repo.search(q)
            .onSuccess { list -> _state.update { it.copy(memories = list, loading = false, refreshing = false, error = null) } }
            .onFailure { e -> _state.update { it.copy(loading = false, refreshing = false, error = e.message) } }
    }

    /** 列表里的分组芯片：再点一次取消；从概览点文件夹用 [openGroup] 明确设置。 */
    /** 分组芯片：再点一次取消选中。 */
    fun selectGroup(group: String?) = _state.update { it.copy(group = if (it.group == group) null else group) }

    /** 直接设定分组（文件夹点击、返回概览清空），不做切换。 */
    fun setGroup(group: String?) = _state.update { it.copy(group = group) }

    fun openGroup(group: String?) = _state.update { it.copy(group = group) }

    // ---------------- 台账（E3-15） ----------------

    private suspend fun loadDomains() {
        factsRepo.completeness()
            .onSuccess { d -> _state.update { it.copy(ledger = it.ledger.copy(domains = d)) } }
            .onFailure { e -> _state.update { it.copy(ledger = it.ledger.copy(error = e.message)) } }
    }

    /** 点域文件夹：拉全部事实按域过滤（people 域含两种 kind，服务端 kind 参数单值，取全量更稳）。 */
    fun openDomain(domain: String) {
        _state.update { it.copy(ledger = it.ledger.copy(level = 1, domain = domain, loading = true, error = null, facts = emptyList(), detail = null)) }
        viewModelScope.launch { fetchDomain(domain) }
    }

    private suspend fun fetchDomain(domain: String) {
        factsRepo.list()
            .onSuccess { all ->
                _state.update { it.copy(ledger = it.ledger.copy(facts = sortFactsByDue(all.filter { f -> factMatchesDomain(f, domain) }), loading = false)) }
            }
            .onFailure { e -> _state.update { it.copy(ledger = it.ledger.copy(loading = false, error = e.message)) } }
    }

    fun closeDomain() = _state.update { it.copy(ledger = it.ledger.copy(level = 0, domain = null, facts = emptyList(), detail = null)) }

    fun backToDomainList() = _state.update { it.copy(ledger = it.ledger.copy(level = 1, detail = null)) }

    fun openFact(fact: Fact) {
        // 先用列表里的数据顶上，详情端点回来后再补 matters 与出处
        _state.update { it.copy(ledger = it.ledger.copy(level = 2, detail = fact, loading = true, error = null)) }
        viewModelScope.launch {
            factsRepo.detail(fact.kind, fact.id)
                .onSuccess { d -> _state.update { it.copy(ledger = it.ledger.copy(detail = d, loading = false)) } }
                .onFailure { e -> _state.update { it.copy(ledger = it.ledger.copy(loading = false, error = e.message)) } }
        }
    }

    /** 域列表下拉刷新：完整度与当前域一起重拉。 */
    fun refreshLedger() {
        _state.update { it.copy(ledger = it.ledger.copy(refreshing = true)) }
        viewModelScope.launch {
            loadDomains()
            _state.value.ledger.domain?.let { fetchDomain(it) }
            _state.update { it.copy(ledger = it.ledger.copy(refreshing = false)) }
        }
    }

    /** 核对无误：置信度到 1，"待确认"标记消失。 */
    fun confirmCurrentFact() {
        val f = _state.value.ledger.detail ?: return
        viewModelScope.launch {
            factsRepo.correct(f.kind, f.id, PatchFactBody(confirmed = true))
                .onSuccess { nf ->
                    _state.update { it.copy(ledger = it.ledger.copy(detail = nf)) }
                    messages.send("已标记核对无误")
                    loadDomains()
                }
                .onFailure { e -> messages.send(e.message ?: "操作失败") }
        }
    }

    /** 纠正：改标题 / 到期日（dueDate 空串=不改；不合式或 API 拒绝都如实报错）。 */
    fun correctFact(title: String, dueDate: String) {
        val f = _state.value.ledger.detail ?: return
        val iso = if (dueDate.isBlank()) null else dateInputToIso(dueDate)
        if (dueDate.isNotBlank() && iso == null) {
            messages.trySend("日期格式应为 2027-05-01 这样")
            return
        }
        if (title == f.title && iso == null) return
        viewModelScope.launch {
            factsRepo.correct(f.kind, f.id, PatchFactBody(title = title.takeIf { it != f.title }, dueAt = iso))
                .onSuccess { nf ->
                    _state.update { it.copy(ledger = it.ledger.copy(detail = nf)) }
                    messages.send("已纠正")
                    loadDomains()
                    _state.value.ledger.domain?.let { fetchDomain(it) }
                }
                .onFailure { e -> messages.send(e.message ?: "保存失败") }
        }
    }

    /** 新增或编辑（memory 为 null 时新增）。 */
    fun save(memory: Memory?, content: String, group: String?, shared: Boolean) {
        if (content.isBlank()) return
        val tags = listOfNotNull(group?.takeIf { it != "其他" })
        viewModelScope.launch {
            val r = if (memory == null) repo.create(content, tags, shared)
            else repo.update(memory.id, content, (memory.tags.filterNot { it in MEMORY_GROUPS } + tags).distinct(), shared)
            r.onSuccess { m ->
                _state.update { s ->
                    s.copy(memories = if (memory == null) listOf(m) + s.memories else s.memories.map { if (it.id == m.id) m else it })
                }
                messages.send(if (memory == null) "记住了" else "已修改")
            }.onFailure { e -> messages.send(e.message ?: "保存失败") }
        }
    }

    fun delete(memory: Memory) {
        // 先从列表移除（乐观更新），失败再放回
        val before = _state.value.memories
        _state.update { s -> s.copy(memories = s.memories.filterNot { it.id == memory.id }) }
        viewModelScope.launch {
            repo.delete(memory.id)
                .onSuccess { messages.send("已删除") }
                .onFailure { e ->
                    _state.update { it.copy(memories = before) }
                    messages.send(e.message ?: "删除失败")
                }
        }
    }
}

@Composable
fun MemoryRoute(
    onRemember: () -> Unit,
    onSettings: () -> Unit,
    onOpenTraits: () -> Unit = {},
    onOpenPermissions: () -> Unit = {},
    /** 「钱」域只有流水、没有档案时，点它直接看支出概况（不进一个空列表） */
    onOpenFinance: () -> Unit = {},
    /** 进页自动填入的搜索词（需求 11.2） */
    initialQuery: String? = null,
    viewModel: MemoryViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(initialQuery) {
        if (!initialQuery.isNullOrBlank() && initialQuery != state.query) viewModel.onQuery(initialQuery)
    }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) { viewModel.messageFlow.collect { snackbar.showSnackbar(it) } }
    var editing by remember { mutableStateOf<Memory?>(null) }
    var adding by remember { mutableStateOf(false) }
    MemoryScreen(
        state = state,
        snackbar = snackbar,
        onQuery = viewModel::onQuery,
        onRefresh = viewModel::refresh,
        onDelete = viewModel::delete,
        onRemember = { adding = true },
        onSettings = onSettings,
        onGroup = viewModel::selectGroup,
        onSetGroup = viewModel::setGroup,
        onEdit = { editing = it },
        onOpenTraits = onOpenTraits,
        onOpenPermissions = onOpenPermissions,
        onLedgerFolder = { d ->
            if (opensFinance(state.ledger.domains.firstOrNull { it.domain == d })) onOpenFinance() else viewModel.openDomain(d)
        },
        onLedgerBack = { if (state.ledger.level == 2) viewModel.backToDomainList() else viewModel.closeDomain() },
        onOpenFact = viewModel::openFact,
        onRefreshLedger = viewModel::refreshLedger,
        onConfirmFact = viewModel::confirmCurrentFact,
        onCorrectFact = viewModel::correctFact,
        host = viewModel.chief,
    )
    if (adding || editing != null) {
        MemoryEditor(
            memory = editing,
            onDismiss = {
                adding = false
                editing = null
            },
            onSave = { content, group, shared ->
                viewModel.save(editing, content, group, shared)
                adding = false
                editing = null
            },
            onAskButler = {
                adding = false
                onRemember()
            },
        )
    }
}

/** 新增 / 编辑一条记忆：内容、分组、是否家庭共享。 */
@Composable
private fun MemoryEditor(
    memory: Memory?,
    onDismiss: () -> Unit,
    onSave: (String, String?, Boolean) -> Unit,
    onAskButler: () -> Unit,
) {
    var content by remember { mutableStateOf(memory?.content.orEmpty()) }
    var group by remember { mutableStateOf(memory?.let { memoryGroup(it) }) }
    var shared by remember { mutableStateOf(memory?.visibility == Visibility.Household) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (memory == null) "记住一件事" else "修改记忆") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                androidx.compose.material3.OutlinedTextField(
                    value = content,
                    onValueChange = { content = it.take(500) },
                    placeholder = { Text("例如：老婆对芒果过敏") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    MEMORY_GROUPS.forEach { g ->
                        androidx.compose.material3.FilterChip(selected = group == g, onClick = { group = if (group == g) null else g }, label = { Text(g) })
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("家庭共享", style = MaterialTheme.typography.bodyLarge)
                        Text("家人问管家时也能用到", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    androidx.compose.material3.Switch(checked = shared, onCheckedChange = { shared = it })
                }
                if (memory == null) {
                    TextButton(onClick = onAskButler) { Text("或者，直接跟管家说") }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(content, group, shared) }, enabled = content.trim().length >= 2) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/**
 * 记忆页（docs/UI_REDESIGN.md 5.4）：
 * 概览 = 大标题 + 书本钮 → “我对你的了解”大卡 → “全部”设备数据卡 → 文件夹网格；
 * 点文件夹或书本钮进入列表（搜索 + 分组芯片 + 记忆卡），列表里返回回到概览。
 */
@Composable
fun MemoryScreen(
    state: MemoryUiState,
    snackbar: SnackbarHostState,
    onQuery: (String) -> Unit,
    onRefresh: () -> Unit,
    onDelete: (Memory) -> Unit,
    onRemember: () -> Unit,
    onSettings: () -> Unit,
    onGroup: (String?) -> Unit = {},
    onSetGroup: (String?) -> Unit = {},
    onEdit: (Memory) -> Unit = {},
    onOpenTraits: () -> Unit = {},
    onOpenPermissions: () -> Unit = {},
    onLedgerFolder: (String) -> Unit = {},
    onLedgerBack: () -> Unit = {},
    onOpenFact: (Fact) -> Unit = {},
    onRefreshLedger: () -> Unit = {},
    onConfirmFact: () -> Unit = {},
    onCorrectFact: (title: String, dueDate: String) -> Unit = { _, _ -> },
    /** 「我对你的了解」卡上是谁在说（大总管） */
    host: AgentDef? = null,
) {
    var listMode by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<Memory?>(null) }
    val backToOverview = {
        listMode = false
        onSetGroup(null)
        onQuery("")
    }
    // 台账内钻优先用系统返回键退一层；列表模式回到概览
    val ledgerLevel = state.ledger.level
    androidx.activity.compose.BackHandler(enabled = ledgerLevel > 0, onBack = onLedgerBack)
    androidx.activity.compose.BackHandler(enabled = listMode && ledgerLevel == 0, onBack = backToOverview)

    Scaffold(
        containerColor = Color.Transparent,
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        ContentWidth(Modifier.padding(padding)) {
            Column(Modifier.fillMaxSize()) {
                LargeTitleHeader(
                    when {
                        ledgerLevel == 2 -> "账本详情"
                        ledgerLevel == 1 -> domainTitle(state.ledger.domain.orEmpty())
                        listMode -> (state.group ?: "全部记忆")
                        else -> "我的"
                    },
                ) {
                    if (ledgerLevel > 0) {
                        RoundIconButton(Icons.Rounded.Close, if (ledgerLevel == 2) "返回列表" else "返回概览", onLedgerBack)
                    } else if (listMode) {
                        RoundIconButton(Icons.Rounded.Close, "返回概览", backToOverview)
                    } else {
                        RoundIconButton(Icons.Rounded.AutoStories, "全部记忆", { listMode = true })
                    }
                    if (ledgerLevel == 0 && !listMode) RoundIconButton(Icons.Rounded.Add, "记住一件事", onRemember)
                }
                when {
                    ledgerLevel == 1 && state.ledger.domain != null -> LedgerListView(
                        domain = state.ledger.domain!!,
                        facts = state.ledger.facts,
                        loading = state.ledger.loading,
                        error = state.ledger.error,
                        refreshing = state.ledger.refreshing,
                        onRefresh = onRefreshLedger,
                        onOpenFact = onOpenFact,
                    )
                    ledgerLevel == 2 && state.ledger.detail != null -> LedgerDetailView(
                        fact = state.ledger.detail!!,
                        loading = state.ledger.loading,
                        onConfirmOk = onConfirmFact,
                        onCorrect = onCorrectFact,
                    )
                    listMode -> MemoryList(state, onQuery, onRefresh, onGroup, onEdit, onDeleteRequest = { confirmDelete = it })
                    else -> MemoryOverviewPage(
                        state = state,
                        onRefresh = onRefresh,
                        onFolder = { g ->
                            onSetGroup(g)
                            listMode = true
                        },
                        onOpenTraits = onOpenTraits,
                        onOpenPermissions = onOpenPermissions,
                        onLedgerFolder = onLedgerFolder,
                        host = host,
                    )
                }
            }
        }
    }

    confirmDelete?.let { m ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            icon = { Icon(Icons.Rounded.DeleteOutline, null) },
            title = { Text("删除这条记忆？") },
            text = { Text("“${m.content}”\n\n删除后无法恢复，以后回答问题时也不会再用到它。") },
            confirmButton = {
                TextButton(onClick = { onDelete(m); confirmDelete = null }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("取消") } },
        )
    }
}

/** 记忆分组 → 文件夹方块的底色。 */
private fun groupTone(group: String): Tone = when (group) {
    "家人" -> Tone.Purple
    "健康" -> Tone.Red
    "偏好" -> Tone.Orange
    "居家" -> Tone.Teal
    "孩子" -> Tone.Blue
    else -> Tone.Gray
}

/** 概览：账本 → 我对你的了解 → 设备数据 → 记忆文件夹。 */
@Composable
private fun MemoryOverviewPage(
    state: MemoryUiState,
    onRefresh: () -> Unit,
    onFolder: (String) -> Unit,
    onOpenTraits: () -> Unit,
    onOpenPermissions: () -> Unit,
    onLedgerFolder: (String) -> Unit = {},
    host: AgentDef? = null,
) {
    val session = LocalSessionUi.current
    val time = session.time
    val g = HearthTheme.glass
    val window = LocalWindowClass.current
    val metrics = LocalDeviceMetrics.current
    val summary = remember(state.memories, session.memberName) { knowledgeSummary(session.memberName, state.memories) }
    val folders = remember(state.memories) { memoryFolders(state.memories) }

    PullToRefreshBox(state.refreshing, onRefresh, Modifier.fillMaxSize()) {
        when {
            state.loading -> SkeletonList()
            state.error != null && state.memories.isEmpty() -> ErrorState(state.error.orEmpty(), onRefresh)
            else -> LazyColumn(
                contentPadding = PaddingValues(start = Spacing.page, end = Spacing.page, top = Spacing.xs, bottom = 200.dp),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                // 我的账本（E3-15）：六域文件夹放最前——"都在账上"的第一入口
                item(key = "ledger") {
                    LedgerFoldersSection(state.ledger.domains, onLedgerFolder)
                }

                // 我对你的了解：由大总管来说（卡通头像 + 名字），下面是它记得的、最近更新的几条
                item(key = "knowledge") {
                    HearthCard(onClick = onOpenTraits, modifier = Modifier.animateItem()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                            if (host != null) PortraitTile(host.portrait, Color(host.color), size = 48.dp, fallback = host.avatar)
                            else IconTile(Icons.Outlined.WorkspacePremium, Tone.Orange, size = 48.dp)
                            Column(Modifier.weight(1f)) {
                                Text(summary.title, style = MaterialTheme.typography.titleMedium, color = g.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    listOfNotNull(host?.name, summary.updatedAt?.let { "更新于 ${time.ago(it)}" }).joinToString(" · ").ifBlank { "管家记得的" },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = g.inkSoft,
                                    maxLines = 1,
                                )
                            }
                        }
                        Spacer(Modifier.height(Spacing.sm))
                        Text(summary.text, style = MaterialTheme.typography.bodyMedium, color = g.ink, maxLines = 6, overflow = TextOverflow.Ellipsis)
                        Text("查看并修正 ›", style = MaterialTheme.typography.labelLarge, color = g.accent, modifier = Modifier.padding(top = Spacing.xs))
                    }
                }

                // 设备数据卡：标题一行，下面 2×2 数字格占满卡宽。
                // 以前是左边 0.9 放标题、右边 1.6 挤四格，「开机后共走 12345 步」在一格里折成三行（真机 20261101）。
                // 没授权就不占位（"授权后显示"是没有行动价值的空卡）；授权入口在权限页
                if (metrics.stepsPermitted || metrics.usagePermitted) item(key = "device") {
                    HearthCard(modifier = Modifier.padding(top = Spacing.xs).animateItem()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                            IconTile(Icons.Outlined.FavoriteBorder, Tone.Red, size = 40.dp)
                            Column(Modifier.weight(1f)) {
                                Text("健康与设备", style = MaterialTheme.typography.titleMedium, color = g.ink)
                                Text("来自这台手机", style = MaterialTheme.typography.bodySmall, color = g.inkSoft)
                            }
                        }
                        Spacer(Modifier.height(Spacing.sm))
                        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                                StatTile(
                                    Icons.Outlined.Bedtime, Tone.Blue,
                                    value = metrics.screenMinutesToday?.let { durationText(it) } ?: "未授权",
                                    label = if (metrics.usagePermitted) "今天屏幕时间" else "点这里授权",
                                    modifier = Modifier.weight(1f),
                                    onClick = if (metrics.usagePermitted) null else onOpenPermissions,
                                )
                                StatTile(
                                    Icons.Outlined.BatteryStd, Tone.Orange,
                                    value = metrics.batteryPercent?.let { "$it%" } ?: "--",
                                    label = if (metrics.charging == true) "电量 · 充电中" else "电量",
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                                val shared = sharedCount(state.memories)
                                StatTile(
                                    Icons.Outlined.Groups, Tone.Purple,
                                    value = if (shared > 0) "$shared 条" else "还没有",
                                    label = "和家人共享",
                                    modifier = Modifier.weight(1f),
                                )
                                StatTile(
                                    Icons.AutoMirrored.Outlined.DirectionsWalk, Tone.Green,
                                    value = metrics.stepsSinceBoot?.let { "$it 步" } ?: "未授权",
                                    label = if (metrics.stepsPermitted) "开机后共走" else "点这里授权",
                                    modifier = Modifier.weight(1f),
                                    onClick = if (metrics.stepsPermitted) null else onOpenPermissions,
                                )
                            }
                        }
                    }
                }

                item(key = "all-h") {
                    Text("记忆", style = MaterialTheme.typography.titleMedium, color = g.ink, modifier = Modifier.padding(top = Spacing.md, start = Spacing.xxs))
                }

                // 文件夹网格
                if (folders.isEmpty()) {
                    item(key = "empty") {
                        EmptyState(
                            icon = Icons.Outlined.AutoStories,
                            title = "还没有记住什么",
                            body = "在对话里说“请记住……”，比如家人的过敏、生日、常用的户号",
                        )
                    }
                } else {
                    val cols = window.gridColumns
                    folders.chunked(cols).forEachIndexed { rowIdx, row ->
                        item(key = "folder-row-$rowIdx") {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                                row.forEach { f ->
                                    FolderTile(Icons.Outlined.Folder, f.name, f.count, Modifier.weight(1f), tone = groupTone(f.name)) { onFolder(f.name) }
                                }
                                repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 列表模式：搜索 + 分组芯片 + 记忆卡。 */
@Composable
private fun MemoryList(
    state: MemoryUiState,
    onQuery: (String) -> Unit,
    onRefresh: () -> Unit,
    onGroup: (String?) -> Unit,
    onEdit: (Memory) -> Unit,
    onDeleteRequest: (Memory) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        SearchField(state.query, onQuery, Modifier.padding(horizontal = Spacing.page, vertical = Spacing.xs))
        if (state.groups.size > 1) {
            Row(
                Modifier
                    .horizontalScroll(androidx.compose.foundation.rememberScrollState())
                    .padding(horizontal = Spacing.page, vertical = Spacing.xxs),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                state.groups.forEach { g ->
                    val n = state.memories.count { memoryGroup(it) == g }
                    androidx.compose.material3.FilterChip(selected = state.group == g, onClick = { onGroup(g) }, label = { Text("$g $n") })
                }
            }
        }
        PullToRefreshBox(state.refreshing, onRefresh, Modifier.fillMaxSize()) {
            when {
                state.loading -> SkeletonList()
                state.error != null && state.memories.isEmpty() -> ErrorState(state.error.orEmpty(), onRefresh)
                state.visible.isEmpty() -> EmptyState(
                    icon = Icons.Rounded.AutoStories,
                    title = if (state.query.isBlank()) "这里还没有记忆" else "没有找到相关的记忆",
                    body = if (state.query.isBlank()) "在对话里说“请记住……”，比如家人的过敏、生日、常用的户号" else "换个关键词试试",
                )
                else -> LazyColumn(
                    contentPadding = PaddingValues(start = Spacing.page, end = Spacing.page, top = Spacing.xs, bottom = 200.dp),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm),
                ) {
                    items(state.visible, key = { it.id }) { m ->
                        MemoryCard(m, onDelete = { onDeleteRequest(m) }, onEdit = { onEdit(m) }, modifier = Modifier.animateItem())
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchField(query: String, onQuery: (String) -> Unit, modifier: Modifier = Modifier) {
    TextField(
        value = query,
        onValueChange = onQuery,
        placeholder = { Text("搜索记忆") },
        leadingIcon = { Icon(Icons.Rounded.Search, null) },
        trailingIcon = {
            if (query.isNotEmpty()) IconButton(onClick = { onQuery("") }) { Icon(Icons.Rounded.Clear, contentDescription = "清除") }
        },
        singleLine = true,
        shape = HearthShape.Input,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
        modifier = modifier.fillMaxWidth(),
    )
}

@Composable
private fun MemoryCard(memory: Memory, onDelete: () -> Unit, onEdit: () -> Unit, modifier: Modifier = Modifier) {
    val time = LocalSessionUi.current.time
    var menu by remember { mutableStateOf(false) }
    HearthCard(onClick = onEdit, modifier = modifier) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text(memory.content, style = MaterialTheme.typography.bodyLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (memory.visibility == Visibility.Household) Tag("家庭共享", icon = Icons.Rounded.Groups)
                    memory.tags.forEach { Tag(it) }
                }
                Text(
                    "${sourceLabel(memory.source)} · ${time.ago(memory.updatedAt)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, contentDescription = "更多操作") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text("修改") },
                        leadingIcon = { Icon(Icons.Rounded.Edit, null) },
                        onClick = { menu = false; onEdit() },
                    )
                    DropdownMenuItem(
                        text = { Text("删除") },
                        leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null) },
                        onClick = { menu = false; onDelete() },
                    )
                }
            }
        }
    }
}

private fun sourceLabel(source: String): String = when {
    source.startsWith("engine:") -> "对话中记下"
    source == "api" || source == "manual" -> "手动添加"
    source == "harvest" -> "管家听到后你确认的"
    else -> "对话中记下"
}

