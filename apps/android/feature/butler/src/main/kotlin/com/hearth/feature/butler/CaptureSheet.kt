package com.hearth.feature.butler

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.ButlerRepository
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.component.rememberHaptics
import com.hearth.core.designsystem.theme.HearthShape
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.CaptureResult
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class CaptureUiState(
    val sending: Boolean = false,
    val result: CaptureResult? = null,
    val error: String? = null,
)

@HiltViewModel
class CaptureViewModel @Inject constructor(private val butler: ButlerRepository) : ViewModel() {
    private val _state = MutableStateFlow(CaptureUiState())
    val state: StateFlow<CaptureUiState> = _state.asStateFlow()

    fun send(text: String, source: String) {
        if (text.isBlank()) return
        _state.update { it.copy(sending = true, error = null) }
        viewModelScope.launch {
            butler.capture(text.trim(), source)
                .onSuccess { r -> _state.update { it.copy(sending = false, result = r) } }
                .onFailure { e -> _state.update { it.copy(sending = false, error = e.message ?: "没交出去，稍后再试") } }
        }
    }
}

/** 识别结果 → 一句反馈。 */
internal fun captureMessage(r: CaptureResult): String = when (r.kind) {
    "parcel" -> "认出来了，是快递：${r.matter?.title.orEmpty()}"
    "bill" -> "认出来了，是账单，会在还款日前提醒你"
    "trip" -> "认出来了，是行程，出发前会提醒你"
    "appointment" -> "认出来了，是预约，前一天晚上会提醒你"
    "payment" -> "已记账"
    "reminder" -> "建好提醒了：${r.matter?.title.orEmpty()}"
    "dropped" -> "这是验证码类内容，管家不会保存"
    "queued" -> "现在连不上家里的管家，已记下；联网后自动交给它"
    else -> "收下了，已放进待办：${r.matter?.title.orEmpty()}"
}

/**
 * 随手交给管家（docs/BUTLER_UPGRADE.md 3.5）：从其他 App 分享过来的文字，或在今天页快速记一笔。
 * 管家能识别的直接处理（快递、账单、行程、预约、动账），识别不了的放进待办，不丢。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CaptureSheet(
    initialText: String,
    source: String,
    onDismiss: () -> Unit,
    viewModel: CaptureViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var text by rememberSaveable { mutableStateOf(initialText) }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val haptics = rememberHaptics()
    val focus = remember { FocusRequester() }
    val result = state.result

    LaunchedEffect(Unit) { if (initialText.isBlank()) focus.requestFocus() }
    // 交接成功：给一个确认反馈，稍后自动收起
    LaunchedEffect(result) {
        if (result != null) {
            haptics.confirm()
            delay(1600)
            onDismiss()
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet, shape = HearthShape.Sheet, containerColor = com.hearth.core.designsystem.component.sheetContainerColor()) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = Spacing.page).padding(bottom = Spacing.lg).navigationBarsPadding().imePadding(),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            Text("交给管家", style = MaterialTheme.typography.titleLarge)
            if (result != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Icon(Icons.Rounded.CheckCircle, null, tint = HearthTheme.semantic.safe)
                    Text(captureMessage(result), style = MaterialTheme.typography.bodyLarge)
                }
                return@Column
            }
            Text(
                "群通知、短信、网页里的一段话都可以。能认出来的（快递、账单、行程、预约）会直接跟进，认不出来的放进待办。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(5000) },
                placeholder = { Text("例如：周五前交研学费 380 元") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp).focusRequester(focus),
                maxLines = 8,
                isError = state.error != null,
                supportingText = state.error?.let { e -> @Composable { Text(e) } },
            )
            HearthButton(
                text = "交给管家",
                onClick = { viewModel.send(text, source) },
                icon = Icons.AutoMirrored.Rounded.Send,
                enabled = text.isNotBlank(),
                loading = state.sending,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
