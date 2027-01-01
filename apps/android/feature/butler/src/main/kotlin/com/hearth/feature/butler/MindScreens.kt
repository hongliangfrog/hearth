package com.hearth.feature.butler

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Face
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.MindRepository
import com.hearth.core.data.repository.StewardRepository
import com.hearth.core.designsystem.component.EmptyState
import com.hearth.core.designsystem.component.ErrorState
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.network.DeviceUsageItem
import com.hearth.core.network.Review
import com.hearth.core.network.UserTrait
import com.hearth.core.ui.LocalSessionUi
import com.hearth.core.ui.MarkdownText
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import javax.inject.Inject

@Serializable data object MindDestination
@Serializable data object ReviewsDestination
@Serializable data object TraitsDestination
@Serializable data object UsageLogDestination

// ===========================================================================
// 管家发现与等你决定（全部）
// ===========================================================================

/** 需求 27、28：所有未决的决策和打开的发现；右上角“现在检查一遍”立即跑一轮发现。 */
@Composable
fun MindRoute(onBack: () -> Unit, viewModel: MindHomeViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.load() }
    Scaffold(
        topBar = {
            HearthTopBar(
                "管家发现",
                onBack = onBack,
                actions = {
                    IconButton(onClick = viewModel::scan) { Icon(Icons.Rounded.Refresh, contentDescription = "现在检查一遍") }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(start = Spacing.page, end = Spacing.page, top = Spacing.xs, bottom = 48.dp),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            modifier = Modifier.padding(padding).fillMaxSize(),
        ) {
            state.message?.let { msg ->
                item { Text(msg, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) }
            }
            if (state.decisions.isNotEmpty()) {
                item { Text("等你决定", style = MaterialTheme.typography.titleMedium) }
                items(state.decisions, key = { it.id }) { m ->
                    DecisionCard(m, busy = m.id in state.busy, onChoose = { o, n -> viewModel.choose(m, o, n) }, modifier = Modifier.animateItem())
                }
            }
            if (state.insights.isNotEmpty()) {
                item { Text("管家发现", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = Spacing.xs)) }
                items(state.insights, key = { it.id }) { i ->
                    InsightCard(i, busy = i.id in state.busy, onAct = { viewModel.act(i, it) }, onFeedback = { viewModel.feedback(i, it) }, modifier = Modifier.animateItem())
                }
            }
            if (state.insights.isEmpty() && state.decisions.isEmpty()) {
                item {
                    EmptyState(
                        icon = Icons.Rounded.Lightbulb,
                        title = "暂时没有要你操心的",
                        body = "管家每天凌晨会把账单、日程、订阅、证件、承诺翻一遍，有值得说的会出现在这里。点右上角可以现在就检查一遍。",
                    )
                }
            }
        }
    }
}

// ===========================================================================
// 复盘
// ===========================================================================

data class ReviewsUiState(
    val loading: Boolean = true,
    val kind: String? = null,
    val items: List<Review> = emptyList(),
    val running: String? = null,
    val error: String? = null,
    val message: String? = null,
)

@HiltViewModel
class ReviewsViewModel @Inject constructor(private val mind: MindRepository) : ViewModel() {
    private val _state = MutableStateFlow(ReviewsUiState())
    val state: StateFlow<ReviewsUiState> = _state.asStateFlow()

    fun load(kind: String? = _state.value.kind) {
        _state.update { it.copy(kind = kind, error = null) }
        viewModelScope.launch {
            mind.reviews(kind)
                .onSuccess { list -> _state.update { it.copy(loading = false, items = list) } }
                .onFailure { e -> _state.update { it.copy(loading = false, error = e.message) } }
        }
    }

    /** 现在复盘：服务端用思考模型生成（最长 3 分钟），同一周期只生成一份。 */
    fun run(kind: String) {
        if (_state.value.running != null) return
        _state.update { it.copy(running = kind, message = null) }
        viewModelScope.launch {
            mind.runReview(kind)
                .onSuccess { r ->
                    _state.update { it.copy(running = null, message = if (r == null) "这个周期已经复盘过了" else "复盘好了：${r.title}") }
                    load()
                }
                .onFailure { e -> _state.update { it.copy(running = null, message = e.message ?: "复盘失败") } }
        }
    }
}

