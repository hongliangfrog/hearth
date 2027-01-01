package com.hearth.feature.memory

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.WorkspacePremium
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hearth.core.designsystem.component.EmptyState
import com.hearth.core.designsystem.component.ErrorState
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.IconTile
import com.hearth.core.designsystem.component.LocalWindowClass
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.GlassShape
import com.hearth.core.designsystem.theme.GlassTheme
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.designsystem.theme.Tone
import com.hearth.core.model.Fact
import com.hearth.core.model.FactDomain
import com.hearth.core.ui.LocalSessionUi

/*
 * "我的"台账页 UI（E3-15 / EVOLUTION_DESIGN §4.4）：
 * 概览六域文件夹（名称、条数、完整度圆环、最近要到期的一条）→ 域列表 → 详情
 * （关键字段 → 到期时间线 → 出处 → 关联事务 → 纠正）。纯逻辑在 LedgerPure.kt。
 */

/** 域 → 线条图标（Outlined，和卡通头像的线描一个路子）。 */
internal fun domainIcon(domain: String): ImageVector = when (domain) {
    "money" -> Icons.Outlined.AccountBalanceWallet
    "schedule" -> Icons.Outlined.DateRange
    "assets" -> Icons.Outlined.WorkspacePremium
    "health" -> Icons.Outlined.FavoriteBorder
    "people" -> Icons.Outlined.Groups
    "home" -> Icons.Outlined.Home
    else -> Icons.Outlined.DateRange
}

internal fun domainTone(domain: String): Tone = when (domain) {
    "money" -> Tone.Green
    "schedule" -> Tone.Blue
    "assets" -> Tone.Orange
    "health" -> Tone.Red
    "people" -> Tone.Purple
    "home" -> Tone.Teal
    else -> Tone.Gray
}

/** 概览里的账本区：标题行 + 六域文件夹网格（跟记忆文件夹同款布局）。 */
@Composable
internal fun LedgerFoldersSection(domains: List<FactDomain>, onFolder: (String) -> Unit) {
    val g = HearthTheme.glass
    val cols = LocalWindowClass.current.gridColumns
    val ordered = remember(domains) { sortDomains(domains).filter { it.total > 0 || it.domain in LEDGER_ORDER } }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Column(Modifier.padding(start = Spacing.xxs)) {
            Text("我的账本", style = MaterialTheme.typography.titleMedium, color = g.ink)
            Text(
                "钱、证件、健康、承诺都在账上，点一个看明细",
                style = MaterialTheme.typography.bodySmall, color = g.inkSoft,
            )
        }
        ordered.chunked(cols).forEach { row ->
            // 一排的格子一样高（「钱」多一行流水摘要时，旁边那格不再矮一截）
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                row.forEach { d ->
                    LedgerFolderCell(d, Modifier.weight(1f).fillMaxHeight()) { onFolder(d.domain) }
                }
                repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/**
 * 域文件夹卡：左边图标方块（外面一圈是完整度）+ 名称和条数，下面最多两行摘要，摘要占满格宽。
 * 真机 20261101：以前摘要只给一行（「近 30 天支出 300 元 · 1 …」被截断）；试过图标在上、字在下，
 * 三排格子占满一整屏，「我对你的了解」被挤到下一屏，又改回左右排。卡内边距比普通卡小一档。
 */
@Composable
private fun LedgerFolderCell(d: FactDomain, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val g = HearthTheme.glass
    val toneName = domainTone(d.domain)
    val tone = GlassTheme.tone(toneName)
    Surface(
        onClick = onClick,
        shape = GlassShape.Tile,
        color = g.card,
        border = androidx.compose.foundation.BorderStroke(1.dp, g.cardStroke),
        modifier = modifier,
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(
                        progress = { ratioOf(d.ratio) },
                        modifier = Modifier.size(42.dp),
                        color = tone.content,
                        strokeWidth = 2.5.dp,
                        trackColor = g.cardStroke,
                    )
                    IconTile(domainIcon(d.domain), toneName, size = 32.dp)
                }
                Column(Modifier.weight(1f)) {
                    Text(domainTitle(d.domain), style = MaterialTheme.typography.titleSmall.copy(fontSize = 16.sp), color = g.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        when {
                            // 「完整 100%」看不出指什么（6 条也是 100%），只写条数
                            d.total > 0 -> "${d.total} 条"
                            d.summary != null -> "还没有档案"
                            else -> "还没有条目"
                        },
                        style = MaterialTheme.typography.bodySmall, color = g.inkSoft, maxLines = 1,
                    )
                }
            }
            // 「钱」域的流水摘要：记过账就看得到，点进去是支出概况
            d.summary?.let {
                Text(
                    it, style = MaterialTheme.typography.bodySmall, color = tone.content,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = Spacing.xs),
                )
            }
            d.next?.let { n ->
                Text(
                    "最近到期：${n.title} ${isoDay(n.dueAt)}",
                    style = MaterialTheme.typography.bodySmall, color = g.accent,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = Spacing.xs),
                )
            }
        }
    }
}

