package com.hearth.feature.butler

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.StewardRepository
import com.hearth.core.designsystem.component.ButtonStyle
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.CapabilityState
import com.hearth.core.signals.device.DeviceSenses
import com.hearth.core.signals.device.PermissionCenter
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

@Serializable data object PermissionsDestination

data class PermissionUiState(
    val entries: List<PermissionCenter.Entry> = emptyList(),
    /** 一键授予进行中：正在逐个跳转特殊授权 */
    val walking: Boolean = false,
    val message: String? = null,
) {
    val granted: Int get() = entries.count { it.granted }
}

@HiltViewModel
class PermissionViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    val center: PermissionCenter,
    private val senses: DeviceSenses,
    private val steward: StewardRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(PermissionUiState())
    val state: StateFlow<PermissionUiState> = _state.asStateFlow()
    private var lastGranted = -1

    /** 重新检查（每次回到页面）；授予数量有变化就同步给家里并打开对应能力。 */
    fun refresh() {
        val entries = center.status()
        _state.update { it.copy(entries = entries) }
        val now = entries.count { it.granted }
        if (now != lastGranted) {
            lastGranted = now
            syncCapabilities()
        }
    }

    /** 本轮一键授予已经跳转过的特殊授权（主人跳过的不再反复打开）。 */
    private val visited = mutableSetOf<String>()

    fun setWalking(on: Boolean) {
        if (on) visited.clear()
        _state.update { it.copy(walking = on) }
    }

    /** 系统权限弹框正在显示（弹框关闭时页面也会 onResume，这时不跳特殊授权）。 */
    var dialogPending = false

    /** 下一项要跳转的特殊授权；没有了就结束一键授予。 */
    fun nextSpecial(): android.content.Intent? {
        val next = center.pendingSpecial().firstOrNull { it.id !in visited }
        if (next == null) {
            setWalking(false)
            return null
        }
        visited += next.id
        return center.intentFor(next.id)
    }

    /**
     * 主人已经同意给管家全部权限（需求 23.2）：系统权限具备的手机能力默认开启。
     * 不想让管家用的某项，仍然可以在“管家的感官与双手”里单独关掉。
     */
    private fun syncCapabilities() {
        viewModelScope.launch {
            val catalog = withContext(Dispatchers.IO) { senses.syncManifest() }.getOrNull() ?: return@launch
            var opened = 0
            for (view in catalog) {
                if (view.origin != "device" || view.state != CapabilityState.Available) continue
                val cap = senses.find(view.id) ?: continue
                if (!cap.permitted(context)) continue
                if (steward.setCapability(view.id, true).isSuccess) opened++
            }
            if (opened > 0) {
                withContext(Dispatchers.IO) { senses.syncManifest() }
                _state.update { it.copy(message = "已为管家打开 $opened 项手机能力") }
            }
        }
    }

    fun copyScript() {
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Hearth 权限脚本", center.adbScript()))
        _state.update { it.copy(message = "脚本已复制，粘贴到电脑终端执行") }
    }
}

/**
 * 权限中心（需求 23）：一键授予全部 → 系统弹框逐组批准 → 后台定位 → 特殊授权逐个跳转。
 * 每次回到页面自动复查；授予后对应的手机能力自动打开。
 */
