package com.hearth.feature.today

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Event
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Snooze
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.rememberHaptics
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.Reminder

/** 今日脉搏卡（R001）：一句话 + 下一件事 + 一键处理。 */
@Composable
internal fun DayPulseCard(
    pulse: DayPulse,
    onComplete: (Reminder) -> Unit,
    onSnooze: (Reminder) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberHaptics()
    val urgent = pulse.overdue > 0
    HearthCard(
        modifier = modifier,
        color = if (urgent) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer,
    ) {
        val onColor = if (urgent) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer
        Text(
            pulse.headline,
            style = MaterialTheme.typography.titleMedium,
            color = onColor,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        val next = pulse.next ?: return@HearthCard
        Spacer(Modifier.height(Spacing.sm))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Icon(
                if (next.event != null) Icons.Rounded.Event else Icons.Rounded.NotificationsActive,
                contentDescription = null,
                tint = onColor,
                modifier = Modifier.size(20.dp),
            )
            Column(Modifier.weight(1f)) {
                Text("下一件 · ${next.whenLabel}", style = MaterialTheme.typography.labelMedium, color = onColor.copy(alpha = 0.8f))
                Text(next.title, style = MaterialTheme.typography.bodyLarge, color = onColor, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        val r = next.reminder ?: return@HearthCard
        Spacer(Modifier.height(Spacing.sm))
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            FilledTonalButton(onClick = {
                haptics.confirm()
                onComplete(r)
            }) {
                Icon(Icons.Rounded.Check, null, Modifier.size(18.dp))
                Spacer(Modifier.size(Spacing.xxs))
                Text("完成")
            }
            OutlinedButton(onClick = {
                haptics.tick()
                onSnooze(r)
            }) {
                Icon(Icons.Rounded.Snooze, null, Modifier.size(18.dp))
                Spacer(Modifier.size(Spacing.xxs))
                Text("推迟 1 小时")
            }
        }
    }
}
