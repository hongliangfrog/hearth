package com.hearth.feature.butler

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Face
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.prefs.AppPreferences
import com.hearth.core.data.repository.MindRepository
import com.hearth.core.data.repository.SystemRepository
import com.hearth.core.designsystem.component.ContentWidth
import com.hearth.core.designsystem.component.PersonaAvatar
import com.hearth.core.designsystem.component.RoundIconButton
import com.hearth.core.designsystem.theme.GlassShape
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.Persona
import com.hearth.core.ui.LocalSessionUi
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate
import javax.inject.Inject

data class AgentHomeUiState(
    val persona: Persona = Persona(),
    val since: LocalDate? = null,
    val diary: List<com.hearth.core.network.Review> = emptyList(),
    val canEdit: Boolean = false,
    val message: String? = null,
    /** E1-11：送达健康——服务端 p95 与本地值班开关 */
    val delivery: com.hearth.core.network.DeliveryStatsDto? = null,
    val onDuty: Boolean = false,
)

@HiltViewModel
class AgentHomeViewModel @Inject constructor(
    private val system: SystemRepository,
    private val mind: MindRepository,
    private val diagnostics: com.hearth.core.data.repository.DiagnosticsRepository,
    private val prefs: AppPreferences,
) : ViewModel() {
    private val _state = MutableStateFlow(AgentHomeUiState())
    val state: StateFlow<AgentHomeUiState> = _state.asStateFlow()

    fun load() {
        viewModelScope.launch {
            val s = async { system.settings() }
            val r = async { mind.reviews() }
            val d = async { diagnostics.diagnostics() }
            val duty = prefs.preferences.first().onDuty
            // 本机记的第一个见面日；服务端有了“起陪伴”日期就以它为准（需求 11.7）
            val local = runCatching { LocalDate.parse(prefs.companionSince(LocalDate.now().toString())) }.getOrNull()
            var home: LocalDate? = null
            s.await().onSuccess { st ->
                home = st.persona.since?.let { raw -> runCatching { LocalDate.parse(raw) }.getOrNull() }
                _state.update { it.copy(persona = st.persona, canEdit = true) }
            }
            r.await().onSuccess { list -> _state.update { it.copy(diary = list) } }
            _state.update { it.copy(since = home ?: local) }
            // 送达健康：诊断拉不到就不显示假数据（delivery 留 null，卡片如实说"暂无样本"）
            d.await().onSuccess { resp -> _state.update { it.copy(delivery = resp.delivery, onDuty = duty) } }
                .onFailure { _state.update { it.copy(onDuty = duty) } }
        }
    }

    fun save(p: Persona) {
        _state.update { it.copy(persona = p) }
        viewModelScope.launch {
            system.setPersona(p)
                .onSuccess { st -> _state.update { it.copy(persona = st.persona, message = "已更新") } }
                .onFailure { e -> _state.update { it.copy(message = e.message ?: "只有管理员能改") } }
            load()
        }
    }
}

/**
 * 助手主页（docs/UI_REDESIGN.md 5.5）：
 * 整屏暖色渐变主视觉 + 矢量形象 + 名字 + 陪伴天数；下方横向“日记”卡（来自每日 / 每周复盘）与入口列表。
 * 背景从暖红渐变到页面背景色，和其他页面的蓝色背景自然衔接。
 */
