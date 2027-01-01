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
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.hearth.core.data.endpoint.EndpointKind
import com.hearth.core.data.endpoint.EndpointStatus
import com.hearth.core.data.endpoint.RunLocation
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.component.StatusChip
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.network.DiagnosticsEngine
import com.hearth.core.network.DiagnosticsModel
import com.hearth.core.network.DiagnosticsReplication
import com.hearth.core.network.DiagnosticsResponse
import com.hearth.core.network.PerfVerdictDto
import com.hearth.core.network.TraceLineDto
import com.hearth.core.ui.engineLabel
import kotlinx.serialization.Serializable

/**
 * 诊断页（docs/R05_PLAN.md W11.4，需求 20.2、20.3）。
 *
 * 八块内容按主人最关心的顺序排：现在谁在处理 → 智能体与 DSH → 模型 → 提醒镜像
 * → 复制 → 性能 → 费用 → 最近 20 轮。每块都只说事实，不做判断；
 * 出问题的行用警示色加一句中文原因，不靠颜色单独表达（状态有文字）。
 */

@Serializable
data object DiagnosticsDestination

fun NavGraphBuilder.diagnosticsScreen(onBack: () -> Unit) {
    composable<DiagnosticsDestination> { DiagnosticsRoute(onBack) }
}

@Composable
fun DiagnosticsRoute(onBack: () -> Unit, viewModel: DiagnosticsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val endpoint by viewModel.endpoint.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.note) {
        state.note?.let { snackbar.showSnackbar(it); viewModel.consumeNote() }
    }
    Scaffold(
        topBar = {
            HearthTopBar("诊断", onBack = onBack, actions = {
                IconButton(onClick = viewModel::load) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "刷新", tint = HearthTheme.glass.ink)
                }
            })
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        if (state.loading && state.data == null) {
            SkeletonList(Modifier.padding(padding))
            return@Scaffold
        }
        val data = state.data
        LazyColumn(
            Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(horizontal = Spacing.page, vertical = Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            state.error?.let { err -> item { Problem(err) } }
            item { EndpointSection(endpoint) }
            if (data != null) {
                item { SectionHeader("引擎与 DSH", modifier = Modifier.padding(top = Spacing.lg)) }
                items(data.engines, key = { "e-${it.id}" }) { item -> EngineRow(item) }
                item { SectionHeader("模型来源", modifier = Modifier.padding(top = Spacing.lg)) }
                if (data.models.isEmpty()) item { Muted("这台 Hearth 没有配置模型来源") }
                items(data.models, key = { "m-${it.id}" }) { item -> ModelRow(item) }
                item { SectionHeader("提醒镜像与漏发", modifier = Modifier.padding(top = Spacing.lg)) }
                item { ReminderSection(data, state.rescanning, viewModel::rescan) }
                item { SectionHeader("复制状态", modifier = Modifier.padding(top = Spacing.lg)) }
                item { ReplicationRow(data.replication) }
                item { SectionHeader("性能目标", modifier = Modifier.padding(top = Spacing.lg)) }
                if (data.performance.isEmpty()) item { Muted("还没有可用的样本") }
                items(data.performance, key = { "p-${it.metric}" }) { item -> PerfRow(item) }
                item { SectionHeader("本月费用", modifier = Modifier.padding(top = Spacing.lg)) }
                item { CostSection(data) }
                item { SectionHeader("最近 20 轮", count = data.traces.size, modifier = Modifier.padding(top = Spacing.lg)) }
                if (data.traces.isEmpty()) item { Muted("这台 Hearth 还没处理过对话") }
                items(data.traces, key = { "t-${it.id}" }) { line -> TraceRow(line) }
                item { Muted("家里时间 ${clock(data.serverTime)} · 这里不含对话内容", modifier = Modifier.padding(top = Spacing.md)) }
            }
        }
    }
}

// ---------------- 分区 ----------------

