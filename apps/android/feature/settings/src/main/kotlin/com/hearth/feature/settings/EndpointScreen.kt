package com.hearth.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.hearth.core.data.endpoint.EndpointKind
import com.hearth.core.data.endpoint.RunLocation
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.ui.EndpointHint
import com.hearth.core.ui.EndpointView
import kotlinx.serialization.Serializable

/**
 * 「在哪里办」设置页（docs/R05_PLAN.md W11.1，任务 17.3）。
 *
 * 只有两项主人能改的：运行位置（三选一）、云端处理家庭数据（开关）。
 * 开关第一次打开必须弹同意并写清数据范围，同意时间显示在下面（可追溯）。
 * 判不出来的时候这一页也不猜：家里/本机能不能去，直接用 EndpointSwitch 的探测结论。
 */

@Serializable
data object EndpointDestination

private val RUN_OPTIONS = listOf(
    RunLocation.Auto to "自动",
    RunLocation.Home to "仅家里",
    RunLocation.Local to "仅手机",
)

fun NavGraphBuilder.endpointScreen(onBack: () -> Unit, onOpenTermux: () -> Unit = {}) {
    composable<EndpointDestination> { EndpointRoute(onBack, onOpenTermux) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EndpointRoute(
    onBack: () -> Unit,
    onOpenTermux: () -> Unit = {},
    viewModel: EndpointViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsStateWithLifecycle()
    var askConsent by remember { mutableStateOf(false) }

    Scaffold(topBar = { HearthTopBar("在哪里办", onBack = onBack) }) { padding ->
        if (state.loading) {
            SkeletonList(Modifier.padding(padding))
            return@Scaffold
        }
        LazyColumn(
            Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(bottom = Spacing.xxl),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            item { SectionHeader("现在是谁在处理", modifier = Modifier.padding(top = Spacing.lg)) }
            item {
                Group {
                    EndpointRow(EndpointKind.Home, state.homeUrl.ifBlank { "还没配对" }, status.homeReachable)
                    Divider()
                    EndpointRow(EndpointKind.Local, "手机上的 Hearth（127.0.0.1:8700）", status.localReachable)
                }
            }
            // 被挡时 EndpointHint 自己就会写原因；再来一条「这一轮没能发出去：<同一句>」是重复，也没有左边距（贴着屏幕边）
            if (status.blockedReason == null) item { EndpointHint(status.view(), Modifier.padding(horizontal = Spacing.page)) }
            status.blockedReason?.let { reason -> item { Hint("这一轮没能发出去：$reason") } }

            item { SectionHeader("运行位置", modifier = Modifier.padding(top = Spacing.lg)) }
            item {
                Group {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(Spacing.md)) {
                        RUN_OPTIONS.forEachIndexed { i, (value, label) ->
                            SegmentedButton(
                                selected = state.pref == value,
                                onClick = { viewModel.setPref(value) },
                                shape = SegmentedButtonDefaults.itemShape(i, RUN_OPTIONS.size),
                                label = { Text(label, maxLines = 1) },
                            )
                        }
                    }
                }
            }
            item {
                Hint(
                    when (state.pref) {
                        RunLocation.Auto -> "优先家里的 Hearth；家里连不上才用手机上的。两边都不行会如实告诉你，不会换个端点偷偷发。"
                        RunLocation.Home -> "只交给家里的 Hearth。家里连不上时问题不会发出去，也不会改用手机上的模型。"
                        RunLocation.Local -> "只交给手机上的 Hearth。它的模型在云端，所以涉及家里数据的事还需要下面的同意。"
                    },
                )
            }

            item { SectionHeader("云端处理家庭数据", modifier = Modifier.padding(top = Spacing.lg)) }
            item {
                Group {
                    SwitchRow(
                        icon = Icons.Rounded.Cloud,
                        title = "允许云端模型处理家庭数据",
                        body = if (state.cloudConsent) "已同意" + (state.cloudConsentAt?.let { "（$it）" } ?: "") else "关掉时，涉及记忆、账目、家人情况的问题只交给不出网的端点",
                        checked = state.cloudConsent,
                        onChange = { on ->
                            // 第一次打开必须先看过数据范围说明才生效；关掉不需要理由，随时可以
                            if (!on) viewModel.setCloudConsent(false)
                            else if (state.cloudConsentAt == null) askConsent = true
                            else viewModel.setCloudConsent(true)
                        },
                    )
                    if (state.cloudConsent) {
                        Divider()
                        NavRow(Icons.Rounded.AutoAwesome, "什么算家庭数据", "记忆、提醒、事务、账目、家人的情况；纯闲聊不算", onClick = { askConsent = true })
                    }
                }
            }
            if (state.homeSendsToCloud) item { Hint("家里这台 Hearth 配的模型会出网，所以「只在家里办」也算走云端。") }

            item { SectionHeader("手机上的 Hearth", modifier = Modifier.padding(top = Spacing.lg)) }
            item {
                Group {
                    NavRow(Icons.Rounded.Memory, "安装与运行（Termux）", "在手机上跑完整智能体，断网也能用；配好之后这里会显示在不在运行", onClick = onOpenTermux)
                    Divider()
                    NavRow(Icons.Rounded.Refresh, "重新探测一次", "换了网络或刚起用手机上的服务时点这一下", onClick = viewModel::load)
                }
            }
        }
    }

    if (askConsent) {
        ConsentDialog(
            onAgree = {
                askConsent = false
                viewModel.setCloudConsent(true)
            },
            onDismiss = { askConsent = false },
            reviewOnly = state.cloudConsent,
        )
    }
}

/** 一个端点的一行：名字、地址、能不能去。可达性不是主人能设的，所以这行不可点。 */
@Composable
private fun EndpointRow(kind: EndpointKind, detail: String, reachable: Boolean) {
    SwitchRow(
        icon = if (kind == EndpointKind.Home) Icons.Rounded.Home else Icons.Rounded.Memory,
        title = if (kind == EndpointKind.Home) "家里的 Hearth" else "手机上的 Hearth",
        body = "$detail · ${if (reachable) "连得上" else "连不上"}",
        checked = reachable,
        enabled = false,
        onChange = {},
    )
}

/**
 * 首次开启的同意框：把数据范围说清楚（需求 17.3）。
 * 措辞与 EndpointRouter 的实际行为一一对应，不写做不到的承诺。
 */
@Composable
private fun ConsentDialog(onAgree: () -> Unit, onDismiss: () -> Unit, reviewOnly: Boolean) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (reviewOnly) "什么算家庭数据？" else "同意云端模型处理家庭数据？") },
        text = {
            Column {
                Text("家庭数据包括：你的记忆、提醒与事务、账目、家人的情况。")
                Text("同意后：这些问题可能交给会出网的模型处理 —— 手机上的 Hearth，或者家里配了云端模型的那一台。")
                Text("不同意时：这些问题只交给不出网的端点处理；一个都没有，管家就不发这个问题，并告诉你为什么。")
                Text("随时可以关掉。同意与关掉的时间都会记在这台手机上，用于追溯。")
            }
        },
        confirmButton = { if (!reviewOnly) TextButton(onClick = onAgree) { Text("同意并打开") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (reviewOnly) "知道了" else "先不") } },
    )
}

/** EndpointStatus → 顶栏那套展示模型（core:ui 不依赖 core:data，转换放在这里）。 */
private fun com.hearth.core.data.endpoint.EndpointStatus.view(): EndpointView = EndpointView(
    kind = kind?.name?.lowercase() ?: "",
    blockedReason = blockedReason,
    sendsToCloud = kind == EndpointKind.Local,
)
