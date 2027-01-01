package com.hearth.feature.butler

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.ButlerRepository
import com.hearth.core.designsystem.component.EmptyState
import com.hearth.core.designsystem.component.ErrorState
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.CategoryAmount
import com.hearth.core.model.FinanceSummary
import com.hearth.core.model.Txn
import com.hearth.core.ui.LocalSessionUi
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class FinanceUiState(
    val loading: Boolean = true,
    val days: Int = 30,
    val summary: FinanceSummary? = null,
    val error: String? = null,
    val importing: Boolean = false,
    /** 导入结果的一句话，显示后清除 */
    val message: String? = null,
    /** 本月预算执行（docs/BENCHMARK_MUSE.md M4） */
    val budgets: List<com.hearth.core.model.BudgetStatusItem> = emptyList(),
)

@HiltViewModel
class FinanceViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    private val butler: ButlerRepository,
    private val steward: com.hearth.core.data.repository.StewardRepository,
) : ViewModel() {

    private fun loadBudgets() {
        viewModelScope.launch { steward.budgets().onSuccess { b -> _state.update { it.copy(budgets = b) } } }
    }

    /** 导入用户选择的账单文件：支付宝导出常为 GBK，微信和银行多为 UTF-8。 */
    fun import(uri: android.net.Uri) {
        _state.update { it.copy(importing = true) }
        viewModelScope.launch {
            val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                }.getOrNull()?.let(::decodeStatement)
            }
            if (text == null) {
                _state.update { it.copy(importing = false, message = "读取文件失败") }
                return@launch
            }
            butler.importStatement(text)
                .onSuccess { r ->
                    val msg = if (r.added == 0 && r.duplicate > 0) "这份账单已经导入过了"
                    else "导入 ${r.added} 笔" + (if (r.duplicate > 0) "，${r.duplicate} 笔已有" else "") +
                        (if (r.matched > 0) "，${r.matched} 笔与短信记账合并" else "")
                    _state.update { it.copy(importing = false, message = msg) }
                    load()
                }
                .onFailure { e -> _state.update { it.copy(importing = false, message = e.message ?: "导入失败") } }
        }
    }

    fun messageShown() = _state.update { it.copy(message = null) }
    private val _state = MutableStateFlow(FinanceUiState())
    val state: StateFlow<FinanceUiState> = _state.asStateFlow()

    init {
        load(30)
    }

    fun load(days: Int = _state.value.days) {
        _state.update { it.copy(days = days, error = null, loading = it.summary == null) }
        loadBudgets()
        viewModelScope.launch {
            butler.finance(days)
                .onSuccess { s -> _state.update { it.copy(loading = false, summary = s) } }
                .onFailure { e -> _state.update { it.copy(loading = false, error = e.message) } }
        }
    }
}

/**
 * 支出概况：由银行短信 / 通知自动记账（docs/BUTLER_VISION.md 目标 money.tracking）。
 * 只展示，不做评判；异常与建议由管家在简报中给出。
 */
@Composable
fun FinanceRoute(onBack: () -> Unit, viewModel: FinanceViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val error = state.error
    val summary = state.summary
    val snackbar = remember { androidx.compose.material3.SnackbarHostState() }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            viewModel.messageShown()
        }
    }
    // 系统文件选择器：不需要存储权限
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let(viewModel::import) }
    Scaffold(
        topBar = {
            HearthTopBar(
                "支出",
                onBack = onBack,
                actions = {
                    androidx.compose.material3.TextButton(
                        onClick = { picker.launch(arrayOf("text/*", "text/csv", "application/vnd.ms-excel", "application/octet-stream")) },
                        enabled = !state.importing,
                    ) { Text(if (state.importing) "导入中…" else "导入账单") }
                },
            )
        },
        snackbarHost = { androidx.compose.material3.SnackbarHost(snackbar) },
    ) { padding ->
        when {
            state.loading -> SkeletonList(Modifier.padding(padding))
            error != null && summary == null -> ErrorState(error, { viewModel.load() }, Modifier.padding(padding))
            summary != null -> FinanceContent(summary, state.days, onDays = viewModel::load, budgets = state.budgets, modifier = Modifier.padding(padding))
        }
    }
}