private val REVIEW_KINDS = listOf(null to "全部", "daily" to "每日", "weekly" to "每周", "monthly" to "每月", "matter" to "事务")

/** 需求 29：管家对做过的事和一段时间的复盘 —— 做得怎么样、钱和时间花在哪、下一步建议。 */
@Composable
fun ReviewsRoute(onBack: () -> Unit, viewModel: ReviewsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val time = LocalSessionUi.current.time
    LaunchedEffect(Unit) { viewModel.load() }
    Scaffold(topBar = { HearthTopBar("复盘", onBack = onBack) }) { padding ->
        PullToRefreshBox(false, { viewModel.load() }, Modifier.padding(padding).fillMaxSize()) {
            LazyColumn(
                contentPadding = PaddingValues(start = Spacing.page, end = Spacing.page, top = Spacing.xs, bottom = 48.dp),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
                modifier = Modifier.fillMaxSize(),
            ) {
                item {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        REVIEW_KINDS.forEach { (k, label) ->
                            FilterChip(selected = state.kind == k, onClick = { viewModel.load(k) }, label = { Text(label) })
                        }
                    }
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
                        Text("现在复盘：", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        listOf("daily" to "今天", "weekly" to "本周", "monthly" to "本月").forEach { (k, label) ->
                            TextButton(onClick = { viewModel.run(k) }, enabled = state.running == null) {
                                Text(if (state.running == k) "$label…" else label)
                            }
                        }
                    }
                    state.message?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) }
                }
                when {
                    state.loading -> item { SkeletonList() }
                    state.error != null && state.items.isEmpty() -> item { ErrorState(state.error.orEmpty(), { viewModel.load() }) }
                    state.items.isEmpty() -> item {
                        EmptyState(
                            icon = Icons.Rounded.History,
                            title = "还没有复盘",
                            body = "每天晚上、每周日、每月 1 号管家会自动复盘；一件事办完也会复盘一次。也可以点上面现在就复盘。",
                        )
                    }
                    else -> items(state.items, key = { it.id }) { r -> ReviewCard(r, time.ago(r.createdAt), Modifier.animateItem()) }
                }
            }
        }
    }
}

