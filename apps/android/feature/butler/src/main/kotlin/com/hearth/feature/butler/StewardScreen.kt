package com.hearth.feature.butler

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Contacts
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Email
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Screenshot
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.Launch
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.StewardRepository
import com.hearth.core.designsystem.component.EmptyState
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.component.rememberHaptics
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.CapabilityState
import com.hearth.core.model.CapabilityView
import com.hearth.core.model.StewardState
import com.hearth.core.signals.device.DeviceCapability
import com.hearth.core.signals.device.DeviceSenses
import com.hearth.core.signals.device.NotesCapability
import com.hearth.core.ui.LocalSessionUi
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import javax.inject.Inject

@Serializable
data class StewardDestination(
    /** 从“管家申请权限”的推送进来时，高亮这一项 */
    val focus: String? = null,
)

data class StewardUiState(
    val loading: Boolean = true,
    val capabilities: List<CapabilityView> = emptyList(),
    val steward: StewardState? = null,
    val busy: Set<String> = emptySet(),
    val message: String? = null,
    /** 管家眼中的我（固定栏目） */
    val portrait: List<com.hearth.core.model.PortraitField> = emptyList(),
)

@HiltViewModel
class StewardViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repo: StewardRepository,
    private val senses: DeviceSenses,
) : ViewModel() {
    private val _state = MutableStateFlow(StewardUiState())
    val state: StateFlow<StewardUiState> = _state.asStateFlow()

    fun device(id: String): DeviceCapability? = senses.find(id)

    fun load() {
        viewModelScope.launch {
            // 先上报一次清单：刚在系统里授了权，服务端马上能看到
            val caps = withContext(Dispatchers.IO) { senses.syncManifest() }.getOrNull() ?: repo.capabilities().getOrNull()
            val s = repo.state().getOrNull()
            val portrait = repo.portrait().getOrNull()
            _state.update { it.copy(loading = false, capabilities = caps ?: it.capabilities, steward = s ?: it.steward, portrait = portrait ?: it.portrait) }
        }
    }

    /** 主人改一栏画像（空表示清掉）。 */
    fun savePortrait(field: String, value: String) {
        val next = _state.value.portrait.map { if (it.field == field) it.copy(value = value.trim()) else it }
        _state.update { it.copy(portrait = next) }
        viewModelScope.launch {
            repo.updatePortrait(listOf(com.hearth.core.model.PortraitField(field, value.trim())))
                .onSuccess { list -> _state.update { it.copy(portrait = list, message = "已更新") } }
                .onFailure { e -> _state.update { it.copy(message = e.message ?: "保存失败") } }
        }
    }

    fun toggle(id: String, enabled: Boolean) {
        _state.update { it.copy(busy = it.busy + id) }
        viewModelScope.launch {
            repo.setCapability(id, enabled)
                .onSuccess { v ->
                    _state.update { s -> s.copy(busy = s.busy - id, capabilities = s.capabilities.map { if (it.id == id) v else it }, message = if (enabled) "已开启「${v.title}」" else "已收回「${v.title}」") }
                    // 开启后立即采一次，管家马上能看到
                    if (enabled) withContext(Dispatchers.IO) { runCatching { senses.syncAll() } }
                }
                .onFailure { e -> _state.update { it.copy(busy = it.busy - id, message = e.message ?: "操作失败") } }
        }
    }

    fun setNotesFolder(uri: Uri) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        (senses.find("notes") as? NotesCapability)?.setFolder(context, uri)
        load()
    }

    fun deleteNote(id: String) {
        _state.update { s -> s.copy(steward = s.steward?.let { st -> st.copy(notes = st.notes.filterNot { it.id == id }) }) }
        viewModelScope.launch { repo.deleteNote(id) }
    }

    fun wake() {
        viewModelScope.launch {
            repo.wake()
                .onSuccess { _state.update { it.copy(message = "管家开始看了，稍后在“管家在想什么”里看结果") } }
                .onFailure { e -> _state.update { it.copy(message = e.message ?: "操作失败") } }
        }
    }

    fun messageShown() = _state.update { it.copy(message = null) }
}

/**
 * 管家的感官与双手（docs/STEWARD.md 第 7 节）+ 管家在想什么。
 * 每项能力：能让管家做什么、需要什么系统权限、一个开关。打开时先申请系统权限，再告诉家里的 Hearth。
 */
