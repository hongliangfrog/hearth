package com.hearth.feature.butler

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.knowledge.JournalPackImporter
import com.hearth.core.data.knowledge.KnowledgeStats
import com.hearth.core.data.knowledge.LocalKnowledge
import com.hearth.core.data.ondevice.LocalLlmServer
import com.hearth.core.data.ondevice.MODEL_PACKS
import com.hearth.core.data.ondevice.ModelPackStore
import com.hearth.core.data.ondevice.OnDevicePrefs
import com.hearth.core.data.ondevice.OnDeviceSettings
import com.hearth.core.data.ondevice.PacksState
import com.hearth.core.data.ondevice.ServerStatus
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.ButtonStyle
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.signals.device.HearthAccessibilityService
import com.hearth.core.signals.device.ScreenGuard
import com.hearth.core.signals.device.ScreenMemory
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/*
 * 「端侧管家」设置（ONDEVICE_TODO P1-6/P1-11、P3-11、S1-1/S1-7/S1-9）：
 * 模型包下载 / 导入 / 2B·4B 切换与测速、日记包导入、屏幕记忆开关 + 白名单 + 暂停 + 原图开关。
 */
data class LauncherApp(val pkg: String, val label: String, val recommended: Boolean, val blocked: Boolean)

@HiltViewModel
class OnDeviceViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val prefs: OnDevicePrefs,
    private val packs: ModelPackStore,
    private val server: LocalLlmServer,
    private val knowledge: LocalKnowledge,
    private val journal: JournalPackImporter,
    private val screen: ScreenMemory,
    private val cloud: com.hearth.core.data.agent.CloudModelStore,
    private val session: com.hearth.core.data.session.SessionStore,
) : ViewModel() {
    val settings: StateFlow<OnDeviceSettings> = prefs.settings.stateIn(viewModelScope, SharingStarted.Eagerly, OnDeviceSettings())
    val packState: StateFlow<PacksState> = packs.state
    val status: StateFlow<ServerStatus> = server.status
    val stats: StateFlow<KnowledgeStats> = knowledge.stats
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()
    private val _apps = MutableStateFlow<List<LauncherApp>>(emptyList())
    val apps: StateFlow<List<LauncherApp>> = _apps.asStateFlow()
    val supported get() = server.supported
    val importPath get() = packs.importDir?.absolutePath.orEmpty()
    val journalPath get() = journal.dir?.absolutePath.orEmpty()

    init {
        packs.refresh()
        viewModelScope.launch { knowledge.refreshStats() }
    }

    /** 切换大脑：本机 / 云端（数据都在手机）/ 家里（整个 App 改连家里的 Hearth）。 */
    fun setBrain(b: String) = viewModelScope.launch {
        when (b) {
            com.hearth.core.data.ondevice.BRAIN_DEVICE -> if (!packState.value.ready(MODEL_PACKS.first { it.id == settings.value.chatPack })) {
                _message.value = "先下载或导入下面的模型，再选本机大脑"
                return@launch
            }
            com.hearth.core.data.ondevice.BRAIN_CLOUD -> if (!cloud.current().usable) {
                _message.value = "先在本页下方「云端模型」里填好地址、模型名和 Key"
                return@launch
            }
            com.hearth.core.data.ondevice.BRAIN_HOME -> if (!session.homePaired()) _message.value = "还没配对家里的 Hearth，接下来进入配对页"
        }
        prefs.setBrain(b)
        if (b != com.hearth.core.data.ondevice.BRAIN_DEVICE) server.stopAll()
    }

    fun choosePack(id: String) = viewModelScope.launch {
        prefs.setChatPack(id)
        server.stopAll()
    }

    fun download(id: String) = viewModelScope.launch {
        val p = MODEL_PACKS.first { it.id == id }
        packs.download(p).onSuccess { _message.value = "${p.label} 下载完成" }.onFailure { _message.value = it.message }
    }

    fun importModels() = viewModelScope.launch {
        packs.importFromExternal().onSuccess { _message.value = if (it == 0) "导入目录里没有可用的模型文件" else "导入了 $it 个模型文件" }
            .onFailure { _message.value = it.message }
    }

    fun bench() = viewModelScope.launch {
        _message.value = "测速中…（首次需要加载模型）"
        runCatching { server.bench(settings.value.chatPack) }
            .onSuccess { (ms, tps) -> _message.value = "首字 ${ms}ms，生成 ${"%.1f".format(tps)} 字/秒" }
            .onFailure { _message.value = it.message ?: "测速失败" }
    }

    fun importJournal() = viewModelScope.launch {
        journal.import().onSuccess { _message.value = "日记包已导入：$it 段" }.onFailure { _message.value = it.message }
    }

    fun setScreen(v: Boolean) = viewModelScope.launch { prefs.setScreenMemory(v) }
    fun pause(hours: Int) = viewModelScope.launch {
        prefs.pauseScreen(if (hours == 0) 0 else System.currentTimeMillis() + hours * 3_600_000L)
    }
    fun setKeepRaw(v: Boolean, deleteExisting: Boolean = true) = viewModelScope.launch {
        prefs.setKeepRaw(v)
        if (!v && deleteExisting) screen.deleteAllRaw()
    }
    fun setRawDays(d: Int) = viewModelScope.launch { prefs.setRawDays(d) }
    fun clearScreen() = viewModelScope.launch {
        knowledge.deleteSource("screen")
        screen.deleteAllRaw()
        _message.value = "屏幕记忆已全部删除"
    }

    fun toggleApp(pkg: String) = viewModelScope.launch {
        val cur = settings.value.screenWhitelist
        prefs.setWhitelist(if (pkg in cur) cur - pkg else cur + pkg)
    }

    fun checkRecommended() = viewModelScope.launch {
        prefs.setWhitelist(settings.value.screenWhitelist + _apps.value.filter { it.recommended && !it.blocked }.map { it.pkg })
    }

    fun loadApps() = viewModelScope.launch {
        _apps.value = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            pm.queryIntentActivities(intent, 0)
                .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
                .distinctBy { it.first }
                .filter { it.first != context.packageName }
                .map { (pkg, label) -> LauncherApp(pkg, label, recommended(pkg, label), ScreenGuard.excluded(pkg)) }
                .sortedWith(compareByDescending<LauncherApp> { it.recommended }.thenBy { it.blocked }.thenBy { it.label })
        }
    }

    fun consumeMessage() { _message.value = null }

    fun accessibilityOn() = HearthAccessibilityService.enabled(context)

    fun rawCount() = screen.rawCount()

    private fun recommended(pkg: String, label: String): Boolean {
        val k = "$pkg $label".lowercase()
        return RECOMMEND.any { it in k }
    }

    private companion object {
        /** 推荐勾选（D-S1）：购物、外卖、快递、出行、日历、邮箱、挂号、缴费、学校。主人确认后才生效。 */
        val RECOMMEND = listOf(
            "taobao", "淘宝", "jingdong", "京东", "pinduoduo", "拼多多", "tmall", "天猫",
            "meituan", "美团", "ele.me", "饿了么", "sf-express", "顺丰", "cainiao", "菜鸟", "快递",
            "didi", "滴滴", "12306", "ctrip", "携程", "航旅", "高德", "amap",
            "calendar", "日历", "mail", "邮箱", "邮件",
            "挂号", "医院", "健康", "物业", "缴费", "国家电网", "掌上", "学习通", "钉钉", "班级", "家校", "作业",
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OnDeviceSection(vm: OnDeviceViewModel = hiltViewModel()) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val packs by vm.packState.collectAsStateWithLifecycle()
    val status by vm.status.collectAsStateWithLifecycle()
    val stats by vm.stats.collectAsStateWithLifecycle()
    val msg by vm.message.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var showApps by remember { mutableStateOf(false) }

    HearthCard {
        Text("端侧管家（千问 3.5，本机运行）", style = MaterialTheme.typography.titleMedium)
        Text(
            "打开后，对话由这台手机上的模型回答：能看图、能查日记和屏幕记忆、能设提醒和记笔记，数据不出手机。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!vm.supported) {
            Text("这个安装包不含端侧推理程序（只支持 arm64 手机）。", color = MaterialTheme.colorScheme.error)
            return@HearthCard
        }
        Text("大脑", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = Spacing.sm))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            listOf(
                com.hearth.core.data.ondevice.BRAIN_DEVICE to "本机模型",
                com.hearth.core.data.ondevice.BRAIN_CLOUD to "云端模型",
                com.hearth.core.data.ondevice.BRAIN_HOME to "家里的 Hearth",
            ).forEach { (id, label) -> FilterChip(selected = s.brain == id, onClick = { vm.setBrain(id) }, label = { Text(label) }) }
        }
        Text(
            when (s.brain) {
                com.hearth.core.data.ondevice.BRAIN_CLOUD -> "云端模型负责思考；提醒、笔记、对话记录、日记都存在手机上。回答时用到的资料会先打码再发给云端模型（可在下方「隐私与安全」里关闭私密资料），需要联网。"
                com.hearth.core.data.ondevice.BRAIN_HOME -> "整个 App 连家里的 Hearth：数据与智能体都在家里的主机上。"
                else -> "全部在这台手机上运行，断网也能用。"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            when (val st = status) {
                is ServerStatus.Running -> "运行中：${st.packId}"
                is ServerStatus.Starting -> "正在加载 ${st.packId}…"
                is ServerStatus.Failed -> "启动失败：${st.reason}"
                ServerStatus.Stopped -> "未加载（发消息时自动加载，空闲 10 分钟释放）"
            },
            style = MaterialTheme.typography.bodySmall,
        )
    }

    HearthCard {
        Text("模型", style = MaterialTheme.typography.titleSmall)
        MODEL_PACKS.forEach { p ->
            val ready = packs.ready(p)
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(selected = s.chatPack == p.id, onClick = { vm.choosePack(p.id) }, label = { Text(p.label) })
                    Text(if (ready) "  已就绪" else "  未下载", style = MaterialTheme.typography.bodySmall)
                }
                Text(p.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val progress = p.files.mapNotNull { packs.files[it.name]?.progress }.firstOrNull()
                if (packs.busy == p.id) LinearProgressIndicator(progress = { progress ?: 0f }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                if (!ready && packs.busy == null) {
                    HearthButton("下载（约 ${p.bytes / 1_000_000}MB，建议连 Wi-Fi）", onClick = { vm.download(p.id) }, style = ButtonStyle.Outlined)
                }
            }
        }
        Text("嵌入模型（检索用）：${if (packs.embedReady) "已就绪" else "随模型一起下载"}", style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            HearthButton("测速", onClick = vm::bench, style = ButtonStyle.Outlined, enabled = packs.busy == null)
            HearthButton("从电脑导入", onClick = vm::importModels, style = ButtonStyle.Outlined, enabled = packs.busy == null, loading = packs.busy == "import")
        }
        Text("电脑导入：adb push 模型文件到 ${vm.importPath}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        packs.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }

    HearthCard {
        Text("本机资料", style = MaterialTheme.typography.titleSmall)
        Text("日记 ${stats.journal} 段 · 屏幕记忆 ${stats.screen} 条 · 笔记 ${stats.notes} 条 · 待响提醒 ${stats.reminders} 个", style = MaterialTheme.typography.bodySmall)
        HearthButton("导入日记包", onClick = vm::importJournal, style = ButtonStyle.Outlined)
        Text("电脑上运行 export_journal_pack.py 后 adb push 到 ${vm.journalPath}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }

    HearthCard {
        Text("屏幕记忆", style = MaterialTheme.typography.titleSmall)
        Text(
            "只在你勾选的 App 里，页面停留时读取屏幕文字；有金额、日期、单号、截止等信息才记下。支付、银行、证券、密码类 App 永远不读。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("开启屏幕记忆", Modifier.weight(1f))
            Switch(checked = s.screenMemory, onCheckedChange = vm::setScreen)
        }
        if (!vm.accessibilityOn()) {
            Text("需要先在系统设置里打开 Hearth 的无障碍服务", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            HearthButton("去打开无障碍", onClick = {
                runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }, style = ButtonStyle.Outlined)
        }
        val paused = s.screenPausedUntil > System.currentTimeMillis()
        Text(
            if (paused) "已暂停到 ${java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA).format(java.util.Date(s.screenPausedUntil))}" else "白名单：${s.screenWhitelist.size} 个 App",
            style = MaterialTheme.typography.bodySmall,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            HearthButton("选择 App", onClick = { vm.loadApps(); showApps = true }, style = ButtonStyle.Outlined)
            if (paused) HearthButton("恢复", onClick = { vm.pause(0) }, style = ButtonStyle.Outlined)
            else HearthButton("暂停 1 小时", onClick = { vm.pause(1) }, style = ButtonStyle.Outlined)
            HearthButton("删除全部屏幕记忆", onClick = vm::clearScreen, style = ButtonStyle.Outlined)
        }
        Row(Modifier.fillMaxWidth().padding(top = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("保留原图")
                Text("默认关。打开后截图加密保存，到期自动删除（已存 ${vm.rawCount()} 张）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = s.keepRawImages, onCheckedChange = { vm.setKeepRaw(it) })
        }
        if (s.keepRawImages) {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                listOf(1, 7, 30).forEach { d -> FilterChip(selected = s.rawRetentionDays == d, onClick = { vm.setRawDays(d) }, label = { Text("$d 天") }) }
            }
        }
    }

    OnDeviceSourcesSection()
    if (showApps) AppPicker(vm, s.screenWhitelist) { showApps = false }

    LaunchedEffect(msg) {
        if (msg != null) {
            android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
            vm.consumeMessage()
        }
    }
}

@Composable
private fun AppPicker(vm: OnDeviceViewModel, selected: Set<String>, onDismiss: () -> Unit) {
    val apps by vm.apps.collectAsStateWithLifecycle()
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } },
        dismissButton = { TextButton(onClick = vm::checkRecommended) { Text("勾选推荐") } },
        title = { Text("屏幕记忆白名单") },
        text = {
            androidx.compose.foundation.lazy.LazyColumn {
                items(apps.size) { i ->
                    val a = apps[i]
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = !a.blocked, role = Role.Checkbox) { vm.toggleApp(a.pkg) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = a.pkg in selected && !a.blocked, onCheckedChange = null, enabled = !a.blocked)
                        Text(a.label, Modifier.weight(1f))
                        when {
                            a.blocked -> Tag("不采集")
                            a.recommended -> Tag("推荐")
                        }
                    }
                }
            }
        },
    )
}