/** 域列表：某域全部事实，按到期靠前排；点行进详情。 */
@Composable
internal fun LedgerListView(
    domain: String,
    facts: List<Fact>,
    loading: Boolean,
    error: String?,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onOpenFact: (Fact) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        PullToRefreshBox(refreshing, onRefresh, Modifier.fillMaxSize()) {
            when {
                loading && facts.isEmpty() -> SkeletonList()
                error != null && facts.isEmpty() -> ErrorState(error, onRefresh)
                facts.isEmpty() -> EmptyState(
                    icon = domainIcon(domain),
                    title = domainTitle(domain) + "还没有条目",
                    body = "拍张照片、转发一条短信，或者说“帮我记一下”，管家会把它记进账本",
                )
                else -> LazyColumn(
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        start = Spacing.page, end = Spacing.page, top = Spacing.xs, bottom = 200.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm),
                ) {
                    items(facts, key = { it.id }) { f ->
                        FactRow(f, Modifier.animateItem()) { onOpenFact(f) }
                    }
                }
            }
        }
    }
}

/** 列表行：标题 + 种类 +（金额 / 到期 / 待确认）。 */
@Composable
private fun FactRow(f: Fact, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val g = HearthTheme.glass
    HearthCard(modifier = modifier, onClick = onClick) {
        Text(f.title, style = MaterialTheme.typography.titleMedium, color = g.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Tag(kindLabel(f.kind))
            f.amountCents?.let { Tag(moneyText(it)) }
            dueLabel(f.dueAt)?.let { Tag(it, content = if (it.startsWith("已过期")) MaterialTheme.colorScheme.error else g.inkSoft) }
            if (f.needsConfirm) Tag("待确认", content = g.accent)
        }
    }
}