@Composable
fun StewardRoute(
    focus: String?,
    onBack: () -> Unit,
    onOpenConversation: (String) -> Unit,
    viewModel: StewardViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var tab by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        viewModel.load()
        onPauseOrDispose { }
    }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            viewModel.messageShown()
        }
    }
    Scaffold(
        topBar = { HearthTopBar("管家的感官与双手", onBack = onBack) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            TabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("授权") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("眼中的我") })
                Tab(selected = tab == 2, onClick = { tab = 2 }, text = { Text("在想什么") })
            }
            when (tab) {
                0 -> GrantsTab(state, focus, viewModel)
                1 -> PortraitTab(state, viewModel)
                else -> ThinkingTab(state, viewModel, onOpenConversation)
            }
        }
    }
}

@Composable
private fun GrantsTab(state: StewardUiState, focus: String?, vm: StewardViewModel) {
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = Spacing.page, vertical = Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        item {
            Text(
                "给管家开哪一项，它就能看到、用到哪一项；拿来做什么，由它对照你的家庭目标自己判断，拿不准的会先问你。随时可以收回。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val (ready, later) = state.capabilities.partition { it.state != CapabilityState.ComingSoon }
        items(ready, key = { it.id }) { c ->
            CapabilityCard(c, highlighted = c.id == focus, busy = c.id in state.busy, device = vm.device(c.id), onToggle = { vm.toggle(c.id, it) }, onNotesFolder = vm::setNotesFolder)
        }
        if (later.isNotEmpty()) {
            item { SectionHeader("即将支持", modifier = Modifier.padding(top = Spacing.md)) }
            items(later, key = { it.id }) { c -> CapabilityCard(c, highlighted = false, busy = false, device = null, onToggle = {}, onNotesFolder = {}) }
        }
    }
}

@Composable
private fun CapabilityCard(
    c: CapabilityView,
    highlighted: Boolean,
    busy: Boolean,
    device: DeviceCapability?,
    onToggle: (Boolean) -> Unit,
    onNotesFolder: (Uri) -> Unit,
) {
    val context = LocalContext.current
    val haptics = rememberHaptics()
    var askedPermission by remember { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r.values.all { it }) onToggle(true)
    }
    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            onNotesFolder(uri)
            onToggle(true)
        }
    }
    val enabled = c.state == CapabilityState.Enabled
    // 打开：先确保系统权限；已具备时直接开
    val turnOn = {
        when {
            c.id == "notes" && !(device?.permitted(context) ?: false) -> folderLauncher.launch(null)
            c.id == "usage" && !(device?.permitted(context) ?: false) -> {
                askedPermission = true
                context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            }
            device != null && device.permissions.isNotEmpty() && !device.permitted(context) -> permissionLauncher.launch(device.permissions.toTypedArray())
            else -> onToggle(true)
        }
    }
    // 从系统设置返回时，如果刚授了使用情况权限，自动打开
    LifecycleResumeEffect(askedPermission) {
        if (askedPermission && device?.permitted(context) == true && !enabled) {
            askedPermission = false
            onToggle(true)
        }
        onPauseOrDispose { }
    }
    HearthCard(
        color = if (highlighted) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f) else MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.animateContentSize(),
    ) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Icon(iconOf(c.id), null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 2.dp).size(22.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(c.title, style = MaterialTheme.typography.titleSmall)
                    when (c.state) {
                        CapabilityState.Enabled -> Tag("已开启", container = HearthTheme.semantic.safeContainer, content = HearthTheme.semantic.safe)
                        CapabilityState.NeedsPermission -> Tag("需要手机授权")
                        CapabilityState.ComingSoon -> Tag("即将支持")
                        CapabilityState.Available -> Unit
                    }
                }
                Text(c.description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                device?.specialPermission?.takeIf { !enabled }?.let {
                    Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (c.id == "notes" && enabled) {
                    TextButton(onClick = { folderLauncher.launch(null) }, contentPadding = PaddingValues(0.dp)) { Text("换一个文件夹") }
                }
            }
            if (c.state != CapabilityState.ComingSoon) {
                Switch(
                    checked = enabled,
                    enabled = !busy,
                    onCheckedChange = { on ->
                        haptics.toggle()
                        if (on) turnOn() else onToggle(false)
                    },
                    modifier = Modifier.semantics { contentDescription = "${c.title}：${if (enabled) "已开启" else "未开启"}" },
                )
            }
        }
    }
}