@Composable
private fun FinanceContent(
    s: FinanceSummary,
    days: Int,
    onDays: (Int) -> Unit,
    modifier: Modifier,
    budgets: List<com.hearth.core.model.BudgetStatusItem> = emptyList(),
) {
    LazyColumn(
        modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        item {
            Row(Modifier.padding(horizontal = Spacing.page, vertical = Spacing.xs), horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                listOf(7 to "近 7 天", 30 to "近 30 天", 90 to "近 3 个月").forEach { (d, label) ->
                    FilterChip(selected = d == days, onClick = { onDays(d) }, label = { Text(label) })
                }
            }
        }
        item {
            HearthCard(modifier = Modifier.padding(horizontal = Spacing.page)) {
                Row {
                    Column(Modifier.weight(1f)) {
                        Text("支出", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(money(s.totalOut), style = MaterialTheme.typography.headlineMedium)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("收入", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(money(s.totalIn), style = MaterialTheme.typography.titleLarge, color = HearthTheme.semantic.safe)
                    }
                }
            }
        }
        if (budgets.isNotEmpty()) {
            item { SectionHeader("本月预算", modifier = Modifier.padding(top = Spacing.md)) }
            item {
                HearthCard(modifier = Modifier.padding(horizontal = Spacing.page)) {
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        budgets.forEach { BudgetRow(it) }
                    }
                }
            }
        } else {
            item {
                Text(
                    "可以对管家说“外卖每月控制在 800”，它会帮你盯着。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.page, vertical = Spacing.xs),
                )
            }
        }
        if (s.byCategory.isEmpty() && s.recent.isEmpty()) {
            item {
                EmptyState(
                    icon = Icons.AutoMirrored.Rounded.ReceiptLong,
                    title = "还没有记账数据",
                    body = "开启短信或银行 App 通知后，消费会自动记下来；也可以点右上角导入支付宝、微信导出的账单（CSV）",
                )
            }
            return@LazyColumn
        }
        if (s.byCategory.isNotEmpty()) {
            item { SectionHeader("按类别", modifier = Modifier.padding(top = Spacing.md)) }
            item {
                HearthCard(modifier = Modifier.padding(horizontal = Spacing.page)) {
                    val max = s.byCategory.maxOf { it.amount }.coerceAtLeast(0.01)
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        s.byCategory.forEach { CategoryBar(it, (it.amount / max).toFloat(), s.totalOut) }
                    }
                }
            }
        }
        if (s.recent.isNotEmpty()) {
            item { SectionHeader("最近", count = s.recent.size, modifier = Modifier.padding(top = Spacing.md)) }
            items(s.recent, key = { it.id }) { TxnRow(it, Modifier.padding(horizontal = Spacing.page)) }
        }
    }
}

@Composable
private fun CategoryBar(c: CategoryAmount, fraction: Float, total: Double) {
    var started by remember { mutableStateOf(false) }
    val animated by animateFloatAsState(if (started) fraction else 0f, tween(600), label = "bar")
    LaunchedEffect(Unit) { started = true }
    val pct = if (total > 0) (c.amount / total * 100).toInt() else 0
    Column(Modifier.clearAndSetSemantics { contentDescription = "${c.category} ${money(c.amount)}，占 $pct%，${c.count} 笔" }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(c.category, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(money(c.amount), style = MaterialTheme.typography.bodyMedium)
            Text("  $pct%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box(Modifier.fillMaxWidth().height(8.dp).padding(top = 4.dp)) {
            Surface(Modifier.fillMaxSize(), shape = RoundedCornerShape(4.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest) {}
            Surface(Modifier.fillMaxHeight().fillMaxWidth(animated), shape = RoundedCornerShape(4.dp), color = MaterialTheme.colorScheme.primary) {}
        }
    }
}

@Composable
private fun TxnRow(t: Txn, modifier: Modifier = Modifier) {
    val time = LocalSessionUi.current.time
    val out = t.direction == "out"
    HearthCard(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(t.merchant ?: t.category, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(t.category.takeIf { t.merchant != null }, t.cardTail?.let { "尾号 $it" }, time.dueLabel(t.occurredAt)).joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                (if (out) "−" else "+") + money(t.amount),
                style = MaterialTheme.typography.titleMedium,
                color = if (out) MaterialTheme.colorScheme.onSurface else HearthTheme.semantic.safe,
            )
        }
    }
}

/**
 * 账单文件解码：有 UTF-8 BOM 或能按 UTF-8 无损解码的按 UTF-8，否则按 GBK（支付宝导出的 CSV）。
 */
internal fun decodeStatement(bytes: ByteArray): String {
    if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
        return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
    }
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
    return runCatching { decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
        .getOrElse { String(bytes, charset("GBK")) }
}

/** 一项预算：类别、已用 / 预算、进度条（超出变红、会超变黄）。 */
@Composable
private fun BudgetRow(b: com.hearth.core.model.BudgetStatusItem) {
    val label = if (b.category == "*") "总预算" else b.category
    val color = when (b.state) {
        "over" -> MaterialTheme.colorScheme.error
        "warning" -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text("${money(b.spent)} / ${money(b.monthlyAmount)}", style = MaterialTheme.typography.labelLarge, color = color)
        }
        androidx.compose.material3.LinearProgressIndicator(
            progress = { (b.spent / b.monthlyAmount).toFloat().coerceIn(0f, 1f) },
            color = color,
            modifier = Modifier.fillMaxWidth().height(6.dp),
        )
        when (b.state) {
            "over" -> Text("已超出 ${money(b.spent - b.monthlyAmount)}", style = MaterialTheme.typography.labelMedium, color = color)
            "warning" -> Text("照这个速度，月底约 ${money(b.forecast)}", style = MaterialTheme.typography.labelMedium, color = color)
        }
    }
}
