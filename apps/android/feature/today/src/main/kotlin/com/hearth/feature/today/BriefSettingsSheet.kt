package com.hearth.feature.today

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.hearth.core.designsystem.component.sheetContainerColor
import com.hearth.core.designsystem.theme.HearthShape
import com.hearth.core.designsystem.theme.Spacing

/*
 * 简报设置抽屉（需求 11.6、W7.5）：Today 右上角的筛选钮打开。
 * 三个开关只管“那一段要不要打招呼”，不关掉内容本身；
 * 完整设置仍然是原来的入口，放在抽屉底部。
 */

@Composable
fun BriefSettingsSheet(
    enabled: Set<String>,
    onToggle: (BriefPeriod, Boolean) -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheet,
        shape = HearthShape.Sheet,
        containerColor = sheetContainerColor(),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = Spacing.page).padding(bottom = Spacing.xl).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            Text("简报", style = MaterialTheme.typography.titleLarge)
            Text(
                "哪一段想安静，就关掉它。关掉只是不再主动打招呼，家里的安排照样提醒。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            togglablePeriods.forEach { p ->
                val on = p.keyName in enabled
                Row(
                    Modifier.fillMaxWidth().semantics { contentDescription = "${p.label}，${if (on) "已开启" else "已关闭"}" }.padding(vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.md),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(p.label, style = MaterialTheme.typography.bodyLarge)
                        Text(periodHint(p), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    Switch(checked = on, onCheckedChange = { v -> onToggle(p, v) })
                }
            }
            TextButton(onClick = onOpenSettings, modifier = Modifier.padding(top = Spacing.sm)) {
                Text("打开完整设置")
            }
        }
    }
}

/** 每一段是什么时候、都会说点什么。 */
private fun periodHint(p: BriefPeriod): String = when (p) {
    BriefPeriod.Morning -> "早上出门前：今天的安排、要带的东西"
    BriefPeriod.Noon -> "午后：上午没办完的、下午要盯的"
    BriefPeriod.Evening -> "傍晚：今天的收尾、明天准备"
    BriefPeriod.Night -> "睡前：一天的回顾（这一段不能关）"
}