@Composable
private fun ThinkingTab(state: StewardUiState, vm: StewardViewModel, onOpenConversation: (String) -> Unit) {
    val s = state.steward
    val time = LocalSessionUi.current.time
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = Spacing.page, vertical = Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        if (s == null || !s.enabled) {
            item {
                EmptyState(
                    icon = Icons.Rounded.AutoAwesome,
                    title = "自主管家还没开启",
                    body = "在家里主机的 config/hearth.yaml 里把 steward.enabled 设为 true。开启后，管家会定时、或者有新情况时自己看一遍，对照你的目标决定要不要做点什么。",
                )
            }
            return@LazyColumn
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(
                    if (s.unseen > 0) "有 ${s.unseen} 条新情况等管家看" else "新情况都看过了",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                FilledTonalButton(onClick = vm::wake) { Text("现在看看") }
            }
        }
        s.conversationId?.let { id ->
            item {
                TextButton(onClick = { onOpenConversation(id) }, contentPadding = PaddingValues(0.dp)) { Text("打开管家工作台，和它聊聊它的判断") }
            }
        }

        item { SectionHeader("最近的工作", modifier = Modifier.padding(top = Spacing.sm)) }
        if (s.runs.isEmpty()) item { Text("还没有工作记录", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        items(s.runs, key = { it.id }) { r ->
            HearthCard {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        Text(time.ago(r.startedAt), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Tag(r.trigger)
                        if (r.toolCalls > 0) Tag("做了 ${r.toolCalls} 件事")
                        if (r.status == "failed") Tag("没完成", container = MaterialTheme.colorScheme.errorContainer, content = MaterialTheme.colorScheme.onErrorContainer)
                    }
                    Text(
                        r.summary ?: if (r.status == "running") "正在看…" else "这次没有需要处理的事",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }

        if (s.wakes.isNotEmpty()) {
            item { SectionHeader("管家约好的", modifier = Modifier.padding(top = Spacing.md)) }
            items(s.wakes, key = { it.at + it.reason }) { w ->
                Text("${time.parse(w.at)?.let { java.time.format.DateTimeFormatter.ofPattern("M月d日 HH:mm").format(it) }.orEmpty()}  ${w.reason}", style = MaterialTheme.typography.bodyMedium)
            }
        }

        item { SectionHeader("管家的做事规矩", count = s.notes.size.takeIf { it > 0 }, modifier = Modifier.padding(top = Spacing.md)) }
        item {
            Text(
                "管家从你的话和反馈里总结出来的规矩，下次做事时会照着做。不对的可以删掉，也可以在对话里直接告诉它“以后……”。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        items(s.notes, key = { it.id }) { n ->
            HearthCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(n.content, style = MaterialTheme.typography.bodyMedium)
                        Text(if (n.origin == "owner") "你要求的" else "管家自己总结的", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { vm.deleteNote(n.id) }) { Icon(Icons.Rounded.DeleteOutline, contentDescription = "删掉这条规矩") }
                }
            }
        }
        item { Spacer(Modifier.size(Spacing.xl)) }
    }
}

/**
 * 管家眼中的我（docs/BENCHMARK.md T2）：管家对你的整体理解，每次对话都会带上。
 * 管家自己慢慢补充；写得不对的，点一下直接改。
 */
@Composable
private fun PortraitTab(state: StewardUiState, vm: StewardViewModel) {
    var editing by remember { mutableStateOf<com.hearth.core.model.PortraitField?>(null) }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = Spacing.page, vertical = Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        item {
            Text(
                "这是管家对你的理解，它会从对话和你开放的信息里慢慢补充，每次和你说话时都会参考。写得不对的，点一下改掉。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        items(state.portrait, key = { it.field }) { f ->
            HearthCard(onClick = { editing = f }) {
                Text(f.field, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                Text(
                    f.value.ifBlank { "还不了解，点这里告诉管家" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (f.value.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
    editing?.let { f ->
        var text by remember(f.field) { mutableStateOf(f.value) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(f.field) },
            text = {
                androidx.compose.material3.OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(200) },
                    minLines = 2,
                    placeholder = { Text("一两句话就好，例如“工作日 7 点起，11 点半睡”") },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.savePortrait(f.field, text)
                    editing = null
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("取消") } },
        )
    }
}

private fun iconOf(id: String): ImageVector = when (id) {
    "calendar" -> Icons.Rounded.CalendarMonth
    "screenshot" -> Icons.Rounded.Screenshot
    "notes" -> Icons.Rounded.EditNote
    "contacts" -> Icons.Rounded.Contacts
    "usage" -> Icons.Rounded.Apps
    "email" -> Icons.Rounded.Email
    "weather" -> Icons.Rounded.WbSunny
    "web" -> Icons.Rounded.Public
    "alarm" -> Icons.Rounded.Alarm
    "apps" -> Icons.Rounded.Launch
    else -> Icons.Rounded.Extension
}

@Suppress("unused")
private fun Modifier.fullWidth() = fillMaxWidth()
