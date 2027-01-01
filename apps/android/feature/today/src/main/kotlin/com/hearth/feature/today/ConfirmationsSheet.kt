package com.hearth.feature.today

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hearth.core.designsystem.component.EmptyState
import com.hearth.core.designsystem.theme.HearthShape
import com.hearth.core.designsystem.theme.Spacing

/** 确认面板：在对话页中打开，处理本轮产生的待确认操作。 */
@Composable
fun ConfirmationsSheet(onDismiss: () -> Unit, viewModel: TodayViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    LaunchedEffect(Unit) { viewModel.refresh() }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet, shape = HearthShape.Sheet, containerColor = com.hearth.core.designsystem.component.sheetContainerColor()) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = Spacing.page).padding(bottom = Spacing.xl).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            Text("等你确认", style = MaterialTheme.typography.titleLarge)
            if (!state.loading && state.pending.isEmpty()) {
                EmptyState(icon = Icons.Rounded.TaskAlt, title = "都处理完了")
            }
            state.pending.forEach { a ->
                ConfirmationCard(
                    action = a,
                    busy = a.id in state.busyIds,
                    onApprove = { viewModel.decide(a, true) },
                    onReject = { viewModel.decide(a, false) },
                )
            }
        }
    }
}
