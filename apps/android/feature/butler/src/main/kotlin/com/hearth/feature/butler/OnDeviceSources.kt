package com.hearth.feature.butler

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.brain.BrainJobs
import com.hearth.core.data.brain.ValueMetrics
import com.hearth.core.data.brain.ValueSnapshot
import com.hearth.core.data.ondevice.OnDevicePrefs
import com.hearth.core.data.ondevice.OnDeviceSettings
import com.hearth.core.data.security.TokenCipher
import com.hearth.core.designsystem.component.ButtonStyle
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.theme.Spacing
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 管家的"信息来源"和"价值看板"（ODA M4 / M8）：
 * 邮件、相册、全量通知、家里优先、难题升级；以及三个北极星指标和各后台任务的手动运行（验收用）。
 */
@HiltViewModel
class SourcesViewModel @Inject constructor(
    private val prefs: OnDevicePrefs,
    private val cipher: TokenCipher,
    private val jobs: BrainJobs,
    private val metrics: ValueMetrics,
) : ViewModel() {
    val settings: StateFlow<OnDeviceSettings> = prefs.settings.stateIn(viewModelScope, SharingStarted.Eagerly, OnDeviceSettings())
    private val _snap = MutableStateFlow<ValueSnapshot?>(null)
    val snap: StateFlow<ValueSnapshot?> = _snap.asStateFlow()
    private val _msg = MutableStateFlow<String?>(null)
    val msg: StateFlow<String?> = _msg.asStateFlow()
    private val _running = MutableStateFlow<String?>(null)
    val running: StateFlow<String?> = _running.asStateFlow()

    fun blocked(): Int = metrics.egressBlocked()
    fun refresh() = viewModelScope.launch { _snap.value = runCatching { metrics.snapshot() }.getOrNull() }
    fun consume() { _msg.value = null }
    fun setHomeFirst(v: Boolean) = viewModelScope.launch { prefs.setHomeFirst(v) }
    fun setAlbum(v: Boolean) = viewModelScope.launch { prefs.setAlbumScan(v) }
    fun setAlbumDays(d: Int) = viewModelScope.launch { prefs.setAlbumDays(d) }
    fun setAllNotifications(v: Boolean) = viewModelScope.launch { prefs.setAllNotifications(v) }
    fun setAutoEscalate(v: Boolean) = viewModelScope.launch { prefs.setAutoEscalate(v) }
    fun setCloudPrivate(v: Boolean) = viewModelScope.launch { prefs.setCloudPrivate(v) }
    fun saveMail(host: String, user: String, pass: String) = viewModelScope.launch {
        prefs.setMail(host, user, pass.takeIf { it.isNotBlank() }?.let(cipher::encrypt))
        _msg.value = "邮箱已保存（授权码加密存放）"
    }
    fun clearMail() = viewModelScope.launch { prefs.clearMail(); _msg.value = "邮箱设置已清除" }
    fun run(job: String) = viewModelScope.launch {
        _running.value = job
        _msg.value = runCatching { jobs.run(job) }.getOrElse { it.message ?: "失败" }
        _running.value = null
        refresh()
    }
}

