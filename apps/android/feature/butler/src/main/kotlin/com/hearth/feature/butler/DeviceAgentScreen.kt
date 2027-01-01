package com.hearth.feature.butler

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.agent.CLOUD_PRESETS
import com.hearth.core.data.agent.CloudModelConfig
import com.hearth.core.data.agent.CloudModelStore
import com.hearth.core.data.repository.SystemRepository
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.ui.LocalSessionUi
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class DeviceAgentUiState(
    val model: CloudModelConfig = CloudModelConfig(),
    /** Hearth 上的家庭工具范围；null 表示还没取到 */
    val scope: String? = null,
    val saving: Boolean = false,
    /** 直连月度预算（来自家里的上报响应）；null 表示还没同步过 */
    val budget: com.hearth.core.data.agent.DeviceBudgetState? = null,
    /** 端侧模型状态（docs/shengji/UPGRADE_REQUIREMENTS.md D-1/D-2） */
    val onDevice: OnDeviceStatus = OnDeviceStatus(),
)

data class OnDeviceStatus(
    /** 设备上有没有可用的端侧推理运行时（ServiceLoader 注册） */
    val runtimeReady: Boolean = false,
    val runtimes: List<String> = emptyList(),
    /** 已下载的模型名 */
    val installedModel: String? = null,
)

