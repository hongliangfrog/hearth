package com.hearth.feature.settings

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
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.PauseCircle
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.hearth.core.data.repository.SystemRepository
import com.hearth.core.designsystem.component.ErrorState
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.ButlerPrefs
import com.hearth.core.model.PairedDevice
import com.hearth.core.model.Usage
import com.hearth.core.model.UsagePeriod
import com.hearth.core.ui.LocalSessionUi
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import javax.inject.Inject

/*
 * docs/ENTERPRISE_ROUNDS.md：
 *   R1.1 / R1.2 管家偏好与暂停（设置页里的一个分区，ButlerControls）
 *   R2.1 用量与花费（UsageDestination）
 *   R2.2 我的设备（DevicesDestination）
 */

@Serializable
data object UsageDestination

@Serializable
data object DevicesDestination

fun NavGraphBuilder.accountScreens(onBack: () -> Unit) {
    composable<UsageDestination> { UsageRoute(onBack) }
    composable<DevicesDestination> { DevicesRoute(onBack) }
}

// ======================================================================
// 管家偏好与暂停（R1.1、R1.2）
// ======================================================================

private val PROACTIVITY = listOf("quiet" to "安静", "balanced" to "适中", "active" to "积极")

private fun proactivityHint(p: String) = when (p) {
    "quiet" -> "只推紧急的事，自主醒来次数减少，其余进简报"
    "active" -> "更常自主查看家里的事，也更愿意提前提醒你"
    else -> "该提醒的提醒，日常信息放在今天页和简报里"
}

/** 暂停状态的文案：null 表示未暂停。 */
@Composable
private fun pausedLabel(pausedUntil: String?): String? {
    pausedUntil ?: return null
    if (pausedUntil == "forever") return "已暂停，直到你恢复"
    val time = LocalSessionUi.current.time
    val label = time.dueLabel(pausedUntil)
    return if (label.isBlank()) "已暂停" else "已暂停到 $label"
}

/**
 * 设置页里的“管家偏好”分区。改动立即保存到服务端，管家下一次醒来或推送时生效。
 * 非管理员只读。
 */
@Composable
internal fun ButlerControls(
    prefs: ButlerPrefs,
    pausedUntil: String?,
    enabled: Boolean,
    onPrefs: (ButlerPrefs) -> Unit,
    onPause: (PauseOption?) -> Unit,
) {
    var pickPause by remember { mutableStateOf(false) }
    var pickQuiet by remember { mutableStateOf<Boolean?>(null) } // true=开始，false=结束
    val paused = pausedLabel(pausedUntil)

    Column {
        // 暂停开关
        Row(
            Modifier
                .fillMaxWidth()
                .selectable(
                    selected = paused != null,
                    enabled = enabled,
                    role = Role.Switch,
                    onClick = { if (paused != null) onPause(null) else pickPause = true },
                )
                .padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.PauseCircle, null, tint = if (paused != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            Spacer(Modifier.size(Spacing.md))
            Column(Modifier.weight(1f)) {
                Text("暂停管家", style = MaterialTheme.typography.bodyLarge)
                Text(
                    paused ?: "暂停期间不自主醒来、不主动推送，所有改动都先问你",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (paused != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.size(Spacing.sm))
            Switch(checked = paused != null, onCheckedChange = null, enabled = enabled)
        }
        RowDivider()

        // 主动程度
        Column(Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Speed, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.size(Spacing.md))
                Text("主动程度", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.size(Spacing.xs))
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(start = 40.dp)) {
                PROACTIVITY.forEachIndexed { i, (id, label) ->
                    SegmentedButton(
                        selected = prefs.proactivity == id,
                        onClick = { if (prefs.proactivity != id) onPrefs(prefs.copy(proactivity = id)) },
                        enabled = enabled,
                        shape = SegmentedButtonDefaults.itemShape(i, PROACTIVITY.size),
                        label = { Text(label, maxLines = 1) },
                    )
                }
            }
            Text(
                proactivityHint(prefs.proactivity),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 40.dp, top = Spacing.xxs),
            )
        }
        RowDivider()

        // 免打扰
        Row(Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Bedtime, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.size(Spacing.md))
            Column(Modifier.weight(1f)) {
                Text("免打扰", style = MaterialTheme.typography.bodyLarge)
                Text("这段时间的推送顺延到结束后（紧急的除外）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { pickQuiet = true }, enabled = enabled) { Text(prefs.quietStart) }
            Text("–", color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { pickQuiet = false }, enabled = enabled) { Text(prefs.quietEnd) }
        }
        RowDivider()

        // 每日上限：滑动时本地显示，松手才保存
        var limit by remember(prefs.dailyLimit) { mutableFloatStateOf(prefs.dailyLimit.toFloat()) }
        Column(Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.size(40.dp))
                Text("每天最多主动推送", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Text(if (limit.toInt() == 0) "不推送" else "${limit.toInt()} 条", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            }
            Slider(
                value = limit,
                onValueChange = { limit = it },
                onValueChangeFinished = { if (limit.toInt() != prefs.dailyLimit) onPrefs(prefs.copy(dailyLimit = limit.toInt())) },
                valueRange = 0f..15f,
                steps = 14,
                enabled = enabled,
                modifier = Modifier.padding(start = 40.dp),
            )
            Text(
                "超出的放进简报；到期、安全类的紧急提醒不受限制",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 40.dp),
            )
        }
    }

    if (pickPause) PauseDialog(onDismiss = { pickPause = false }, onPick = {
        pickPause = false
        onPause(it)
    })
    pickQuiet?.let { start ->
        QuietTimeDialog(
            title = if (start) "免打扰开始" else "免打扰结束",
            initial = if (start) prefs.quietStart else prefs.quietEnd,
            onDismiss = { pickQuiet = null },
            onPick = { hm ->
                pickQuiet = null
                onPrefs(if (start) prefs.copy(quietStart = hm) else prefs.copy(quietEnd = hm))
            },
        )
    }
}