private fun pct(v: Double?) = v?.let { "${(it * 100).toInt()}%" } ?: "暂无数据"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OnDeviceSourcesSection(vm: SourcesViewModel = hiltViewModel()) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val snap by vm.snap.collectAsStateWithLifecycle()
    val msg by vm.msg.collectAsStateWithLifecycle()
    val running by vm.running.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    var host by remember(s.mailHost) { mutableStateOf(s.mailHost) }
    var user by remember(s.mailUser) { mutableStateOf(s.mailUser) }
    var pass by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { vm.refresh() }
    LaunchedEffect(msg) {
        if (msg != null) {
            android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
            vm.consume()
        }
    }

    HearthCard {
        Text("价值看板", style = MaterialTheme.typography.titleSmall)
        Text(
            "管家有没有真的帮上忙，看这三个数。数字由程序按记录统计，不是模型估的。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val sn = snap
        if (sn == null) Text("统计中…", style = MaterialTheme.typography.bodySmall) else {
            Text("① 错过截止：近 30 天 ${sn.v1Missed}/${sn.v1Total}" + (sn.baselineV1?.let { "（使用前基线 ${pct(it)}）" } ?: ""), style = MaterialTheme.typography.bodyMedium)
            Text("② 日记行动率：${pct(sn.v2Rate)}（${sn.v2Total} 件打算）" + (sn.baselineV2?.let { "，使用前 ${pct(it)}" } ?: ""), style = MaterialTheme.typography.bodyMedium)
            Text("③ 没用的信息：${pct(sn.v3Ratio)}（${sn.feedbackTotal} 条反馈）", style = MaterialTheme.typography.bodyMedium)
            Text("今天已推送 ${sn.pushesToday}/5 条，待你确认 ${sn.pendingCount} 件", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text("立即运行（验收用）", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = Spacing.sm))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            listOf(
                "morningBrief" to "早间简报", "eveningReview" to "晚间复盘", "weeklyReview" to "周复盘", "deadlineScan" to "截止扫描",
                "insightScan" to "洞察扫描", "extract" to "抽取队列", "baseline" to "算基线", "valueReview" to "价值复核",
            ).forEach { (id, label) ->
                HearthButton(label, onClick = { vm.run(id) }, style = ButtonStyle.Outlined, enabled = running == null, loading = running == id)
            }
        }
    }

    HearthCard {
        Text("信息来源", style = MaterialTheme.typography.titleSmall)
        ToggleRow("全量通知", "默认只收银行、快递、出行等；打开后除系统类外都收，营销噪音自动过滤", s.allNotifications, vm::setAllNotifications)
        ToggleRow("相册扫描", "只读最近新增的图，识别出带文字的单据、截图才留下；风景和自拍直接略过", s.albumScan, vm::setAlbum)
        if (s.albumScan) {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                listOf(1, 3, 7, 30).forEach { d -> FilterChip(selected = s.albumDays == d, onClick = { vm.setAlbumDays(d) }, label = { Text("近 $d 天") }) }
            }
        }
        ToggleRow("家里优先", "联网且在家时，先把信息交给家里的管家处理；断网自动回到本机", s.homeFirst, vm::setHomeFirst)
        ToggleRow("难题交给云端", "本机答不好的难题，打码后问云端模型，不用每次确认（需先配好云端）", s.autoEscalate, vm::setAutoEscalate)
        Text("邮箱（只读）", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = Spacing.sm))
        Text("用 IMAP 授权码，不是登录密码。只读最近几天的邮件，不删、不发、不标已读。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(host, { host = it }, label = { Text("IMAP 服务器，如 imap.qq.com") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(user, { user = it }, label = { Text("邮箱账号") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            pass, { pass = it }, label = { Text(if (s.mailHasPass) "授权码（已保存，留空不改）" else "授权码") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            HearthButton("保存", onClick = { vm.saveMail(host, user, pass); pass = "" }, style = ButtonStyle.Outlined, enabled = host.isNotBlank() && user.isNotBlank())
            HearthButton("立即收取", onClick = { vm.run("mailPoll") }, style = ButtonStyle.Outlined, enabled = running == null && s.mailHasPass, loading = running == "mailPoll")
            HearthButton("清除", onClick = vm::clearMail, style = ButtonStyle.Outlined)
        }
    }

    HearthCard {
        Text("隐私与安全", style = MaterialTheme.typography.titleSmall)
        Text("本机数据库已加密（SQLCipher，密钥由系统保险库保护）。", style = MaterialTheme.typography.bodySmall)
        ToggleRow(
            "云端大脑可读私密资料",
            "打开后，问日记、短信时会把相关片段（打码后）发给云端模型，回答才完整；关闭时云端只看标为“家庭”的资料",
            s.cloudPrivate, vm::setCloudPrivate,
        )
        val blocked = vm.blocked()
        Text(
            if (s.brain == com.hearth.core.data.ondevice.BRAIN_HOME) "当前大脑是「家里」，不限制出网。"
            else "端侧模式只放行回环与你放行的主机；已拦截的出网尝试 $blocked 次。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ToggleRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
