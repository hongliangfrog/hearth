package com.hearth.feature.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.GroupAdd
import androidx.compose.material.icons.rounded.Face
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.hearth.core.data.brain.LocalRecords
import com.hearth.core.data.brain.ToolRegistry
import com.hearth.core.data.team.AgentDef
import com.hearth.core.data.team.AgentRoster
import com.hearth.core.data.team.TeamHub
import com.hearth.core.designsystem.component.ContentWidth
import com.hearth.core.designsystem.component.LargeTitleHeader
import com.hearth.core.designsystem.component.RoundIconButton
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject

// ================= 团队页 =================

@HiltViewModel
class TeamViewModel @Inject constructor(val roster: AgentRoster, private val chats: com.hearth.core.data.agent.LocalChatStore) : ViewModel() {
    val newGroup = MutableStateFlow(false)

    fun createGroup(members: List<String>, name: String, onCreated: (String) -> Unit) {
        viewModelScope.launch {
            val defs = members.mapNotNull(roster::get)
            val title = name.ifBlank { com.hearth.core.data.team.GroupRules.defaultTitle(defs) }
            val id = chats.createGroup(title, listOf(AgentRoster.CHIEF) + members, "你邀请 " + defs.joinToString("、") { it.name } + " 加入了群聊，大总管也在")
            newGroup.value = false
            onCreated(id)
        }
    }
}

/** 团队（原「助手」标签）：上岗的智能体在前，没上岗的在后并写明原因。 */
@Composable
fun TeamRoute(onOpenAgent: (String) -> Unit, onChat: (String) -> Unit, onOpenPersona: () -> Unit, onOpenConversation: (String) -> Unit, viewModel: TeamViewModel = hiltViewModel()) {
    val g = HearthTheme.glass
    val agents = viewModel.roster.all
    val newGroup by viewModel.newGroup.collectAsStateWithLifecycle()
    val onNewGroup = { viewModel.newGroup.value = true }
    if (newGroup) NewGroupSheet(viewModel.roster.onDuty(), onDismiss = { viewModel.newGroup.value = false }, onCreate = { ids, name -> viewModel.createGroup(ids, name, onOpenConversation) })
    ContentWidth {
        // 不在 Scaffold 里：自己让开状态栏（真机 20261101：标题压在时间上）
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            LargeTitleHeader("团队") {
                RoundIconButton(Icons.Rounded.GroupAdd, "发起群聊", onNewGroup)
            }
            LazyColumn(
                contentPadding = PaddingValues(start = Spacing.page, end = Spacing.page, top = Spacing.xs, bottom = 200.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                item {
                    Text(
                        agents.count { it.onDuty }.toString() + " 位在岗，每位分管一块生活。大总管什么都知道一点，日常的事直接找他。",
                        style = MaterialTheme.typography.bodySmall, color = g.inkSoft, modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
                    )
                }
                items(agents.sortedBy { if (it.onDuty) 0 else 1 }, key = { it.id }) { a ->
                    Surface(shape = RoundedCornerShape(16.dp), color = g.card, modifier = Modifier.fillMaxWidth().clickable { onOpenAgent(a.id) }) {
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            AgentAvatar(a, size = 44.dp)
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(a.name, style = MaterialTheme.typography.titleMedium, color = g.ink)
                                    if (!a.onDuty) Text("还没上岗", style = MaterialTheme.typography.labelSmall, color = g.inkSoft)
                                    // 性格一眼能看到：「沉稳 · 周全 · 先说结论」
                                    else if (a.traits.isNotEmpty()) Text(a.traits.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = g.inkSoft, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Text(a.duty, style = MaterialTheme.typography.bodyMedium, color = g.inkSoft, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = g.inkSoft)
                        }
                    }
                }
                item {
                    Surface(shape = RoundedCornerShape(16.dp), color = g.card, modifier = Modifier.fillMaxWidth().padding(top = 8.dp).clickable(onClick = onOpenPersona)) {
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(Icons.Rounded.Face, contentDescription = null, tint = g.inkSoft)
                            Column(Modifier.weight(1f)) {
                                Text("管家形象与日记", style = MaterialTheme.typography.titleSmall, color = g.ink)
                                Text("原来的「助手」页：形象、日记、权限、它眼中的你", style = MaterialTheme.typography.bodySmall, color = g.inkSoft)
                            }
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = g.inkSoft)
                        }
                    }
                }
            }
        }
    }
}

