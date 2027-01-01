package com.hearth.feature.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.agent.ChatThread
import com.hearth.core.data.agent.LocalChatStore
import com.hearth.core.data.agent.ThreadKind
import com.hearth.core.data.team.AgentDef
import com.hearth.core.data.team.AgentRoster
import com.hearth.core.designsystem.component.ContentWidth
import com.hearth.core.designsystem.component.EmptyState
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 一行会话（微信式）：头像、名字、最后一句、时间、未读点；置顶的底色深一点。长按出菜单。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ThreadRow(
    t: ChatThread,
    roster: AgentRoster,
    onClick: () -> Unit,
    onPin: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val g = HearthTheme.glass
    var menu by remember { mutableStateOf(false) }
    val agent = roster.get(t.agentId)
    val members = t.members.mapNotNull(roster::get)
    Box(modifier) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            // 置顶的用浅灰底（和微信一样）；卡片改成近乎不透明的白之后，cardStrong 和 card 已经看不出差别
            color = if (t.pinned) g.inset else g.card,
            modifier = Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = { menu = true }, onLongClickLabel = "更多操作"),
        ) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box {
                    if (t.kind == ThreadKind.GROUP) GroupAvatar(members) else AgentAvatar(agent)
                    UnreadDot(t.unread, Modifier.align(Alignment.TopEnd).offset(x = 6.dp, y = (-4).dp))
                }
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val title = if (t.kind == ThreadKind.GROUP) "${t.title}（${members.size}）" else agent?.name ?: t.title
                        Text(title, style = MaterialTheme.typography.titleMedium, color = g.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        if (t.pinned) Icon(Icons.Rounded.PushPin, contentDescription = "置顶", tint = g.inkSoft, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.size(6.dp))
                        // 清空过的会话没有最后一条消息，也就不写时间（以前留着清空前的「16:05」，看着像没清掉）
                        val empty = t.preview.isNullOrBlank() && t.kind != ThreadKind.GROUP
                        if (!empty) Text(chatTime(t.updatedAt), style = MaterialTheme.typography.labelSmall, color = g.inkSoft)
                    }
                    Text(
                        t.preview?.takeIf { it.isNotBlank() } ?: (agent?.duty?.let { "分管$it" } ?: ""),
                        style = MaterialTheme.typography.bodyMedium, color = g.inkSoft, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(if (t.pinned) "取消置顶" else "置顶") }, onClick = { menu = false; onPin() })
            DropdownMenuItem(text = { Text(if (t.kind == ThreadKind.GROUP) "删除群聊" else "清空聊天记录") }, onClick = { menu = false; onClear() })
        }
    }
}