@Composable
private fun PauseDialog(onDismiss: () -> Unit, onPick: (PauseOption) -> Unit) {
    var choice by remember { mutableStateOf(PauseOption.Hour) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("暂停管家多久？") },
        text = {
            Column {
                PauseOption.entries.forEach { o ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .selectable(selected = choice == o, role = Role.RadioButton, onClick = { choice = o })
                            .padding(vertical = Spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = choice == o, onClick = null)
                        Spacer(Modifier.size(Spacing.sm))
                        Text(o.label)
                    }
                }
                Spacer(Modifier.size(Spacing.xs))
                Text(
                    "提醒照常按时响；对话仍可用，但建提醒、记账等改动都会先问你。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = { onPick(choice) }) { Text("暂停") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuietTimeDialog(title: String, initial: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val (h, m) = initial.split(":").let { (it.getOrNull(0)?.toIntOrNull() ?: 22) to (it.getOrNull(1)?.toIntOrNull() ?: 0) }
    val state = rememberTimePickerState(initialHour = h, initialMinute = m, is24Hour = true)
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = { onPick("%02d:%02d".format(state.hour, state.minute)) }) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    ) {
        Column(Modifier.padding(Spacing.lg)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.size(Spacing.md))
            TimePicker(state = state)
        }
    }
}

