package com.hearth.feature.today

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hearth.core.designsystem.component.CategoryTag
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.PrimaryPillButton
import com.hearth.core.designsystem.component.SecondaryPillButton
import com.hearth.core.designsystem.component.rememberHaptics
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.designsystem.theme.Tone
import com.hearth.core.model.PendingAction
import com.hearth.core.ui.LocalSessionUi
import com.hearth.core.ui.ToolPresentations

/**
 * 待确认操作卡片：说清楚“要做什么”和“为什么要你确认”，两个按钮同样醒目，避免误触。
 * 外观：玻璃卡 + 橙色分类标签 + 胶囊按钮。
 */
@Composable
fun ConfirmationCard(
    action: PendingAction,
    busy: Boolean,
    onApprove: () -> Unit,
    onReject: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberHaptics()
    val time = LocalSessionUi.current.time
    val p = ToolPresentations.of(action.tool)
    val g = HearthTheme.glass
    HearthCard(modifier = modifier) {
        CategoryTag("等你确认 · ${time.ago(action.createdAt)}", p.icon, Tone.Orange)
        Spacer(Modifier.size(Spacing.sm))
        Text(action.preview, style = MaterialTheme.typography.titleMedium, color = g.ink)
        Spacer(Modifier.size(Spacing.xxs))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Shield, null, tint = g.inkSoft, modifier = Modifier.size(14.dp))
            Spacer(Modifier.size(4.dp))
            Text(action.reason, style = MaterialTheme.typography.bodySmall, color = g.inkSoft)
        }
        Spacer(Modifier.size(Spacing.md))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            SecondaryPillButton(
                text = "不用了",
                enabled = !busy,
                onClick = {
                    haptics.reject()
                    onReject()
                },
                modifier = Modifier.weight(1f),
            )
            PrimaryPillButton(
                text = if (busy) "处理中…" else "确认",
                enabled = !busy,
                onClick = {
                    haptics.confirm()
                    onApprove()
                },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** 列表中的卡片间距 */
internal val CardGap = Modifier.padding(horizontal = Spacing.page)
