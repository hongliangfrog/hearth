package com.hearth.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.Persona

/*
 * 管家人设（docs/BENCHMARK_MUSE.md M2）：起个名字、选个头像和说话风格。
 * 改完之后所有对话、推送都用这个人设。
 */

internal val STYLES = listOf(
    "concise" to "简洁干练",
    "warm" to "温暖体贴",
    "playful" to "轻松幽默",
    "formal" to "正式稳重",
)

private val EMOJIS = listOf("🏠", "🦉", "🐱", "🐶", "🌿", "☀️", "🍵", "🤖")

internal fun styleLabel(style: String) = STYLES.firstOrNull { it.first == style }?.second ?: "简洁干练"

/** 设置页顶部的管家名片：头像 + 名字 + 风格，点按编辑。 */
@Composable
internal fun PersonaRow(persona: Persona, enabled: Boolean, onClick: () -> Unit) {
    Surface(onClick = onClick, enabled = enabled, color = androidx.compose.ui.graphics.Color.Transparent, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(44.dp)) {
                Text(
                    persona.emoji ?: "🏠",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(top = 6.dp).fillMaxWidth(),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
            Column(Modifier.weight(1f).padding(start = Spacing.md)) {
                Text(persona.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    styleLabel(persona.style) + (persona.extra?.let { " · $it" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            if (enabled) Text("修改", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
internal fun PersonaDialog(current: Persona, onDismiss: () -> Unit, onSave: (Persona) -> Unit) {
    var name by remember { mutableStateOf(current.name) }
    var style by remember { mutableStateOf(current.style) }
    var emoji by remember { mutableStateOf(current.emoji ?: "🏠") }
    var extra by remember { mutableStateOf(current.extra.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("你的管家") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(12) },
                    label = { Text("名字") },
                    placeholder = { Text("例如：阿福") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("头像", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    EMOJIS.forEach { e -> FilterChip(selected = emoji == e, onClick = { emoji = e }, label = { Text(e) }) }
                }
                Text("说话风格", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    STYLES.forEach { (id, label) -> FilterChip(selected = style == id, onClick = { style = id }, label = { Text(label) }) }
                }
                OutlinedTextField(
                    value = extra,
                    onValueChange = { extra = it.take(200) },
                    label = { Text("还想让它注意什么（可选）") },
                    placeholder = { Text("例如：叫我老板；多用短句") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(Persona(name = name.trim(), style = style, emoji = emoji, extra = extra.trim().ifEmpty { null })) },
                enabled = name.isNotBlank(),
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
