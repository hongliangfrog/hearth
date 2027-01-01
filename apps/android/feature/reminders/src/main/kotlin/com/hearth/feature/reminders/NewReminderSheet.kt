package com.hearth.feature.reminders

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.theme.HearthShape
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.Repeat
import com.hearth.core.ui.LocalSessionUi
import com.hearth.core.ui.label
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset

/**
 * 新建提醒面板。日期默认今天，时间默认下一个整点；保存时按家庭时区的本地时间发送给服务端。
 */
@Composable
fun NewReminderSheet(
    saving: Boolean,
    onDismiss: () -> Unit,
    onSave: (title: String, localDue: String, repeat: Repeat, note: String?) -> Unit,
) {
    val time = LocalSessionUi.current.time
    val now = time.now()
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var title by rememberSaveable { mutableStateOf("") }
    var note by rememberSaveable { mutableStateOf("") }
    var date by rememberSaveable { mutableStateOf(now.toLocalDate().toString()) }
    var clock by rememberSaveable { mutableStateOf(LocalTime.of((now.hour + 1) % 24, 0).toString()) }
    var repeat by rememberSaveable { mutableStateOf(Repeat.None) }
    var pickDate by remember { mutableStateOf(false) }
    var pickTime by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    val localDate = LocalDate.parse(date)
    val localTime = LocalTime.parse(clock)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet, shape = HearthShape.Sheet, containerColor = com.hearth.core.designsystem.component.sheetContainerColor()) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = Spacing.page).navigationBarsPadding().imePadding(),
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            Text("新提醒", style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(
                value = title,
                onValueChange = { if (it.length <= 100) title = it },
                placeholder = { Text("要提醒什么？") },
                singleLine = true,
                shape = HearthShape.Chip,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                AssistChip(
                    onClick = { pickDate = true },
                    label = { Text(time.relativeDay(localDate)) },
                    leadingIcon = { Icon(Icons.Rounded.CalendarMonth, null) },
                )
                AssistChip(
                    onClick = { pickTime = true },
                    label = { Text(clock) },
                    leadingIcon = { Icon(Icons.Rounded.Schedule, null) },
                )
            }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                val options = Repeat.entries
                options.forEachIndexed { i, r ->
                    SegmentedButton(
                        selected = repeat == r,
                        onClick = { repeat = r },
                        shape = SegmentedButtonDefaults.itemShape(i, options.size),
                        label = { Text(r.label() ?: "一次", maxLines = 1) },
                    )
                }
            }
            OutlinedTextField(
                value = note,
                onValueChange = { if (it.length <= 500) note = it },
                placeholder = { Text("备注（可选）") },
                shape = HearthShape.Chip,
                maxLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            HearthButton(
                text = "保存",
                loading = saving,
                enabled = title.isNotBlank(),
                onClick = { onSave(title.trim(), time.toServerLocal(LocalDateTime.of(localDate, localTime)), repeat, note) },
                modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.md),
            )
        }
    }

    if (pickDate) {
        // DatePicker 以 UTC 零点的毫秒数表示日期
        val state = rememberDatePickerState(initialSelectedDateMillis = localDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
        DatePickerDialog(
            onDismissRequest = { pickDate = false },
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let { date = Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toString() }
                    pickDate = false
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { pickDate = false }) { Text("取消") } },
        ) { DatePicker(state = state) }
    }

    if (pickTime) {
        val state = rememberTimePickerState(initialHour = localTime.hour, initialMinute = localTime.minute, is24Hour = true)
        DatePickerDialog(
            onDismissRequest = { pickTime = false },
            confirmButton = {
                TextButton(onClick = {
                    clock = LocalTime.of(state.hour, state.minute).toString()
                    pickTime = false
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { pickTime = false }) { Text("取消") } },
        ) {
            TimePicker(state = state, modifier = Modifier.padding(Spacing.lg))
        }
    }
}