@HiltViewModel
class DeviceAgentViewModel @Inject constructor(
    private val models: CloudModelStore,
    private val system: SystemRepository,
    usage: com.hearth.core.data.agent.DeviceUsageReporter,
    onDeviceModels: com.hearth.core.data.ondevice.DeviceModelManager,
    onDeviceLlm: com.hearth.core.data.ondevice.OnDeviceLlmHolder,
) : ViewModel() {
    private val scope = MutableStateFlow<String?>(null)
    private val saving = MutableStateFlow(false)
    private val messages = Channel<String>(Channel.BUFFERED)
    val messageFlow = messages.receiveAsFlow()
    private val onDevice = MutableStateFlow(OnDeviceStatus(runtimeReady = onDeviceLlm.runtimeIds.isNotEmpty(), runtimes = onDeviceLlm.runtimeIds))
    private val onDeviceInstalled = onDeviceModels.installed
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val state: StateFlow<DeviceAgentUiState> = combine(
        models.config,
        scope,
        saving,
        usage.budget,
        onDevice,
    ) { m, s, sv, b, od ->
        DeviceAgentUiState(
            model = m,
            scope = s,
            saving = sv,
            budget = b,
            onDevice = od.copy(installedModel = onDeviceInstalled.value?.info?.label),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DeviceAgentUiState())

    init {
        viewModelScope.launch { system.settings().onSuccess { scope.value = it.deviceAgentScope } }
    }

    fun save(baseUrl: String, model: String, provider: String, key: String) {
        val url = baseUrl.trim()
        if (!url.startsWith("https://") && !url.startsWith("http://")) {
            viewModelScope.launch { messages.send("地址需要以 https:// 开头") }
            return
        }
        saving.value = true
        viewModelScope.launch {
            models.save(url, model, provider, key.ifBlank { null })
            models.setEnabled(true)
            saving.value = false
            messages.send("已保存。Key 加密保存在这台手机上，不会上传")
        }
    }

    fun setEnabled(v: Boolean) = viewModelScope.launch { models.setEnabled(v) }

    /** 连接测试：真发一次最小对话（模型名为空时只列清单），结果走 snackbar。 */
    fun testConnection(url: String, model: String, key: String) {
        saving.value = true
        viewModelScope.launch {
            val result = runCatching { models.test(url, key.ifBlank { null }, model) }
                .getOrElse { e ->
                    // 不允许“没原因的失败”：只写一句「测试失败」会把 CloudErrors 辛苦分好的类全抹平。
                    // 取消不是错误，原样抛出去（把它当失败文案是 runCatching 在协程里的经典坑）。
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    "测试没走通：${e.javaClass.simpleName}${e.message?.let { ": $it" }?.take(140) ?: ""}"
                }
            saving.value = false
            messages.send(result)
        }
    }

    fun forget() = viewModelScope.launch {
        models.clear()
        messages.send("已删除云端模型配置")
    }

    fun setScope(value: String) {
        val previous = scope.value
        scope.update { value }
        viewModelScope.launch {
            system.setDeviceAgentScope(value)
                .onSuccess { scope.value = it.deviceAgentScope }
                .onFailure { e ->
                    scope.value = previous
                    messages.send(e.message ?: "保存失败")
                }
        }
    }
}

private data class ScopeOption(val id: String, val title: String, val body: String)

private val SCOPES = listOf(
    ScopeOption("off", "不使用", "手机直连的云端模型不能用家里的任何数据"),
    ScopeOption("chat", "只聊天", "可以聊天，但看不到家里的事务、账目和记忆"),
    ScopeOption("read", "可以查看", "能查简报、事务、账目、目标，这些内容会发给云端模型；不能修改"),
    ScopeOption("all", "查看和办事", "还能建事务、改提醒、记进展；需要确认的操作照样需要你确认"),
)

/**
 * 手机直连云端（docs/AGENT_RUNTIMES.md 第 4 章）：家里主机离线或在外面时，手机直接调用云端大模型，
 * 仍然可以使用家里的工具（范围由主人决定，默认不允许）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DeviceAgentRoute(onBack: () -> Unit, viewModel: DeviceAgentViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) { viewModel.messageFlow.collect { snackbar.showSnackbar(it) } }
    val admin = LocalSessionUi.current.isAdmin
    val m = state.model

    var baseUrl by rememberSaveable(m.baseUrl) { mutableStateOf(m.baseUrl) }
    var model by rememberSaveable(m.model) { mutableStateOf(m.model) }
    var provider by rememberSaveable(m.provider) { mutableStateOf(m.provider) }
    var key by rememberSaveable { mutableStateOf("") }

    Scaffold(topBar = { HearthTopBar("大脑与模型", onBack = onBack) }, snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Column(
            Modifier.padding(padding).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Spacing.page, vertical = Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            OnDeviceSection()
            HearthCard(color = HearthTheme.semantic.cloudContainer.copy(alpha = 0.5f)) {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Icon(Icons.Rounded.Cloud, null, tint = HearthTheme.semantic.cloud)
                    Text(
                        "对话会直接发给你选的云端模型。家里的数据是否一起发送，由下面的“家庭工具范围”决定。每次使用都会记在出网记录里。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            SectionHeader("云端模型", modifier = Modifier.padding(top = Spacing.xs))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("启用", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Switch(checked = m.enabled, onCheckedChange = viewModel::setEnabled, enabled = m.hasKey)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                CLOUD_PRESETS.forEach { p ->
                    FilterChip(
                        selected = baseUrl == p.baseUrl,
                        onClick = {
                            baseUrl = p.baseUrl
                            model = p.model
                            provider = p.id
                        },
                        label = { Text(p.label) },
                    )
                }
            }
            OutlinedTextField(baseUrl, { baseUrl = it }, label = { Text("接口地址（OpenAI 兼容）") }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(model, { model = it }, label = { Text("模型名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                key,
                { key = it },
                label = { Text(if (m.hasKey) "API Key（已保存，留空不修改）" else "API Key") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                HearthButton("保存", { viewModel.save(baseUrl, model, provider, key.also { key = "" }) }, enabled = baseUrl.isNotBlank() && model.isNotBlank() && (m.hasKey || key.isNotBlank()), loading = state.saving)
                HearthButton("测试连接", { viewModel.testConnection(baseUrl, model, key) }, enabled = baseUrl.isNotBlank(), style = com.hearth.core.designsystem.component.ButtonStyle.Text)
                if (m.hasKey) HearthButton("删除配置", { viewModel.forget() }, style = com.hearth.core.designsystem.component.ButtonStyle.Text)
            }

            SectionHeader("家庭工具范围", modifier = Modifier.padding(top = Spacing.md))
            if (!admin) {
                Text("只有管理员可以修改。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            SCOPES.forEach { o ->
                val selected = state.scope == o.id
                Row(
                    Modifier
                        .fillMaxWidth()
                        .selectable(selected, enabled = admin && state.scope != null, role = Role.RadioButton, onClick = { viewModel.setScope(o.id) })
                        .padding(vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                ) {
                    RadioButton(selected = selected, onClick = null, enabled = admin)
                    Column(Modifier.weight(1f)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
                            Text(o.title, style = MaterialTheme.typography.bodyLarge)
                            if (o.id == "read" || o.id == "all") Tag("会发送家里的数据")
                        }
                        Text(o.body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            SectionHeader("用量与预算", modifier = Modifier.padding(top = Spacing.md))
            val budget = state.budget
            if (budget == null) {
                Text(
                    "还没有用量记录。直连的 token 用量会计入全家的月度预算，超额后自动改用端侧模型。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    when {
                        budget.tokens == null -> "本月直连用量 ${budget.used / 10000} 万 token（未设预算上限）"
                        budget.exceeded -> "本月直连用量 ${budget.used / 10000} 万 token，已超预算；连不上家里时会改用端侧模型"
                        else -> {
                            val cap = budget.tokens ?: 0
                            "本月直连用量 ${budget.used / 10000} 万 token，占预算 ${if (cap > 0) ((budget.used * 100) / cap).toInt() else 0}%"
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (budget.exceeded) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            SectionHeader("端侧模型（离线兜底）", modifier = Modifier.padding(top = Spacing.md))
            val od = state.onDevice
            Text(
                when {
                    od.runtimeReady && od.installedModel != null -> "运行时就绪（${od.runtimes.joinToString()}）；已安装 ${od.installedModel}"
                    od.runtimeReady -> "运行时就绪（${od.runtimes.joinToString()}）；模型未下载"
                    else -> "这台手机还没有端侧推理运行时。家里连不上且没配直连时，交代的事会先记下，联网后交给管家。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
