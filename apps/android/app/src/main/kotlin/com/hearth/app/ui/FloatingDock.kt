package com.hearth.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hearth.core.designsystem.component.PersonaAvatar
import com.hearth.core.designsystem.component.rememberHaptics
import com.hearth.core.designsystem.theme.GlassShape
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.ui.HoldToTalkButton

/** 导航项（图标 + 标签）。avatar 为 true 时显示助手头像。 */
data class DockItem(
    val key: String,
    val label: String,
    val icon: ImageVector,
    val avatar: Boolean = false,
    val badge: Boolean = false,
)

/**
 * 竖屏底部悬浮层（docs/UI_REDESIGN.md 5.6）：
 * 上面是“新消息 ›”小胶囊（有未读时出现），其次是输入胶囊，最下面是导航胶囊。
 * 两层都是半透明白，悬浮在内容之上，不占满宽度，离屏幕边缘留出间距。
 */
@Composable
fun FloatingDock(
    items: List<DockItem>,
    selectedKey: String?,
    onSelect: (String) -> Unit,
    assistantName: String,
    assistantStyle: String,
    input: String,
    placeholder: String,
    busy: Boolean,
    newMessage: String?,
    onInput: (String) -> Unit,
    onSubmit: () -> Unit,
    onVoice: (String) -> Unit,
    onOpenNewMessage: () -> Unit,
    onAdd: () -> Unit,
    showInput: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AnimatedVisibility(
            visible = newMessage != null && showInput,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 },
        ) {
            NewMessagePill(newMessage.orEmpty(), assistantName, assistantStyle, onOpenNewMessage)
        }
        if (showInput) {
            InputPill(input, placeholder, busy, onInput, onSubmit, onVoice, onAdd)
        }
        NavPill(items, selectedKey, onSelect, assistantName, assistantStyle)
    }
}

/** “新消息 ›”：带头像的小胶囊，点击打开未读内容。 */
@Composable
private fun NewMessagePill(text: String, name: String, style: String, onClick: () -> Unit) {
    val g = HearthTheme.glass
    Surface(
        onClick = onClick,
        shape = GlassShape.Pill,
        color = g.dock,
        border = BorderStroke(1.dp, g.cardStroke),
        shadowElevation = 2.dp,
    ) {
        Row(Modifier.padding(start = 6.dp, end = 12.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(30.dp).clip(CircleShape).background(g.cardStrong)) { PersonaAvatar(name, style, 30.dp) }
            Text(text, style = MaterialTheme.typography.labelLarge, color = g.ink)
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = g.inkSoft, modifier = Modifier.size(18.dp))
        }
    }
}

/** 输入胶囊：+ 、文字、提交 / 按住说话。 */
@Composable
fun InputPill(
    input: String,
    placeholder: String,
    busy: Boolean,
    onInput: (String) -> Unit,
    onSubmit: () -> Unit,
    onVoice: (String) -> Unit,
    onAdd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val g = HearthTheme.glass
    val haptics = rememberHaptics()
    // 按住说话的失败说明（没权限 / 没听清），显在胶囊内右下角
    var talkHint by remember { mutableStateOf<String?>(null) }
    Surface(
        shape = GlassShape.Dock,
        color = g.dock,
        border = BorderStroke(1.dp, g.cardStroke),
        shadowElevation = 3.dp,
        modifier = modifier.fillMaxWidth().widthIn(max = 720.dp),
    ) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onAdd, modifier = Modifier.size(44.dp)) {
                Icon(Icons.Rounded.Add, contentDescription = "更多：拍照、选图、新提醒", tint = g.ink)
            }
            TextField(
                value = input,
                onValueChange = onInput,
                placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis, color = g.inkSoft) },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = {
                    haptics.tick()
                    onSubmit()
                }),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    disabledContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    disabledIndicatorColor = Color.Transparent,
                    focusedTextColor = g.ink,
                    unfocusedTextColor = g.ink,
                ),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            )
            when {
                busy -> CircularProgressIndicator(Modifier.padding(10.dp).size(22.dp), strokeWidth = 2.dp)
                input.isNotBlank() -> Surface(
                    onClick = {
                        haptics.tick()
                        onSubmit()
                    },
                    shape = CircleShape,
                    color = g.accent,
                    modifier = Modifier.size(44.dp).semantics { contentDescription = "交给管家" },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.ArrowUpward, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
                    }
                }
                else -> HoldToTalkButton(
                    onResult = onVoice,
                    modifier = Modifier.size(44.dp),
                    onHint = { talkHint = it },
                )
            }
        }
        if (talkHint != null) {
            Text(
                text = talkHint.orEmpty(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 4.dp),
            )
        }
    }
}