/** 列表最下面的「历史对话」：升级前按话题建的老会话（只读、能搜）。 */
@Composable
fun TopicsFolderRow(count: Int, onClick: () -> Unit) {
    val g = HearthTheme.glass
    Surface(shape = RoundedCornerShape(16.dp), color = g.card, modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(44.dp).background(g.cardStrong, RoundedCornerShape(11.dp)), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Inventory2, contentDescription = null, tint = g.inkSoft)
            }
            Column(Modifier.weight(1f)) {
                Text("历史对话", style = MaterialTheme.typography.titleMedium, color = g.ink)
                Text("升级前的 $count 个对话，归在大总管这里，只能看、能搜", style = MaterialTheme.typography.bodyMedium, color = g.inkSoft, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** 发起群聊：挑 1–4 位同事（大总管默认在群里做小结），可以起个群名。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewGroupSheet(agents: List<AgentDef>, onDismiss: () -> Unit, onCreate: (List<String>, String) -> Unit) {
    val picked = remember { mutableStateListOf<String>() }
    var name by remember { mutableStateOf("") }
    val g = HearthTheme.glass
    // 和其他弹窗一样的不透明底（真机 20261101：默认底色是透明的玻璃色，后面的列表透出来）；一打开就全展开，内容多时能滚
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = com.hearth.core.designsystem.theme.HearthShape.Sheet,
        containerColor = com.hearth.core.designsystem.component.sheetContainerColor(),
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(androidx.compose.foundation.rememberScrollState()).padding(horizontal = Spacing.page).navigationBarsPadding().padding(bottom = Spacing.md),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("发起群聊", style = MaterialTheme.typography.titleLarge, color = g.ink)
            Text("大总管默认在群里，最后出小结；群里商量的事你点「确认」才办。", style = MaterialTheme.typography.bodySmall, color = g.inkSoft)
            agents.filter { it.id != AgentRoster.CHIEF }.forEach { a ->
                val on = a.id in picked
                Row(
                    Modifier.fillMaxWidth().clickable {
                        if (on) picked.remove(a.id) else if (picked.size < 4) picked.add(a.id)
                    }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    AgentAvatar(a, size = 36.dp)
                    Column(Modifier.weight(1f)) {
                        Text(a.name, style = MaterialTheme.typography.titleSmall, color = g.ink)
                        Text(a.duty, style = MaterialTheme.typography.bodySmall, color = g.inkSoft, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Checkbox(checked = on, onCheckedChange = null)
                }
            }
            OutlinedTextField(
                value = name, onValueChange = { name = it.take(20) }, singleLine = true,
                label = { Text("群名（可不填）") }, placeholder = { Text("如：这周饮食安排") },
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            )
            androidx.compose.material3.Button(
                onClick = { onCreate(picked.toList(), name.trim()) }, enabled = picked.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            ) { Text(if (picked.isEmpty()) "至少选 1 位" else "建群（${picked.size + 1} 位）") }
        }
    }
}

// ================= 历史对话（归档的老会话） =================

data class TopicsUiState(val loading: Boolean = true, val topics: List<ChatThread> = emptyList())

@HiltViewModel
class TopicsViewModel @Inject constructor(private val chats: LocalChatStore) : ViewModel() {
    private val _state = MutableStateFlow(TopicsUiState())
    val state: StateFlow<TopicsUiState> = _state.asStateFlow()
    fun load() = viewModelScope.launch { _state.update { it.copy(loading = false, topics = chats.topics()) } }
}

@Composable
fun TopicsRoute(onBack: () -> Unit, onOpen: (String) -> Unit, viewModel: TopicsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) {
        viewModel.load()
        onPauseOrDispose { }
    }
    val g = HearthTheme.glass
    Scaffold(containerColor = Color.Transparent, topBar = {
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(start = Spacing.xs, end = Spacing.page, top = Spacing.xs, bottom = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回", tint = g.ink) }
            Column {
                Text("历史对话", style = MaterialTheme.typography.titleLarge, color = g.ink)
                Text("升级前按话题建的对话，只能看；要接着聊去找大总管", style = MaterialTheme.typography.bodySmall, color = g.inkSoft)
            }
        }
    }) { padding ->
        ContentWidth(Modifier.padding(padding)) {
            if (!state.loading && state.topics.isEmpty()) {
                EmptyState(icon = Icons.Rounded.Inventory2, title = "没有历史对话", body = "升级前的对话会归档在这里")
            } else {
                LazyColumn(contentPadding = PaddingValues(start = Spacing.page, end = Spacing.page, top = Spacing.xs, bottom = 80.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxSize()) {
                    items(state.topics, key = { it.id }) { t ->
                        Surface(shape = RoundedCornerShape(16.dp), color = g.card, modifier = Modifier.fillMaxWidth().clickable { onOpen(t.id) }) {
                            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(t.title, style = MaterialTheme.typography.titleMedium, color = g.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    Text(chatTime(t.updatedAt), style = MaterialTheme.typography.labelSmall, color = g.inkSoft)
                                }
                                t.preview?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = g.inkSoft, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
                        }
                    }
                    item { Spacer(Modifier.height(8.dp)) }
                }
            }
        }
    }
}
