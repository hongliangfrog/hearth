package com.hearth.feature.butler

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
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
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hearth.core.data.termux.InstallCommand
import com.hearth.core.data.termux.TermuxSource
import com.hearth.core.data.termux.TermuxState
import com.hearth.core.designsystem.component.ButtonStyle
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.NumberedStepRow
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.StatusChip
import com.hearth.core.designsystem.theme.HearthShape
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.designsystem.theme.Tone

/**
 * 手机上的 Hearth（Termux 里的 Phone_Core）这一页（docs/R05_PLAN.md W11.2，任务 15.4、15.5）。
 *
 * 从上到下就是主人做事的顺序：现在什么状况 → Termux 是哪来的 → 怎么装 → 怎么起 →
 * 起好后粘配对地址 → 怎么让它在后台一直活着。
 * 每一段都只说 App 确实知道的事实：读不到状态就说读不到，不写「应该已经在运行」。
 */

@Composable
fun TermuxRoute(onBack: () -> Unit, viewModel: TermuxViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val checking by viewModel.checking.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    var link by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(viewModel) { viewModel.messageFlow.collect { snackbar.showSnackbar(it) } }

    val running = state.core?.running == true
    Scaffold(topBar = { HearthTopBar("手机上的 Hearth", onBack = onBack) }, snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Column(
            Modifier.padding(padding).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Spacing.page, vertical = Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            HearthCard(color = if (running) HearthTheme.semantic.safeContainer.copy(alpha = 0.6f) else MaterialTheme.colorScheme.surfaceContainerLow) {
                Row(Modifier.padding(Spacing.card), verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (running) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                        null,
                        tint = if (running) HearthTheme.semantic.safe else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.size(Spacing.md))
                    Text(state.headline, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Spacer(Modifier.size(Spacing.sm))
                    HearthButton(if (checking) "检查中" else "检查", viewModel::refresh, style = ButtonStyle.Text, loading = checking)
                }
            }

            SectionHeader("Termux 的情况")
            SourceCard(state)

            // Play 版和没装是两种完全不同的下一步，分开说
            when {
                !state.install.installed -> {
                    Notice("手机上的 Hearth 需要 Termux 提供运行环境，要装的是 F-Droid 版（应用商店那个版本已经停更了，装不上）。原来的数据不会丢。")
                    HearthButton("打开 F-Droid 下载 Termux", {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse("https://f-droid.org/packages/com.termux/"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }, style = ButtonStyle.Outlined)
                }

                state.install.needsFdroid -> Notice(InstallCommand.PLAY_WARNING)

                else -> {
                    SectionHeader("在 Termux 里装手机上的 Hearth")
                    Text(
                        "这一段要你自己复制进 Termux 执行：App 不代跑安装脚本。地址按你的部署改，脚本跑完会打印一段配对地址。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    CommandBox(viewModel.installCommand, context)
                }
            }

            SectionHeader("手机上的服务")
            HearthCard {
                Column(Modifier.padding(Spacing.card)) {
                    val core = state.core
                    Text(core?.summary ?: "读不到手机上的 Hearth 的状态（没启动，或者没在 127.0.0.1:8700 上）", style = MaterialTheme.typography.bodyMedium)
                    core?.takeIf { it.running }?.let { c ->
                        Text(
                            listOfNotNull(
                                "端口 ${c.port}",
                                c.pid?.let { "进程 $it" },
                                c.version.takeIf { it.isNotBlank() }?.let { "版本 $it" },
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (state.install.installed && !state.install.needsFdroid) {
                        Spacer(Modifier.size(Spacing.md))
                        CommandBox(viewModel.startCommand, context)
                        Spacer(Modifier.size(Spacing.sm))
                        HearthButton("让 Termux 启动它", viewModel::startCore, style = ButtonStyle.Outlined)
                        state.lastCommand?.let {
                            Text("上一条发给 Termux 的命令：$it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(
                            "命令只是交给 Termux 去做，跑没跑成看上面的状态；Termux 需要先允许外部程序发命令（allow-external-apps）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            SectionHeader("粘回配对地址")
            Text(
                "手机上的 Hearth 起来后会打印一段 hearth://pair?… 的地址。粘在这里，App 会把它存成「本机」端点（令牌只存在这台手机的加密区里）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(link, { link = it.trim() }, label = { Text("hearth://pair?host=127.0.0.1&port=8700&token=…") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            HearthButton("保存并配对", { viewModel.pair(link); link = "" }, enabled = link.isNotBlank())

            SectionHeader("让它在后台一直活着")
            viewModel.keepAliveSteps.forEachIndexed { i, step ->
                NumberedStepRow(number = i + 1, title = step.split("：").first().ifBlank { step }, detail = step.substringAfter("：", "").takeIf { it.isNotBlank() }, done = false, tone = Tone.Teal)
            }
            Text(
                "这些步骤要在系统设置和 Termux 里自己点，App 不能代做。这一页的判断和命令都未在真机验证过，第一次用请照着步骤核一遍。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = Spacing.xs),
            )
        }
    }
}

/** Termux 装没装、从哪装的、什么版本 —— 能读到多少说多少。 */
@Composable
private fun SourceCard(state: TermuxState) {
    HearthCard {
        Column(Modifier.padding(Spacing.card)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Termux", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                StatusChip(
                    when {
                        !state.install.installed -> "没装"
                        state.install.needsFdroid -> "应用商店版"
                        state.install.source == TermuxSource.Fdroid -> "F-Droid 版"
                        else -> "来源不确定"
                    },
                    when {
                        !state.install.installed -> Tone.Gray
                        state.install.needsFdroid -> Tone.Red
                        state.install.source == TermuxSource.Fdroid -> Tone.Green
                        else -> Tone.Orange
                    },
                )
            }
            state.install.versionName?.let { Text("版本 $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (state.install.installed && !state.install.certain) {
                Text(
                    "读不出是谁装的这一个（侧载或系统预装）。确认是不是 F-Droid 版：在 F-Droid 里能看到「已安装」就是。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun Notice(text: String) {
    Surface(
        shape = HearthShape.Card,
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.padding(Spacing.card))
    }
}