/** 导航胶囊：五个标签，选中项是灰色胶囊底；助手标签显示头像。 */
@Composable
private fun NavPill(items: List<DockItem>, selectedKey: String?, onSelect: (String) -> Unit, name: String, style: String) {
    val g = HearthTheme.glass
    Surface(
        shape = GlassShape.Dock,
        color = g.dock,
        border = BorderStroke(1.dp, g.cardStroke),
        shadowElevation = 3.dp,
        modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
    ) {
        Row(Modifier.padding(horizontal = 6.dp, vertical = 6.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            items.forEach { item ->
                DockTab(item, item.key == selectedKey, { onSelect(item.key) }, name, style, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun DockTab(item: DockItem, selected: Boolean, onClick: () -> Unit, name: String, style: String, modifier: Modifier = Modifier) {
    val g = HearthTheme.glass
    val bg by animateColorAsState(if (selected) g.navSelected else Color.Transparent, label = "tab")
    val haptics = rememberHaptics()
    Surface(
        onClick = {
            haptics.tick()
            onClick()
        },
        shape = GlassShape.Pill,
        color = bg,
        modifier = modifier.heightIn(min = 56.dp).semantics {
            this.selected = selected
            this.role = Role.Tab
            this.contentDescription = item.label + if (item.badge) "，有新内容" else ""
        },
    ) {
        Column(Modifier.padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Box {
                if (item.avatar) {
                    Box(Modifier.size(28.dp).clip(CircleShape).background(g.cardStrong)) { PersonaAvatar(name, style, 28.dp) }
                } else {
                    Icon(item.icon, contentDescription = null, tint = if (selected) g.ink else g.inkSoft, modifier = Modifier.size(26.dp))
                }
                if (item.badge) {
                    Box(Modifier.align(Alignment.TopEnd).size(9.dp).clip(CircleShape).background(Color(0xFFE5484D)))
                }
            }
            Text(
                item.label,
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) g.ink else g.inkSoft,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 宽屏（横屏、折叠展开、平板）的左侧悬浮竖条：导航竖排，输入胶囊放到内容区底部居中（见 HearthApp）。
 */
@Composable
fun FloatingRail(
    items: List<DockItem>,
    selectedKey: String?,
    onSelect: (String) -> Unit,
    assistantName: String,
    assistantStyle: String,
    modifier: Modifier = Modifier,
) {
    val g = HearthTheme.glass
    Surface(
        shape = GlassShape.Dock,
        color = g.dock,
        border = BorderStroke(1.dp, g.cardStroke),
        shadowElevation = 3.dp,
        modifier = modifier.padding(start = 12.dp, top = 12.dp, bottom = 12.dp).widthIn(min = 76.dp),
    ) {
        Column(
            Modifier.padding(horizontal = 6.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
        ) {
            items.forEach { item -> DockTab(item, item.key == selectedKey, { onSelect(item.key) }, assistantName, assistantStyle) }
            Spacer(Modifier.size(2.dp))
        }
    }
}

/** 宽屏时内容底部居中的输入条外边距。 */
@Composable
fun RailInputBar(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = Spacing.page, vertical = 10.dp), contentAlignment = Alignment.Center) {
        content()
    }
}
