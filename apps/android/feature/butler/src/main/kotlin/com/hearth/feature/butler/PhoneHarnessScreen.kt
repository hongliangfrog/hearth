package com.hearth.feature.butler

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.agent.PhoneHarness
import com.hearth.core.data.agent.PhoneHarnessConfig
import com.hearth.core.designsystem.component.ButtonStyle
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.theme.HearthShape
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
import kotlinx.coroutines.launch
import javax.inject.Inject

data class PhoneHarnessUiState(
    val config: PhoneHarnessConfig = PhoneHarnessConfig(),
    /** null：正常；其他为问题说明；checking 时为 "检查中" */
    val status: String? = "尚未检查",
    val setupCommand: String? = null,
)

@HiltViewModel
class PhoneHarnessViewModel @Inject constructor(private val harness: PhoneHarness) : ViewModel() {
    private val status = MutableStateFlow<String?>("尚未检查")
    private val command = MutableStateFlow<String?>(null)
    private val messages = Channel<String>(Channel.BUFFERED)
    val messageFlow = messages.receiveAsFlow()

    val state: StateFlow<PhoneHarnessUiState> = combine(harness.config, status, command) { c, s, cmd -> PhoneHarnessUiState(c, s, cmd) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PhoneHarnessUiState())

    init {
        check()
    }

    fun check() {
        status.value = "检查中"
        viewModelScope.launch { status.value = harness.check() }
    }

    /**
     * 生成 Termux 中执行的配置命令：写入家里 Hearth 的地址与一个专用 MCP 令牌（作用域 mcp + device）。
     * 云端 API Key 不经过 App：用户在 Termux 中自己填写，Key 只存在 Termux 里。
     */
    fun generateCommand(serverUrl: String) {
        viewModelScope.launch {
            harness.issueHearthToken()
                .onSuccess { token ->
                    command.value = buildString {
                        append("hearth-phone-dsh setup")
                        append(" --hearth '").append(serverUrl.trimEnd('/')).append("'")
                        append(" --token '").append(token).append("'")
                        append(" --deepseek-key '<你的 DeepSeek API Key>'")
                    }
                }
                .onFailure { e -> messages.send(e.message ?: "生成失败") }
        }
    }

    fun pair(port: Int, secret: String) {
        if (secret.isBlank()) return
        viewModelScope.launch {
            harness.pair(port, secret)
            check()
            messages.send("已配对")
        }
    }

    fun unpair() = viewModelScope.launch {
        harness.unpair()
        status.value = "还没有配对"
    }
}

/**
 * 手机上的 DeepSeek Harness（docs/PHONE_AGENT.md）：在同一台手机的 Termux 里运行完整的 DeepSeek Harness 智能体，
 * 模型用云端 API，工具用家里 Hearth 的（主人授权范围内）。适合在外面、家里主机休眠、需要复杂多步处理时。
 */
@Composable
fun PhoneHarnessRoute(onBack: () -> Unit, viewModel: PhoneHarnessViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) { viewModel.messageFlow.collect { snackbar.showSnackbar(it) } }
    val context = LocalContext.current
    val session = LocalSessionUi.current
    var port by rememberSaveable { mutableStateOf(state.config.port.toString()) }
    var secret by rememberSaveable { mutableStateOf("") }
    val ok = state.status == null

    Scaffold(topBar = { HearthTopBar("手机上的 DeepSeek Harness", onBack = onBack) }, snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Column(
            Modifier.padding(padding).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Spacing.page, vertical = Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            HearthCard(color = if (ok) HearthTheme.semantic.safeContainer.copy(alpha = 0.6f) else MaterialTheme.colorScheme.surfaceContainerLow) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Icon(
                        if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                        null,
                        tint = if (ok) HearthTheme.semantic.safe else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(if (ok) "正在运行，可以在对话里选择“手机上的 DeepSeek Harness”" else state.status.orEmpty(), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    HearthButton("检查", viewModel::check, style = ButtonStyle.Text)
                }
            }

            SectionHeader("1. 安装 Termux 与 DeepSeek Harness", modifier = Modifier.padding(top = Spacing.sm))
            Text(
                "DeepSeek Harness 需要 Node.js 22 以上，在 Termux（手机上的 Linux 环境）里运行。从 F-Droid 安装 Termux 后，在 Termux 中执行：",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            CommandBox(INSTALL_COMMAND, context)
            HearthButton("打开 F-Droid 下载 Termux", {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://f-droid.org/packages/com.termux/")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }, style = ButtonStyle.Outlined)

            SectionHeader("2. 连接家里的 Hearth", modifier = Modifier.padding(top = Spacing.sm))
            Text(
                "生成一条配置命令，里面带着家里的地址和一个专用令牌（只能用你授权给手机智能体的工具）。把命令中的 DeepSeek Key 换成你自己的，再在 Termux 中执行。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val cmd = state.setupCommand
            if (cmd == null) {
                HearthButton("生成配置命令", { viewModel.generateCommand(session.serverUrl) })
            } else {
                CommandBox(cmd, context)
            }

            SectionHeader("3. 启动并配对", modifier = Modifier.padding(top = Spacing.sm))
            CommandBox("hearth-phone-dsh", context)
            Text(
                "启动后会显示“配对密钥”，粘贴到下面。为了让它在后台持续运行，请在 Termux 通知栏点“Acquire wakelock”。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("端口") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(secret, { secret = it.trim() }, label = { Text(if (state.config.paired) "配对密钥（已配对，重新粘贴可更换）" else "配对密钥") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                HearthButton("配对", { viewModel.pair(port.toIntOrNull() ?: 8765, secret.also { secret = "" }) }, enabled = secret.isNotBlank())
                if (state.config.paired) HearthButton("解除配对", { viewModel.unpair() }, style = ButtonStyle.Text)
            }
        }
    }
}

@Composable
internal fun CommandBox(text: String, context: Context) {
    Surface(shape = HearthShape.Chip, color = MaterialTheme.colorScheme.surfaceContainerHighest, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            Text(text, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), modifier = Modifier.weight(1f))
            HearthButton("复制", {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("command", text))
            }, style = ButtonStyle.Text, icon = Icons.Rounded.ContentCopy)
        }
    }
}

/** Termux 中的安装命令：Node.js + DeepSeek Harness（npm 发布版）+ Hearth 手机桥。 */
private const val INSTALL_COMMAND =
    "pkg install -y nodejs-lts && npm i -g @deepseek-ai/dsh@next @hearth/phone-dsh"