@Composable
private fun ReviewCard(r: Review, ago: String, modifier: Modifier = Modifier) {
    var open by remember(r.id) { mutableStateOf(false) }
    HearthCard(modifier = modifier.animateContentSize(), onClick = { open = !open }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            Tag(
                when (r.kind) {
                    "daily" -> "每日"
                    "weekly" -> "每周"
                    "monthly" -> "每月"
                    else -> "事务"
                },
            )
            Text(r.title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Text(ago, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (open) {
            MarkdownText(r.body, modifier = Modifier.padding(top = Spacing.xs))
            if (r.actions.isNotEmpty()) {
                Text("下一步建议", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = Spacing.xs))
                r.actions.forEach { a -> Text("· ${a.label}", style = MaterialTheme.typography.bodySmall) }
            }
        } else {
            Text(r.body.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().take(120), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
        }
    }
}

// ===========================================================================
// 管家眼中的我（用户模型）
// ===========================================================================

data class TraitsUiState(
    val loading: Boolean = true,
    val items: List<UserTrait> = emptyList(),
    val error: String? = null,
)

@HiltViewModel
class TraitsViewModel @Inject constructor(private val mind: MindRepository) : ViewModel() {
    private val _state = MutableStateFlow(TraitsUiState())
    val state: StateFlow<TraitsUiState> = _state.asStateFlow()

    fun load() {
        viewModelScope.launch {
            mind.traits()
                .onSuccess { list -> _state.update { it.copy(loading = false, items = list, error = null) } }
                .onFailure { e -> _state.update { it.copy(loading = false, error = e.message) } }
        }
    }

    /** 确认 / 改说法：置信度变为 1；否认：从列表消失，管家以后不再这样推断。 */
    fun patch(t: UserTrait, status: String, value: String? = null) {
        _state.update { s ->
            s.copy(
                items = if (status == "rejected") s.items.filterNot { it.id == t.id }
                else s.items.map { if (it.id == t.id) it.copy(status = status, confidence = 1.0, value = value?.let(::JsonPrimitive) ?: it.value) else it },
            )
        }
        viewModelScope.launch { mind.patchTrait(t.id, status, value).onFailure { load() } }
    }
}

private val TRAIT_KINDS = listOf(
    "fact" to "基本情况",
    "preference" to "偏好",
    "routine" to "作息与习惯",
    "decision_style" to "做决定的方式",
    "relation" to "家人与关系",
    "goal" to "在意的目标",
)

/** 把任意 JSON 值转成一句人话。 */
internal fun traitText(v: JsonElement?): String = when (v) {
    null, JsonNull -> ""
    is JsonPrimitive -> v.contentOrNull.orEmpty()
    is JsonArray -> v.joinToString("、") { traitText(it) }
    is JsonObject -> v.entries.joinToString("；") { (k, x) -> "$k：${traitText(x)}" }
}

/**
 * 需求 26：管家对主人的理解，每条都写着依据和把握；主人可以确认、改说法、否认。
 * 管家做推荐时引用这里的条目（决策卡上能看到用了哪条偏好）。
 */
@Composable
fun TraitsRoute(onBack: () -> Unit, viewModel: TraitsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<UserTrait?>(null) }
    LaunchedEffect(Unit) { viewModel.load() }
    Scaffold(topBar = { HearthTopBar("管家眼中的我", onBack = onBack) }) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(start = Spacing.page, end = Spacing.page, top = Spacing.xs, bottom = 48.dp),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs),
            modifier = Modifier.padding(padding).fillMaxSize(),
        ) {
            item {
                Text(
                    "这是管家从对话、你的选择和反馈里慢慢了解到的你。说得对就点 ✓，不对就点 ✕ 或改一下，它会按你说的来。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            when {
                state.loading -> item { SkeletonList() }
                state.error != null && state.items.isEmpty() -> item { ErrorState(state.error.orEmpty(), viewModel::load) }
                state.items.isEmpty() -> item {
                    EmptyState(
                        icon = Icons.Rounded.Face,
                        title = "还在了解你",
                        body = "多和管家聊几次、在决策卡上做几次选择，这里会慢慢出现它对你的理解。",
                    )
                }
                else -> TRAIT_KINDS.forEach { (kind, label) ->
                    val list = state.items.filter { it.kind == kind }
                    if (list.isEmpty()) return@forEach
                    item(key = "h-$kind") { SectionHeader(label, count = list.size, modifier = Modifier.padding(top = Spacing.sm)) }
                    items(list, key = { it.id }) { t ->
                        TraitRow(
                            t,
                            onConfirm = { viewModel.patch(t, "confirmed") },
                            onReject = { viewModel.patch(t, "rejected") },
                            onEdit = { editing = t },
                            modifier = Modifier.animateItem(),
                        )
                    }
                }
            }
        }
    }
    editing?.let { t ->
        var text by remember(t.id) { mutableStateOf(traitText(t.value)) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(t.key) },
            text = {
                OutlinedTextField(value = text, onValueChange = { text = it.take(200) }, modifier = Modifier.fillMaxWidth(), label = { Text("应该是") })
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.patch(t, "confirmed", text.trim())
                    editing = null
                }, enabled = text.isNotBlank()) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun TraitRow(t: UserTrait, onConfirm: () -> Unit, onReject: () -> Unit, onEdit: () -> Unit, modifier: Modifier = Modifier) {
    var showEvidence by remember(t.id) { mutableStateOf(false) }
    // 正文占满卡宽；标签和 ✓ ✎ ✕ 放在下面一行。以前三个按钮排在正文右边占掉 144dp，
    // 一句「工作日 7 点起，11 点半睡，周末会晚一点」被挤成窄窄一条、折好几行（真机 20261101）
    HearthCard(modifier = modifier.animateContentSize(), onClick = { showEvidence = !showEvidence }) {
        Text(t.key, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(traitText(t.value), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 2.dp))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
            // 标签放不下就整个换到下一行（字号调大时），不在标签里折字
            @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.weight(1f),
            ) {
                if (t.status == "confirmed") {
                    Tag("你确认过", container = HearthTheme.semantic.safeContainer, content = HearthTheme.semantic.safe)
                } else {
                    Tag("把握 ${(t.confidence * 100).toInt()}%")
                }
                if (t.evidence.isNotEmpty()) Tag("${t.evidence.size} 条依据")
            }
            if (t.status != "confirmed") {
                IconButton(onClick = onConfirm) { Icon(Icons.Rounded.Check, contentDescription = "说得对", tint = HearthTheme.semantic.safe) }
            }
            IconButton(onClick = onEdit) { Icon(Icons.Rounded.Edit, contentDescription = "改一下", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
            IconButton(onClick = onReject) { Icon(Icons.Rounded.Close, contentDescription = "不对", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        if (showEvidence) {
            t.evidence.takeLast(5).reversed().forEach { e ->
                Text(
                    "· " + listOfNotNull(evidenceLabel(e.type), e.note).joinToString("：") + if (e.at.length >= 10) "（${e.at.take(10)}）" else "",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun evidenceLabel(type: String) = when (type) {
    "chat" -> "对话里提到"
    "feedback" -> "你的反馈"
    "behavior" -> "你的习惯"
    "media" -> "图片里看到"
    "signal" -> "通知 / 短信"
    "decision" -> "你做的选择"
    "owner" -> "你亲口说的"
    else -> type
}

// ===========================================================================
// 手机敏感能力使用记录
// ===========================================================================

data class UsageLogUiState(val loading: Boolean = true, val items: List<DeviceUsageItem> = emptyList(), val error: String? = null)

@HiltViewModel
class UsageLogViewModel @Inject constructor(private val steward: StewardRepository) : ViewModel() {
    private val _state = MutableStateFlow(UsageLogUiState())
    val state: StateFlow<UsageLogUiState> = _state.asStateFlow()

    fun load() {
        viewModelScope.launch {
            steward.usageLog()
                .onSuccess { list -> _state.update { it.copy(loading = false, items = list, error = null) } }
                .onFailure { e -> _state.update { it.copy(loading = false, error = e.message) } }
        }
    }
}

private fun capabilityLabel(id: String) = when (id) {
    "sms" -> "短信"
    "calllog" -> "通话记录"
    "location" -> "位置"
    "media" -> "相册"
    "screen" -> "屏幕"
    "draft" -> "起草与打开"
    "contacts" -> "通讯录"
    "calendar" -> "日历"
    else -> id
}

/** 需求 23.7：管家什么时候、为什么用了哪项敏感能力。 */
@Composable
fun UsageLogRoute(onBack: () -> Unit, viewModel: UsageLogViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val time = LocalSessionUi.current.time
    LaunchedEffect(Unit) { viewModel.load() }
    Scaffold(topBar = { HearthTopBar("使用记录", onBack = onBack) }) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(start = Spacing.page, end = Spacing.page, top = Spacing.xs, bottom = 48.dp),
            verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
            modifier = Modifier.padding(padding).fillMaxSize(),
        ) {
            when {
                state.loading -> item { SkeletonList() }
                state.error != null && state.items.isEmpty() -> item { ErrorState(state.error.orEmpty(), viewModel::load) }
                state.items.isEmpty() -> item {
                    EmptyState(icon = Icons.Rounded.Visibility, title = "还没有记录", body = "管家每次看短信、位置、屏幕、通话记录都会记在这里。")
                }
                else -> items(state.items) { u ->
                    Row(Modifier.fillMaxWidth().padding(vertical = Spacing.xxs), horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                        Tag(capabilityLabel(u.capability))
                        Text(u.reason ?: "—", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Text(time.ago(u.at), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