@Composable
private fun RowDivider() =
    HorizontalDivider(Modifier.padding(start = 56.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

// ======================================================================
// 用量与花费（R2.1）
// ======================================================================

data class UsageUiState(val loading: Boolean = true, val usage: Usage? = null, val error: String? = null)

@HiltViewModel
class UsageViewModel @Inject constructor(private val system: SystemRepository) : ViewModel() {
    private val _state = MutableStateFlow(UsageUiState())
    val state: StateFlow<UsageUiState> = _state.asStateFlow()

    init {
        load()
    }

    fun load() {
        _state.update { it.copy(loading = it.usage == null, error = null) }
        viewModelScope.launch {
            system.usage()
                .onSuccess { u -> _state.update { UsageUiState(loading = false, usage = u) } }
                .onFailure { e -> _state.update { it.copy(loading = false, error = e.message) } }
        }
    }
}

/** 12345 → 1.2 万；< 1 万原样 */
private fun tokensLabel(n: Long): String = when {
    n >= 100_000_000 -> "%.1f 亿".format(n / 100_000_000.0)
    n >= 10_000 -> "%.1f 万".format(n / 10_000.0)
    else -> n.toString()
}

@Composable
fun UsageRoute(onBack: () -> Unit, viewModel: UsageViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    Scaffold(topBar = { HearthTopBar("用量", onBack = onBack) }) { padding ->
        val usage = state.usage
        val error = state.error
        when {
            state.loading -> SkeletonList(Modifier.padding(padding))
            usage == null -> ErrorState(error ?: "加载失败", viewModel::load, Modifier.padding(padding))
            else -> LazyColumn(
                Modifier.padding(padding).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = Spacing.page, vertical = Spacing.md),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                item { PeriodCard("今天", usage.today) }
                item { PeriodCard("本月", usage.month) }
                if (usage.budgets.isNotEmpty()) {
                    item { SectionHeader("本月额度", modifier = Modifier.padding(top = Spacing.md)) }
                    items(usage.budgets, key = { it.provider }) { b ->
                        HearthCard {
                            val ratio = if (b.budget > 0) (b.used.toFloat() / b.budget).coerceIn(0f, 1f) else 0f
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(b.provider, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                                Text("${tokensLabel(b.used)} / ${tokensLabel(b.budget)}", style = MaterialTheme.typography.bodySmall)
                            }
                            Spacer(Modifier.size(Spacing.xs))
                            LinearProgressIndicator(
                                progress = { ratio },
                                color = if (ratio >= 0.8f) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
                item {
                    Text(
                        if (LocalSessionUi.current.onDevice) {
                            "统计的是这台手机调用模型的次数和 token（2.0 版起开始记，只存在手机上）。花费以模型服务商的账单为准（出厂是阿里云百炼，按量付费）。"
                        } else {
                            "统计的是家里 Hearth 调用模型的次数和 token；用到本月额度 80% 时管家会提醒你一次。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = Spacing.sm),
                    )
                }
            }
        }
    }
}

@Composable
private fun PeriodCard(title: String, p: UsagePeriod) {
    HearthCard {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.size(Spacing.sm))
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.lg)) {
            Stat("调用", "${p.calls} 次")
            Stat("token", tokensLabel(p.tokens))
            Stat("云端占比", if (p.calls == 0) "—" else "${p.cloudCalls * 100 / p.calls}%")
        }
        if (p.byPurpose.isNotEmpty()) {
            Spacer(Modifier.size(Spacing.md))
            val max = p.byPurpose.maxOf { it.tokens }.coerceAtLeast(1)
            p.byPurpose.forEach { b ->
                Column(Modifier.padding(vertical = Spacing.xxs)) {
                    Row {
                        Text(b.label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Text(
                            "${b.calls} 次 · ${tokensLabel(b.tokens)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    LinearProgressIndicator(
                        progress = { b.tokens.toFloat() / max },
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun Stat(label: String, value: String) {
    Column {
        Text(value, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ======================================================================
// 我的设备（R2.2）
// ======================================================================

data class DevicesUiState(
    val loading: Boolean = true,
    val devices: List<PairedDevice> = emptyList(),
    val error: String? = null,
    val message: String? = null,
)

@HiltViewModel
class DevicesViewModel @Inject constructor(private val system: SystemRepository) : ViewModel() {
    private val _state = MutableStateFlow(DevicesUiState())
    val state: StateFlow<DevicesUiState> = _state.asStateFlow()

    init {
        load()
    }

    fun load() {
        _state.update { it.copy(loading = it.devices.isEmpty(), error = null) }
        viewModelScope.launch {
            system.devices()
                .onSuccess { list -> _state.update { it.copy(loading = false, devices = list) } }
                .onFailure { e -> _state.update { it.copy(loading = false, error = e.message) } }
        }
    }

    fun remove(d: PairedDevice) {
        viewModelScope.launch {
            system.removeDevice(d.id)
                .onSuccess {
                    _state.update { s -> s.copy(devices = s.devices.filterNot { it.id == d.id }, message = "已移除 ${d.label}") }
                }
                .onFailure { e -> _state.update { it.copy(message = e.message ?: "移除失败") } }
        }
    }

    fun messageShown() = _state.update { it.copy(message = null) }
}

@Composable
fun DevicesRoute(onBack: () -> Unit, viewModel: DevicesViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var removing by remember { mutableStateOf<PairedDevice?>(null) }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            viewModel.messageShown()
        }
    }
    Scaffold(topBar = { HearthTopBar("我的设备", onBack = onBack) }, snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        val error = state.error
        when {
            state.loading -> SkeletonList(Modifier.padding(padding))
            error != null && state.devices.isEmpty() -> ErrorState(error, viewModel::load, Modifier.padding(padding))
            else -> LazyColumn(
                Modifier.padding(padding).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = Spacing.page, vertical = Spacing.md),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                item {
                    Text(
                        "手机丢了或换了，在这里移除，那台设备就再也连不上家里的 Hearth。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(state.devices, key = { it.id }) { d -> DeviceRow(d, onRemove = { removing = d }) }
            }
        }
    }
    removing?.let { d ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("移除 ${d.label}？") },
            text = {
                Text(
                    if (d.current) "这是你正在用的手机。移除后需要重新配对才能继续使用。" else "那台设备会立即断开，需要重新配对才能再用。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    removing = null
                    viewModel.remove(d)
                }) { Text("移除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun DeviceRow(d: PairedDevice, onRemove: () -> Unit) {
    val time = LocalSessionUi.current.time
    HearthCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.PhoneAndroid, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.size(Spacing.md))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(d.label, style = MaterialTheme.typography.bodyLarge)
                    if (d.current) Tag("这台")
                }
                Text(
                    "配对于 ${time.relativeDay(time.parse(d.createdAt)?.toLocalDate() ?: time.today())}" +
                        (d.lastUsedAt?.let { " · 最近使用 ${time.ago(it)}" } ?: " · 还没用过"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onRemove) { Text("移除", color = MaterialTheme.colorScheme.error) }
        }
    }
}