@Composable
fun PermissionRoute(onBack: () -> Unit, viewModel: PermissionViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var showScript by remember { mutableStateOf(false) }

    // 一键授予的三段：运行时弹框 → 后台定位弹框 → 特殊授权逐个跳转。
    // 特殊授权统一由下面的 LifecycleResumeEffect 推进：每回到页面一次，打开下一项。
    val backgroundLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        viewModel.dialogPending = false
        viewModel.refresh()
    }
    val runtimeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        viewModel.dialogPending = false
        viewModel.refresh()
        val bg = viewModel.center.backgroundBatch()
        if (state.walking && bg.isNotEmpty()) {
            viewModel.dialogPending = true
            backgroundLauncher.launch(bg)
        }
    }

    LifecycleResumeEffect(state.walking) {
        viewModel.refresh()
        if (state.walking && !viewModel.dialogPending) {
            viewModel.nextSpecial()?.let { runCatching { context.startActivity(it) } }
        }
        onPauseOrDispose { }
    }

    val grantAll: () -> Unit = {
        val runtime = viewModel.center.runtimeBatch()
        val bg = viewModel.center.backgroundBatch()
        viewModel.dialogPending = runtime.isNotEmpty() || bg.isNotEmpty()
        viewModel.setWalking(true)
        when {
            runtime.isNotEmpty() -> runtimeLauncher.launch(runtime)
            bg.isNotEmpty() -> backgroundLauncher.launch(bg)
        }
    }

    Scaffold(topBar = { HearthTopBar("权限中心", onBack = onBack) }) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(start = Spacing.page, end = Spacing.page, top = Spacing.xs, bottom = 48.dp),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs),
            modifier = Modifier.padding(padding).fillMaxSize(),
        ) {
            item {
                HearthCard(color = MaterialTheme.colorScheme.primaryContainer) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        Icon(Icons.Rounded.Shield, null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                        Column(Modifier.weight(1f)) {
                            Text("已授予 ${state.granted}/${state.entries.size} 项", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                            Text(
                                "权限越全，管家看得越清楚、能替你做的越多。每次使用都会记在“使用记录”里；付款、签字、对外发送永远要你亲自按。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                            )
                        }
                    }
                    LinearProgressIndicator(
                        progress = { if (state.entries.isEmpty()) 0f else state.granted.toFloat() / state.entries.size },
                        modifier = Modifier.fillMaxWidth().padding(top = Spacing.xs).height(6.dp),
                    )
                    HearthButton(
                        if (state.granted == state.entries.size && state.entries.isNotEmpty()) "全部已授予" else "一键授予全部",
                        onClick = grantAll,
                        enabled = state.granted < state.entries.size,
                        loading = state.walking,
                        modifier = Modifier.fillMaxWidth().padding(top = Spacing.xs),
                    )
                }
            }
            state.message?.let { msg -> item { Text(msg, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) } }

            val runtime = state.entries.filter { it.kind != PermissionCenter.Kind.Special }
            val special = state.entries.filter { it.kind == PermissionCenter.Kind.Special }
            item { SectionHeader("系统弹框授予", count = runtime.size, modifier = Modifier.padding(top = Spacing.sm)) }
            items(runtime, key = { it.id }) { e ->
                PermissionRow(e, onGrant = {
                    if (e.kind == PermissionCenter.Kind.Background) {
                        val bg = viewModel.center.backgroundBatch()
                        if (bg.isNotEmpty()) backgroundLauncher.launch(bg) else context.startActivity(viewModel.center.appDetails())
                    } else {
                        runtimeLauncher.launch(e.permissions.toTypedArray())
                    }
                })
            }
            item { SectionHeader("需要在系统设置里打开", count = special.size, modifier = Modifier.padding(top = Spacing.sm)) }
            items(special, key = { it.id }) { e ->
                PermissionRow(e, onGrant = { context.startActivity(viewModel.center.intentFor(e.id)) })
            }
            item {
                Column(Modifier.padding(top = Spacing.md)) {
                    Text(
                        "系统拒绝弹框（之前点过“不再询问”）时，点该项会打开应用详情页，在“权限”里手动打开。",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = { context.startActivity(viewModel.center.appDetails()) }) { Text("打开应用详情页") }
                    TextButton(onClick = { showScript = !showScript }) { Text(if (showScript) "收起电脑一键授予" else "用电脑一键授予（adb）") }
                    if (showScript) {
                        HearthCard {
                            Text(viewModel.center.adbScript(), style = MaterialTheme.typography.bodySmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace))
                        }
                        HearthButton("复制脚本", onClick = viewModel::copyScript, icon = Icons.Rounded.ContentCopy, style = ButtonStyle.Tonal, modifier = Modifier.padding(top = Spacing.xs))
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(e: PermissionCenter.Entry, onGrant: () -> Unit) {
    HearthCard(onClick = if (e.granted) null else onGrant) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Icon(
                if (e.granted) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                contentDescription = if (e.granted) "已授予" else "未授予",
                tint = if (e.granted) HearthTheme.semantic.safe else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(e.title, style = MaterialTheme.typography.titleSmall)
                Text(e.why, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!e.granted) Text("去授予", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
    }
}
