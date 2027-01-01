package com.hearth.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AccessTime
import androidx.compose.material.icons.rounded.FormatListBulleted
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import com.hearth.core.designsystem.component.ContentWidth
import com.hearth.core.designsystem.component.LargeTitleHeader
import com.hearth.core.designsystem.component.PillSegmented
import com.hearth.core.designsystem.component.RoundIconButton
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.feature.butler.TasksContent
import com.hearth.feature.reminders.RemindersContent

/**
 * 任务中心（docs/UI_REDESIGN.md 5.3）：大标题 + “+” → 胶囊分段 “任务 | 定时” → 对应内容。
 * 任务 = 管家在后台替你办的事；定时 = 到点提醒你的事。
 * “+” 在“任务”分段提示去底部输入（一句话交给管家），在“定时”分段弹出新建提醒。
 */
@Composable
fun TasksHubScreen(
    startOnTimers: Boolean,
    onOpenConversation: (String) -> Unit,
    onFocusInput: () -> Unit,
) {
    var segment by rememberSaveable(startOnTimers) { mutableIntStateOf(if (startOnTimers) 1 else 0) }
    var newReminder by rememberSaveable { mutableIntStateOf(0) }
    val snackbar = remember { SnackbarHostState() }
    Scaffold(
        containerColor = Color.Transparent,
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        ContentWidth(Modifier.padding(padding)) {
            Column(Modifier.fillMaxSize()) {
                LargeTitleHeader("任务") {
                    RoundIconButton(Icons.Rounded.Add, if (segment == 0) "交给管家一件事" else "新建提醒", {
                        if (segment == 0) onFocusInput() else newReminder++
                    })
                }
                Spacer(Modifier.height(Spacing.xs))
                PillSegmented(
                    options = listOf("任务" to Icons.Rounded.FormatListBulleted, "定时" to Icons.Rounded.AccessTime),
                    selected = segment,
                    onSelect = { segment = it },
                )
                Spacer(Modifier.height(Spacing.sm))
                Box(Modifier.fillMaxSize()) {
                    if (segment == 0) {
                        TasksContent(onOpenConversation = onOpenConversation, snackbar = snackbar)
                    } else {
                        RemindersContent(newRequest = newReminder, snackbar = snackbar)
                    }
                }
            }
        }
    }
}