@Composable
fun AgentHomeRoute(
    navigator: com.hearth.core.ui.HomeNavigator,
    onOpenDiary: () -> Unit,
    viewModel: AgentHomeViewModel = hiltViewModel(),
) {
    val onOpenReviews = onOpenDiary
    val onOpenTraits = navigator::openTraits
    val onOpenMind = navigator::openMind
    val onOpenPermissions = navigator::openPermissions
    val onOpenSettings = navigator::openSettings
    val state by viewModel.state.collectAsStateWithLifecycle()
    val session = LocalSessionUi.current
    val g = HearthTheme.glass
    var editing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { viewModel.load() }

    val name = assistantDisplayName(state.persona.name)
    val cards = remember(state.diary, session.timezone) { diaryCards(state.diary, session.time.zone) }

    ContentWidth {
        Box(Modifier.fillMaxSize()) {
            // 上半屏暖色渐变，只铺到头像底部就淡出：名字和副标题落在全局背景上，浅色 / 深色模式都用主题墨色、对比度够
            Box(
                Modifier.fillMaxWidth().height(330.dp).background(
                    Brush.verticalGradient(listOf(Color(0xFFEE6F63), Color(0xFFF59A8B), Color(0x00F6DFC8))),
                ),
            )
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 200.dp)) {
                Box(Modifier.fillMaxWidth().statusBarsPadding().padding(top = Spacing.sm, end = Spacing.page)) {
                    if (state.canEdit) {
                        RoundIconButton(Icons.Rounded.Edit, "改名字和风格", { editing = true }, Modifier.align(Alignment.TopEnd))
                    }
                }
                Column(Modifier.fillMaxWidth().padding(top = Spacing.sm), horizontalAlignment = Alignment.CenterHorizontally) {
                    PersonaAvatar(name, state.persona.style, size = 200.dp)
                    Spacer(Modifier.height(Spacing.sm))
                    // 名字和副标题落在渐变淡出的位置（浅粉底）：白字对比度只有约 1.6:1，改用主题墨色（深色模式下自动变浅）
                    Text(name, style = MaterialTheme.typography.displaySmall.copy(fontWeight = FontWeight.Normal, fontSize = 34.sp), color = g.ink)
                    // 「已陪伴 N 天」只是数字、没有可做的事，去掉（价值闸：不显示没有行动价值的信息）；
                    // 风格并进同一行（单独一行「简约」两个字像掉出来的标签）
                    Text(
                        "${companionLine(state.since, session.memberName)} · ${styleLabel(state.persona.style)}风格",
                        style = MaterialTheme.typography.bodyMedium,
                        color = g.inkSoft,
                    )
                }
                Spacer(Modifier.height(Spacing.lg))

                // 日记
                if (cards.isNotEmpty()) {
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = Spacing.page),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                    ) {
                        cards.forEach { c -> DiaryTile(c, onClick = onOpenReviews) }
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(top = Spacing.sm).clip(GlassShape.Pill),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(onClick = onOpenReviews, color = Color.Transparent) {
                            Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("查看所有日记", style = MaterialTheme.typography.labelLarge, color = g.ink)
                                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = g.inkSoft, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                } else {
                    Surface(
                        shape = GlassShape.Card,
                        color = g.card,
                        border = BorderStroke(1.dp, g.cardStroke),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page),
                    ) {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("还没有日记", style = MaterialTheme.typography.titleMedium, color = g.ink)
                            Text("每天晚上、每周日，$name 会把这一天 / 这一周的事写成日记放在这里。", style = MaterialTheme.typography.bodyMedium, color = g.inkSoft)
                        }
                    }
                }

                Spacer(Modifier.height(Spacing.md))
                EntryRow(Icons.Rounded.Face, "管家眼中的我", "它对你的了解，说得不对可以改", onOpenTraits)
                EntryRow(Icons.Rounded.Lightbulb, "发现与决策", "它发现的问题、等你拍板的事", onOpenMind)
                EntryRow(Icons.Rounded.History, "复盘", "每日 / 每周 / 每月和每件事", onOpenReviews)
                EntryRow(Icons.Rounded.Shield, "权限中心", "一键授予全部手机权限", onOpenPermissions)
                EntryRow(Icons.Rounded.Settings, "设置", "智能体、隐私、通知、外观", onOpenSettings)

                // E1-11：送达健康卡——"不漏"必须是主人能看见的数字
                Spacer(Modifier.height(Spacing.md))
                DeliveryHealthCard(state)

                state.message?.let {
                    Text(it, style = MaterialTheme.typography.labelMedium, color = g.accent, modifier = Modifier.padding(horizontal = Spacing.page, vertical = Spacing.xs))
                }
            }
        }
    }

    if (editing) {
        PersonaEditor(state.persona, onDismiss = { editing = false }, onSave = {
            editing = false
            viewModel.save(it)
        })
    }
}