/** 详情页：关键字段 → 到期时间线 → 出处 → 关联事务 → 纠正。 */
@Composable
internal fun LedgerDetailView(
    fact: Fact,
    loading: Boolean,
    onConfirmOk: () -> Unit,
    onCorrect: (title: String, dueDate: String) -> Unit,
) {
    val g = HearthTheme.glass
    val session = LocalSessionUi.current
    val time = session.time
    var correcting by remember { mutableStateOf(false) }
    if (loading && fact.title.isBlank()) {
        SkeletonList()
        return
    }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.page)
            .padding(bottom = 200.dp),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        // 标题与种类
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
            Text(fact.title, style = MaterialTheme.typography.headlineSmall, color = g.ink)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Tag(kindLabel(fact.kind))
                if (fact.needsConfirm) Tag("待确认", content = g.accent)
                if (fact.verifiedAt != null) Tag("已核对")
                if (fact.status == "archived") Tag("已归档")
            }
        }

        // 关键字段
        val rows = remember(fact) {
            buildList {
                addAll(attrsRows(fact))
                fact.amountCents?.let { add(AttrRow("金额", moneyText(it))) }
            }
        }
        if (rows.isNotEmpty()) {
            HearthCard {
                Text("关键字段", style = MaterialTheme.typography.titleSmall, color = g.ink)
                rows.forEach { r ->
                    Row(Modifier.fillMaxWidth().padding(top = Spacing.xs), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        Text(r.label, style = MaterialTheme.typography.bodyMedium, color = g.inkSoft, modifier = Modifier.weight(0.35f))
                        Text(r.value, style = MaterialTheme.typography.bodyMedium, color = g.ink, modifier = Modifier.weight(0.65f))
                    }
                }
            }
        }

        // 到期时间线
        HearthCard {
            Text("到期", style = MaterialTheme.typography.titleSmall, color = g.ink)
            dueRows(fact).forEach { r ->
                Text("${r.label}：${r.value}", style = MaterialTheme.typography.bodyMedium, color = g.ink, modifier = Modifier.padding(top = Spacing.xs))
            }
            Text("记录于 ${time.ago(fact.createdAt)}", style = MaterialTheme.typography.bodySmall, color = g.inkSoft, modifier = Modifier.padding(top = Spacing.xxs))
        }

        // 出处
        HearthCard {
            Text("出处", style = MaterialTheme.typography.titleSmall, color = g.ink)
            if (fact.sources.isEmpty()) {
                Text("没有留下出处", style = MaterialTheme.typography.bodyMedium, color = g.inkSoft, modifier = Modifier.padding(top = Spacing.xs))
            } else {
                fact.sources.forEach { src ->
                    Row(Modifier.fillMaxWidth().padding(top = Spacing.xs), horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            listOfNotNull(src.label, src.field).joinToString(" · ").ifBlank { "来源未标注" },
                            style = MaterialTheme.typography.bodyMedium, color = g.ink, modifier = Modifier.weight(1f),
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                        Text(time.ago(src.createdAt), style = MaterialTheme.typography.bodySmall, color = g.inkSoft)
                    }
                }
            }
        }

        // 关联事务
        if (fact.matters.isNotEmpty()) {
            HearthCard {
                Text("关联事务", style = MaterialTheme.typography.titleSmall, color = g.ink)
                fact.matters.forEach { m ->
                    Row(Modifier.fillMaxWidth().padding(top = Spacing.xs), horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                        Text(m.title, style = MaterialTheme.typography.bodyMedium, color = g.ink, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(if (m.status == "done") "已完成" else "进行中", style = MaterialTheme.typography.labelMedium, color = g.inkSoft)
                    }
                }
            }
        }

        // 纠正
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            TextButton(onClick = onConfirmOk, enabled = fact.verifiedAt == null) { Text("核对无误", color = g.accent) }
            TextButton(onClick = { correcting = true }) { Text("纠正", color = g.accent) }
        }
    }

    if (correcting) {
        FactCorrectDialog(
            initialTitle = fact.title,
            initialDueDay = fact.dueAt?.let { isoDay(it) }.orEmpty(),
            onDismiss = { correcting = false },
            onSave = { title, due ->
                onCorrect(title, due)
                correcting = false
            },
        )
    }
}

/** 纠正对话框：标题 + 到期日（YYYY-MM-DD，留空不改）；不合式的日期就地提示。 */
@Composable
private fun FactCorrectDialog(
    initialTitle: String,
    initialDueDay: String,
    onDismiss: () -> Unit,
    onSave: (title: String, dueDate: String) -> Unit,
) {
    var title by remember { mutableStateOf(initialTitle) }
    var due by remember { mutableStateOf(initialDueDay) }
    val dueValid = due.isBlank() || dateInputToIso(due) != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("纠正这条账") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                OutlinedTextField(value = title, onValueChange = { title = it.take(120) }, label = { Text("标题") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    value = due,
                    onValueChange = { due = it.take(10) },
                    label = { Text("到期日（YYYY-MM-DD，留空不改）") },
                    singleLine = true,
                    isError = !dueValid,
                    supportingText = if (!dueValid) {
                        { Text("日期格式不对，例如 2027-05-01") }
                    } else null,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(title.trim(), due.trim()) }, enabled = title.isNotBlank() && dueValid) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