// ================= 资料卡 =================

data class ProfileUiState(
    val agent: AgentDef? = null,
    /** 能做什么：由工具清单生成，只列注册表里真有的 */
    val abilities: List<String> = emptyList(),
    val proactiveOn: Boolean = true,
    /** 最近办的事（操作记录里这位分管的工具） */
    val recent: List<String> = emptyList(),
    val model: String? = null,
    val models: List<String> = emptyList(),
    /** 健康营养师：健康档案（字段, 说法, 值, 确认日期），能逐条删 */
    val health: List<List<String>> = emptyList(),
)

@HiltViewModel
class AgentProfileViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val roster: AgentRoster,
    private val team: TeamHub,
    private val registry: ToolRegistry,
    private val records: LocalRecords,
    private val cloud: com.hearth.core.data.agent.CloudModelStore,
    private val nutrition: com.hearth.core.data.nutrition.Nutrition,
) : ViewModel() {
    private val id = savedStateHandle.toRoute<AgentProfileDestination>().agentId
    private val _state = MutableStateFlow(ProfileUiState())
    val state: StateFlow<ProfileUiState> = _state.asStateFlow()

    fun load() = viewModelScope.launch {
        val a = roster.get(id) ?: return@launch
        val names = registry.names()
        val abilities = (if (a.tools.isEmpty()) names.toList() else a.tools).filter { it in names }.mapNotNull { TOOL_LABELS[it] }.distinct()
        // 只看这位的「专属」工具：查资料、问你、用技能这类大家都有的不算
        val own = a.toolSet - GENERIC
        val zone = ZoneId.systemDefault()
        val recent = runCatching { records.list("audit", "done", 200) }.getOrDefault(emptyList())
            .filter { r -> r.s("tool")?.let { t -> (a.id == AgentRoster.CHIEF || t in own) && !r.title.startsWith("待确认") && !r.title.startsWith("已拒绝") } == true }
            .take(5).map { r -> Instant.ofEpochMilli(r.createdAt).atZone(zone).let { "${it.monthValue}/${it.dayOfMonth} " } + r.title.take(40) }
        val bailian = runCatching { cloud.current() }.getOrNull()?.let { com.hearth.core.data.brain.BrainClient.searchCapable(it.baseUrl) } == true
        val health = if (a.id == AgentRoster.NUTRITION) runCatching { nutrition.profile() }.getOrDefault(emptyMap()).map { (f, v) -> listOf(f, com.hearth.core.data.brain.ProfileFields.label(f), v.first, v.second) } else emptyList()
        _state.update {
            ProfileUiState(
                agent = a, abilities = abilities, proactiveOn = team.proactiveOn(a.id), recent = recent,
                model = team.modelFor(a.id) ?: a.model, models = if (bailian) MODELS else emptyList(), health = health,
            )
        }
    }

    fun deleteHealth(field: String) = viewModelScope.launch {
        runCatching { nutrition.deleteProfile(field) }
        _state.update { s -> s.copy(health = s.health.filterNot { it.first() == field }) }
    }

    fun setProactive(on: Boolean) {
        team.setProactive(id, on)
        _state.update { it.copy(proactiveOn = on) }
    }

    fun setModel(m: String?) {
        team.setModel(id, m)
        _state.update { it.copy(model = m ?: roster.get(id)?.model) }
    }

    companion object {
        val GENERIC = setOf("knowledge_search", "ask_user", "skill_load", "web_search", "note_save", "reminder_list", "matter_list", "fact_list")
        /**
         * 资料卡上能选的云端模型（百炼按量付费接口 /models 里有的，2026-11-01 查过；跟随设置 = 用「设置 → 大脑与模型」里选的）。
         * 出厂都跟随设置（qwen3.8-flash）；flash 排第一，其余按量付费贵好几倍，只在主人自己选时用。
         */
        val MODELS = listOf("qwen3.8-flash", "qwen3.8-max", "deepseek-v4-pro", "glm-5.3")
    }
}

