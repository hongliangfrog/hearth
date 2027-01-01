package com.hearth.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.hearth.core.designsystem.component.ErrorState
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.InfoChipRow
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.HearthShape
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.designsystem.theme.Tone
import com.hearth.core.network.AutonomyCategoryRow
import kotlinx.serialization.Serializable

/**
 * 放手档位设置页（docs/R05_PLAN.md W11.5，需求 12.1、21）。
 *
 * 一行一类：默认档在最上面，下面每类一档，六档文案一律取服务端的 labels
 * （App 不自己编档位名，免得两边说法不一致）。
 * 页面底部固定一句硬限制说明 —— 任何档位都要主人本人确认，这句话不许被折叠。
 */

@Serializable
data object AutonomyDestination

fun NavGraphBuilder.autonomyScreen(onBack: () -> Unit) {
    composable<AutonomyDestination> { AutonomyRoute(onBack) }
}

@Composable
fun AutonomyRoute(onBack: () -> Unit, viewModel: AutonomyViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    Scaffold(
        topBar = { HearthTopBar("放手档位", onBack = onBack) },
        bottomBar = { HardLimitBar() },
    ) { padding ->
        when {
            state.loading -> SkeletonList(Modifier.padding(padding))
            state.error != null && state.rows.isEmpty() -> ErrorState(state.error.orEmpty(), viewModel::load, Modifier.padding(padding))
            !state.enabled -> Column(Modifier.fillMaxSize().padding(padding), verticalArrangement = Arrangement.Center) {
                Text(
                    "家里的 Hearth 没有启用放手档位，管家的每一件事都先问你。",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(horizontal = Spacing.page),
                )
            }

            else -> LazyColumn(
                Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(horizontal = Spacing.page, vertical = Spacing.md),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                item {
                    Text(
                        "管家里这类事可以自己做到哪一步。档越高，它自己做的越多；不管哪一档，付款、签署这些事都还是要你点头。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                state.error?.let { item { WarningLine(it) } }
                item {
                    LevelRow(
                        title = "默认",
                        caption = "没单独设过的那些事，都按这一档",
                        level = state.defaultLevel,
                        chips = state.levelChips,
                        label = state::labelOf,
                        saving = state.saving == "default",
                        onSelect = { viewModel.setLevel("default", it) },
                    )
                }
                items(state.rows, key = { it.category }) { row ->
                    LevelRow(
                        title = row.label.ifBlank { row.category },
                        caption = row.streakTip(),
                        level = row.level,
                        chips = state.levelChips,
                        label = state::labelOf,
                        saving = state.saving == row.category,
                        onSelect = { viewModel.setLevel(row.category, it) },
                    )
                }
            }
        }
    }
}

/** 一行档位：类别名 + 当前档说明 + 六段选择 + 连续批准次数。 */
@Composable
private fun LevelRow(
    title: String,
    caption: String,
    level: Int,
    chips: List<String>,
    label: (Int) -> String,
    saving: Boolean,
    onSelect: (Int) -> Unit,
) {
    HearthCard {
        Column(Modifier.fillMaxWidth().padding(Spacing.card)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                if (saving) Tag("保存中")
            }
            Spacer(Modifier.size(Spacing.xs))
            Text(
                "现在：${label(level)}",
                style = MaterialTheme.typography.bodyMedium,
                color = HearthTheme.semantic.safe,
            )
            if (caption.isNotBlank()) {
                Text(caption, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.size(Spacing.sm))
            InfoChipRow(chips, tone = Tone.Blue, selected = level.coerceIn(0, 5), onSelect = onSelect)
        }
    }
}

/** 「连续批准 N 次」是升档提议的依据，让主人知道它为什么下次可能提议放手一点（需求 12.3）。 */
private fun AutonomyCategoryRow.streakTip(): String = buildString {
    if (streak > 0) append("这类事你已连续原样批准 $streak 次")
    if (undos > 0) {
        if (isNotEmpty()) append(" · ")
        append("被撤销 $undos 次")
    }
}

/** 硬限制说明：固定在页面底部，不随列表滚动消失（需求 12.2）。 */
@Composable
private fun HardLimitBar() {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = HearthShape.Card,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(Spacing.page),
    ) {
        Row(Modifier.padding(Spacing.card), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Lock, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(Spacing.md))
            Text(
                "付款、签署、医疗决定、以你的名义对外发送、删除数据，任何档位都要你本人确认",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun WarningLine(text: String) {
    Surface(
        shape = HearthShape.Card,
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.padding(Spacing.card),
        )
    }
}