/** 「当前处理者（端点）」：主人选的档位 + 实际在用的端点 + 被挡原因（需求 17.2）。 */
@Composable
private fun EndpointSection(status: EndpointStatus) {
    HearthCard {
        Row(Modifier.fillMaxWidth().padding(Spacing.card), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("这一轮由谁处理", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.size(Spacing.xs))
                Text(
                    when (status.kind) {
                        EndpointKind.Home -> "家里的 Hearth"
                        EndpointKind.Local -> "手机上的 Hearth"
                        null -> if (status.blockedReason != null) "没发出去" else "还没连上"
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = when {
                        status.blockedReason != null -> MaterialTheme.colorScheme.error
                        status.kind == EndpointKind.Local -> HearthTheme.semantic.cloud
                        else -> HearthTheme.semantic.safe
                    },
                )
                Spacer(Modifier.size(Spacing.xs))
                Text(
                    "你选的：${status.pref.label()} · 家里${if (status.homeReachable) "连得上" else "连不上"} · 本机${if (status.localReachable) "在运行" else "没运行"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            StatusChip(if (status.kind == null) "未连接" else "已连接", if (status.kind == null) com.hearth.core.designsystem.theme.Tone.Red else com.hearth.core.designsystem.theme.Tone.Green)
        }
        // 被挡时把原因原样摊开，不写成「网络异常」这种没用的话
        status.blockedReason?.let {
            HorizontalDivider(Modifier.padding(horizontal = Spacing.card), color = MaterialTheme.colorScheme.outlineVariant)
            Problem(it, modifier = Modifier.padding(horizontal = Spacing.card, vertical = Spacing.sm))
        }
    }
}

@Composable
private fun EngineRow(e: DiagnosticsEngine) {
    val bad = e.ok == false || e.tripped
    HearthCard {
        Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.card, vertical = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (bad) Icons.Rounded.Warning else Icons.Rounded.CheckCircle,
                null,
                tint = if (bad) MaterialTheme.colorScheme.error else HearthTheme.semantic.safe,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.size(Spacing.md))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(engineLabel(e.id), style = MaterialTheme.typography.bodyLarge)
                    if (e.isDefault) {
                        Spacer(Modifier.size(Spacing.xs))
                        Tag("默认")
                    }
                }
                val detail = when {
                    e.tripped -> "暂时停用${e.fallbackEngineId?.let { "，改由${engineLabel(it)}顶上" } ?: ""}${e.fallbackUntil?.let { "，到 ${clock(it)} 再试" } ?: ""}"
                    e.ok == false -> e.detail ?: "不可用"
                    else -> e.detail ?: "运行正常"
                }
                Text(detail, style = MaterialTheme.typography.bodySmall, color = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                if (e.failures > 0) Text("连续失败 ${e.failures} 次", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                e.lastError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 2) }
            }
        }
    }
}

@Composable
private fun ModelRow(m: DiagnosticsModel) {
    // 区用字符串接：服务端多一种值时界面不能崩，照原样显示
    val cloud = m.effectiveZone == "cloud" || m.zone == "cloud"
    HearthCard {
        Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.card, vertical = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(m.id, style = MaterialTheme.typography.bodyLarge)
                val zoneText = m.effectiveZone.zoneLabel().let { if (it == m.zone.zoneLabel()) it else "${m.zone.zoneLabel()} → $it" }
                Text(
                    "$zoneText · ${if (m.healthy == false) "不可用" else if (m.healthy == true) "可用" else "未检测"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (m.healthy == false) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                m.lastError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 2) }
            }
            Tag(if (cloud) "会出网" else "不出网", container = if (cloud) HearthTheme.semantic.cloudContainer else HearthTheme.semantic.safeContainer, content = if (cloud) HearthTheme.semantic.cloud else HearthTheme.semantic.safe)
        }
    }
}

