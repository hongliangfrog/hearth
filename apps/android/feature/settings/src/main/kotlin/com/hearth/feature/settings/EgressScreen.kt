package com.hearth.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hearth.core.designsystem.component.EmptyState
import com.hearth.core.designsystem.component.ErrorState
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.component.ZoneTag
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.AuditEntry
import com.hearth.core.ui.LocalSessionUi

/**
 * 出网记录：列出发往云端的模型请求（时间、模型、token 数、结果）。不包含任何对话内容。
 */
@Composable
fun EgressRoute(onBack: () -> Unit, viewModel: EgressViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val error = state.error
    // 端侧模式：记录是这台手机自己记的（EgressLog）。大脑选云端时每个问题都发到云端，不是「只有不含个人信息的才发」
    val onDevice = LocalSessionUi.current.onDevice
    Scaffold(topBar = { HearthTopBar("出网记录", onBack = onBack) }) { padding ->
        when {
            state.loading -> SkeletonList(Modifier.padding(padding))
            error != null -> ErrorState(error, viewModel::load, Modifier.padding(padding))
            state.entries.isEmpty() -> EmptyState(
                icon = Icons.Rounded.VerifiedUser,
                title = "没有请求发到云端",
                body = if (onDevice) "大脑用云端模型时，每次调用都记在这里：时间、模型、token、用时，不记对话内容" else "所有问题都在家里处理",
                modifier = Modifier.padding(padding),
            )
            else -> LazyColumn(
                Modifier.padding(padding).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = Spacing.page, vertical = Spacing.md),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs),
            ) {
                item {
                    val hosts = state.entries.mapNotNull { it.provider }.distinct().take(3).joinToString("、")
                    Text(
                        if (onDevice) {
                            "大脑用云端模型时，你问的每个问题都会发到云端" + (if (hosts.isNotEmpty()) "（$hosts）" else "") +
                                "，发出前手机号、门牌号这类先打码。这里只记时间、模型、token 和用时，不记对话内容，只存在这台手机上。"
                        } else {
                            "只有判断为不含个人信息的问题才会发到云端。这里记录的是元数据，不包含对话内容。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = Spacing.xs),
                    )
                }
                items(state.entries, key = { it.id }) { EgressRow(it) }
            }
        }
    }
}

@Composable
private fun EgressRow(e: AuditEntry) {
    val time = LocalSessionUi.current.time
    val onDevice = LocalSessionUi.current.onDevice
    HearthCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(e.model ?: e.provider ?: "云端模型", style = MaterialTheme.typography.bodyLarge)
                val tokens = listOfNotNull(e.tokensIn, e.tokensOut).takeIf { it.isNotEmpty() }?.sum()
                Text(
                    listOfNotNull(
                        time.dueLabel(e.ts),
                        // 端侧记录带用途（对话 / 联网搜索 / 选人、小结…）
                        if (onDevice) e.target else null,
                        tokens?.let { "$it tokens" },
                        e.durationMs?.let { "%.1fs".format(it / 1000.0) },
                        if (e.decision != "ok") e.decision else null,
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ZoneTag(local = false)
        }
    }
}