@Composable
fun AgentProfileRoute(onBack: () -> Unit, onChat: (String) -> Unit, viewModel: AgentProfileViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.load() }
    val a = state.agent ?: return
    val g = HearthTheme.glass
    ContentWidth {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 60.dp)) {
            Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = Spacing.xs, vertical = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回", tint = g.ink) }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.page), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    AgentAvatar(a, size = 72.dp)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(a.name, style = MaterialTheme.typography.headlineSmall, color = g.ink)
                        Text("分管" + a.duty, style = MaterialTheme.typography.bodyMedium, color = g.inkSoft)
                        if (a.traits.isNotEmpty()) TraitChips(a) else Text("性格：" + a.persona, style = MaterialTheme.typography.bodySmall, color = g.inkSoft)
                    }
                }
                if (!a.onDuty) {
                    Section("还没上岗") { Text(a.offReason ?: "还没通过上岗标准。", style = MaterialTheme.typography.bodyMedium, color = g.ink) }
                } else {
                    androidx.compose.material3.Button(onClick = { onChat(a.id) }, modifier = Modifier.fillMaxWidth()) { Text("发消息") }
                    if (a.intro.isNotBlank()) Section("我能帮你") { Text(a.intro, style = MaterialTheme.typography.bodyMedium, color = g.ink) }
                    if (a.voice.isNotBlank() || a.sample.isNotBlank()) Section("性格") {
                        Text(a.persona, style = MaterialTheme.typography.bodyMedium, color = g.ink)
                        if (a.voice.isNotBlank()) Text("说话方式：" + a.voice, style = MaterialTheme.typography.bodySmall, color = g.inkSoft)
                        if (a.sample.isNotBlank()) Surface(shape = RoundedCornerShape(12.dp), color = Color(a.color).copy(alpha = 0.12f), modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
                            Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("说话像这样（示例）", style = MaterialTheme.typography.labelSmall, color = g.inkSoft)
                                Text(a.sample, style = MaterialTheme.typography.bodyMedium, color = g.ink)
                            }
                        }
                    }
                    Section("能做什么") {
                        Text(state.abilities.joinToString("、"), style = MaterialTheme.typography.bodyMedium, color = g.ink)
                    }
                    if (a.proactive.isNotEmpty()) Section("主动告诉你") {
                        a.proactive.forEach { p -> Text("· ${p.label}" + (if (p.cap.isNotBlank()) "：${p.cap}" else ""), style = MaterialTheme.typography.bodyMedium, color = g.ink) }
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                            Text(if (state.proactiveOn) "开着（会发通知，也会进它的会话）" else "关了（它不会主动找你）", style = MaterialTheme.typography.bodySmall, color = g.inkSoft, modifier = Modifier.weight(1f))
                            Switch(checked = state.proactiveOn, onCheckedChange = viewModel::setProactive)
                        }
                    }
                    if (state.models.isNotEmpty()) Section("用的模型") {
                        var open by remember { mutableStateOf(false) }
                        Box {
                            TextButton(onClick = { open = true }) { Text(state.model ?: "跟随「设置 → 大脑与模型」") }
                            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                                DropdownMenuItem(text = { Text("跟随设置") }, onClick = { open = false; viewModel.setModel(null) })
                                state.models.forEach { m -> DropdownMenuItem(text = { Text(m) }, onClick = { open = false; viewModel.setModel(m) }) }
                            }
                        }
                        if (a.model != null) Text("默认用 ${a.model}：这一块的回答要更细。", style = MaterialTheme.typography.bodySmall, color = g.inkSoft)
                    }
                    if (a.id == AgentRoster.NUTRITION) Section("健康档案（只在这台手机上，不同步）") {
                        if (state.health.isEmpty()) Text("还没有。跟健康营养师说身高体重、体检指标、在吃的药，点「确认」才记。", style = MaterialTheme.typography.bodySmall, color = g.inkSoft)
                        state.health.forEach { h ->
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                Text("${h[1]}：${h[2]}（${h[3]}）", style = MaterialTheme.typography.bodyMedium, color = g.ink, modifier = Modifier.weight(1f))
                                TextButton(onClick = { viewModel.deleteHealth(h[0]) }) { Text("删") }
                            }
                        }
                    }
                    if (state.recent.isNotEmpty()) Section("最近办的事") {
                        state.recent.forEach { Text(it, style = MaterialTheme.typography.bodyMedium, color = g.ink, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    val g = HearthTheme.glass
    Surface(shape = RoundedCornerShape(16.dp), color = g.card, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = g.inkSoft)
            content()
        }
    }
}