@Composable
private fun ReminderSection(data: DiagnosticsResponse, rescanning: Boolean, onRescan: () -> Unit) {
    val misses = data.reminders.misses
    val fires = data.reminders.recentFires
    HearthCard {
        Column(Modifier.fillMaxWidth().padding(Spacing.card)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (misses.isEmpty()) "没有漏发的提醒" else "有 ${misses.size} 条提醒该响没响", style = MaterialTheme.typography.bodyLarge, color = if (misses.isEmpty()) HearthTheme.semantic.safe else MaterialTheme.colorScheme.error)
                    Text("本机响过 ${fires.size} 条（最近这些）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                com.hearth.core.designsystem.component.SecondaryPillButton(if (rescanning) "检查中…" else "重新检查", onRescan, enabled = !rescanning)
            }
            misses.take(5).forEach {
                Spacer(Modifier.size(Spacing.sm))
                Text("${clock(it.dueAt)}  ${keyHint(it.key)} · ${clock(it.detectedAt)} 发现", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 1)
            }
            fires.take(5).forEach {
                Spacer(Modifier.size(Spacing.xs))
                Text("${clock(it.dueAt)} 该响 · ${clock(it.firedAt)} 响过（${sourceLabel(it.source)}）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}

@Composable
private fun ReplicationRow(r: DiagnosticsReplication) {
    HearthCard {
        Column(Modifier.fillMaxWidth().padding(Spacing.card)) {
            if (!r.enabled) {
                Text("没有开启双机复制", style = MaterialTheme.typography.bodyLarge)
                Text("只有你主动配了第二台 Hearth 时才会打开，默认不传任何数据", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }
            Text("${r.role.label()} · 节点 ${r.nodeId.take(8)}", style = MaterialTheme.typography.bodyLarge)
            Text(
                listOfNotNull(
                    if (r.peerReachable == true) "对方连得上" else if (r.peerReachable == false) "对方连不上" else "还没试过对方",
                    r.lastSyncAt?.let { "上次同步 ${clock(it)}" },
                    "推 ${r.pushed} · 拉 ${r.pulled}",
                    if (r.conflicts > 0) "冲突 ${r.conflicts} 条" else null,
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            r.lastError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 2) }
        }
    }
}

@Composable
private fun PerfRow(p: PerfVerdictDto) {
    val ok = p.ok
    HearthCard {
        Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.card, vertical = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(p.label.ifBlank { p.metric }, style = MaterialTheme.typography.bodyLarge)
                Text(
                    p.actual?.let { "实测 ${ms(it)}，目标 ${ms(p.target)}" } ?: "目标 ${ms(p.target)}，还没有样本",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            StatusChip(
                when (ok) {
                    true -> "达标"
                    false -> "超出"
                    null -> "样本不足"
                },
                when (ok) {
                    true -> com.hearth.core.designsystem.theme.Tone.Green
                    false -> com.hearth.core.designsystem.theme.Tone.Orange
                    null -> com.hearth.core.designsystem.theme.Tone.Gray
                },
            )
        }
    }
}

@Composable
private fun CostSection(data: DiagnosticsResponse) {
    val c = data.cost
    val over = c.budget > 0 && c.month > c.budget
    HearthCard {
        Column(Modifier.fillMaxWidth().padding(Spacing.card)) {
            Text("${money(c.month)} / 预算 ${money(c.budget)}", style = MaterialTheme.typography.titleMedium, color = if (over) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            Text(if (over) "这个月已经超预算，家里会只走本地模型" else "按月累计，含家里的和手机的调用", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            c.byTier.forEach {
                Spacer(Modifier.size(Spacing.sm))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(it.tier.ifBlank { "未分级" }, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Text("${it.calls} 次 · ${money(it.costCny)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** 一行一轮：时间、引擎 / 模型、耗时、费用、问题标记；点开展开 issues（需求 20.3）。 */
@Composable
private fun TraceRow(trace: TraceLineDto) {
    var open by remember(trace.id) { mutableStateOf(false) }
    HearthCard(onClick = { open = !open }) {
        Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.card, vertical = Spacing.sm)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${clock(trace.at)} · ${engineLabel(trace.engine)}${if (trace.model.isNotBlank()) " · ${trace.model}" else ""}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        listOfNotNull(
                            trace.totalMs?.let { ms(it) },
                            if (trace.calls > 0) "${trace.calls} 次调用" else null,
                            if (trace.costCny > 0) money(trace.costCny) else null,
                            if (trace.doneCount > 0) "做成 ${trace.doneCount}" else null,
                            if (trace.decideCount > 0) "等你决定 ${trace.decideCount}" else null,
                        ).joinToString(" · ").ifBlank { "没有记录" },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                when {
                    trace.issues.isNotEmpty() -> StatusChip("${trace.issues.size} 个问题", com.hearth.core.designsystem.theme.Tone.Orange)
                    trace.failedCalls > 0 -> StatusChip("有失败", com.hearth.core.designsystem.theme.Tone.Red)
                    else -> StatusChip(statusLabel(trace.status), com.hearth.core.designsystem.theme.Tone.Green)
                }
            }
            if (open) {
                HorizontalDivider(Modifier.padding(vertical = Spacing.sm), color = MaterialTheme.colorScheme.outlineVariant)
                if (trace.issues.isEmpty()) Muted("这一轮没有问题标记")
                trace.issues.forEach { line ->
                    Text("· $line", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.size(Spacing.xxs))
                }
                trace.firstTokenMs?.let { Muted("首个字出来用了 ${ms(it)}") }
            }
        }
    }
}

// ---------------- 小部件与文案 ----------------

@Composable
private fun Problem(text: String, modifier: Modifier = Modifier) {
    Surface(
        shape = com.hearth.core.designsystem.theme.HearthShape.Card,
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(Spacing.card), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Warning, null, tint = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(Spacing.md))
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
        }
    }
}

@Composable
private fun Muted(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(horizontal = Spacing.page, vertical = Spacing.xs),
    )
}

private fun RunLocation.label(): String = when (this) {
    RunLocation.Auto -> "自动（先家里再本机）"
    RunLocation.Home -> "只在家里办"
    RunLocation.Local -> "只在手机上办"
}

/** 复制角色：hub 是家里那台，edge 是手机这类边缘节点。 */
private fun String.label(): String = when (this) {
    "hub" -> "家里为主"
    "edge" -> "本机为主"
    "mirror" -> "本机闹钟"
    "backfill" -> "补弹"
    "ok" -> "顺利"
    "fallback" -> "换了处理者"
    "failed" -> "失败"
    "partial" -> "部分完成"
    "blocked" -> "被挡住"
    "cloud" -> "云端"
    "home" -> "家里"
    "device" -> "手机"
    "self_remote" -> "自有服务器"
    else -> if (isBlank()) "未标注" else this
}

private fun String.zoneLabel(): String = if (isBlank()) "未标注" else label()

private fun sourceLabel(source: String): String = source.label()

/**
 * 漏发 / 触发记录的去重键翻成一句人话（键格式与 core/data/mirror/AlarmKeys 一致：
 * rem:<提醒ID>:<UTC 毫秒> / mat:<事务ID>:<阶段>）。ID 对主人没意义，不显示。
 */
private fun keyHint(key: String): String = when {
    key.startsWith("rem:") -> "一条到点的提醒"
    key.startsWith("mat:") -> "一件事的截止提醒（${key.substringAfterLast(':')}）"
    else -> "一条安排"
}

private fun statusLabel(status: String): String = when (status) {
    "done", "ok" -> "顺利"
    "failed" -> "失败"
    "cancelled" -> "已停止"
    "streaming" -> "还在跑"
    else -> status.label()
}

/** ISO 时间 → 「10:24」；解析不出来就原样截一段，绝不显示空白骗人。 */
private fun clock(iso: String): String = runCatching {
    java.time.ZonedDateTime.parse(iso).format(java.time.format.DateTimeFormatter.ofPattern("M月d日 HH:mm", java.util.Locale.CHINA))
}.getOrDefault(if (iso.length <= 16) iso else iso.take(16))

private fun ms(value: Double): String = if (value >= 1000) "${"%.1f".format(java.util.Locale.CHINA, value / 1000)} 秒" else "${value.toInt()} 毫秒"

private fun money(value: Double): String = "¥${"%.2f".format(java.util.Locale.CHINA, value)}"