/** 一张日记卡：日期小方块（MON / 5）+ 标题 + 摘要。 */
@Composable
private fun DiaryTile(c: DiaryCard, onClick: () -> Unit) {
    val g = HearthTheme.glass
    Surface(
        onClick = onClick,
        shape = GlassShape.Card,
        color = g.card,
        border = BorderStroke(1.dp, g.cardStroke),
        modifier = Modifier.width(250.dp).heightIn(min = 190.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // 日历小方块
            Column(
                Modifier.width(44.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp)).background(g.cardStrong),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    c.weekday,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    modifier = Modifier.fillMaxWidth().background(Color(0xFF6B8FC2)).padding(vertical = 2.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                Text("${c.day}", style = MaterialTheme.typography.titleMedium, color = g.ink, modifier = Modifier.padding(vertical = 4.dp))
            }
            Text(c.title, style = MaterialTheme.typography.titleSmall.copy(fontSize = 16.sp), color = g.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(c.summary, style = MaterialTheme.typography.bodySmall, color = g.inkSoft, maxLines = 5, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun EntryRow(icon: ImageVector, title: String, body: String, onClick: () -> Unit) {
    val g = HearthTheme.glass
    Surface(
        onClick = onClick,
        shape = GlassShape.Tile,
        color = g.card,
        border = BorderStroke(1.dp, g.cardStroke),
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = 4.dp),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(icon, null, tint = g.accent, modifier = Modifier.size(24.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = g.ink)
                Text(body, style = MaterialTheme.typography.bodySmall, color = g.inkSoft)
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = g.inkSoft, modifier = Modifier.size(18.dp))
        }
    }
}

/** 改名字和风格（实时预览头像）。 */
@Composable
private fun PersonaEditor(current: Persona, onDismiss: () -> Unit, onSave: (Persona) -> Unit) {
    var name by remember { mutableStateOf(current.name) }
    var style by remember { mutableStateOf(current.style) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("我的管家") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm), horizontalAlignment = Alignment.CenterHorizontally) {
                PersonaAvatar(assistantDisplayName(name), style, size = 96.dp)
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(12) },
                    label = { Text("名字") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ASSISTANT_STYLES.forEach { s ->
                        FilterChip(selected = style == s, onClick = { style = s }, label = { Text(styleLabel(s)) })
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(current.copy(name = assistantDisplayName(name), style = style)) }, enabled = name.isNotBlank()) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/** 送达健康卡（E1-11）：p95、精确闹钟、电池白名单、值班四项，一目了然。 */
@Composable
private fun DeliveryHealthCard(state: AgentHomeUiState) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val exactAlarms = remember {
        runCatching {
            android.os.Build.VERSION.SDK_INT < 31 ||
                context.getSystemService(android.app.AlarmManager::class.java)?.canScheduleExactAlarms() == true
        }.getOrDefault(false)
    }
    val batteryOk = remember {
        runCatching {
            context.getSystemService(android.os.PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true
        }.getOrDefault(true)
    }
    val rows = remember(state.delivery, state.onDuty, exactAlarms, batteryOk) {
        deliveryHealth(state.delivery?.p95Ms, state.delivery?.samples ?: 0, exactAlarms, batteryOk, state.onDuty)
    }
    val g = HearthTheme.glass
    Surface(
        shape = GlassShape.Card,
        color = g.card,
        border = BorderStroke(1.dp, g.cardStroke),
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("提醒能不能准时送到", style = MaterialTheme.typography.titleMedium, color = g.ink)
            rows.forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(row.label, style = MaterialTheme.typography.bodyMedium, color = g.inkSoft)
                    Text(
                        row.value,
                        style = MaterialTheme.typography.labelLarge,
                        color = when (row.ok) {
                            true -> g.accent
                            false -> Color(0xFFCf4d3d)
                            null -> g.inkSoft
                        },
                    )
                }
            }
        }
    }
}
