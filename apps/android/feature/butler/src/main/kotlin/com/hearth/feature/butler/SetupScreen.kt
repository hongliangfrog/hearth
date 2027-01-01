package com.hearth.feature.butler

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hearth.core.designsystem.component.ButtonStyle
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.Goal
import com.hearth.core.model.GoalTier
import com.hearth.core.model.OnboardingStep
import com.hearth.core.signals.SignalAccess

/**
 * 管家入职（docs/BUTLER_VISION.md 第 10 章）：三步，每步都可以跳过、以后再改。
 * ① 家里的基本情况 → ② 确认重点目标 → ③ 按目标开启信息来源（逐项说明“为什么需要”）。
 */
@Composable
fun SetupRoute(onBack: () -> Unit, onDone: () -> Unit, viewModel: SetupViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) {
        viewModel.eventFlow.collect { e ->
            when (e) {
                is SetupEvent.Message -> snackbar.showSnackbar(e.text)
                SetupEvent.Finished -> onDone()
            }
        }
    }
    val canStepBack = state.step == OnboardingStep.Goals || state.step == OnboardingStep.Permissions
    BackHandler(enabled = canStepBack) { viewModel.back() }

    Scaffold(
        topBar = { HearthTopBar(stepTitle(state.step), onBack = if (canStepBack) viewModel::back else onBack) },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = { SetupBottomBar(state, viewModel) },
    ) { padding ->
        if (state.loading) {
            SkeletonList(Modifier.padding(padding))
            return@Scaffold
        }
        Column(Modifier.padding(padding).fillMaxSize()) {
            LinearProgressIndicator(
                progress = { (state.step.ordinal + 1) / 3f },
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page),
            )
            AnimatedContent(
                targetState = state.step,
                transitionSpec = {
                    val forward = targetState.ordinal > initialState.ordinal
                    (slideInHorizontally(tween(280)) { if (forward) it / 4 else -it / 4 } + fadeIn(tween(280)))
                        .togetherWith(slideOutHorizontally(tween(200)) { if (forward) -it / 4 else it / 4 } + fadeOut(tween(200)))
                },
                label = "setup-step",
            ) { step ->
                when (step) {
                    OnboardingStep.Profile, OnboardingStep.Done -> ProfileStep(state, viewModel::answer)
                    OnboardingStep.Goals -> GoalsStep(state, viewModel::toggleFocus)
                    OnboardingStep.Permissions -> PermissionsStep(state, viewModel)
                }
            }
        }
    }
}

private fun stepTitle(s: OnboardingStep) = when (s) {
    OnboardingStep.Profile, OnboardingStep.Done -> "家里的情况"
    OnboardingStep.Goals -> "先盯哪几件事"
    OnboardingStep.Permissions -> "需要看到的信息"
}

@Composable
private fun SetupBottomBar(state: SetupUiState, vm: SetupViewModel) {
    Surface(color = MaterialTheme.colorScheme.surface) {
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = Spacing.page, vertical = Spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            when (state.step) {
                OnboardingStep.Profile, OnboardingStep.Done ->
                    HearthButton("下一步", vm::saveProfile, Modifier.weight(1f), loading = state.saving)
                OnboardingStep.Goals ->
                    HearthButton("就这些", vm::confirmGoals, Modifier.weight(1f), loading = state.saving)
                OnboardingStep.Permissions ->
                    HearthButton("开始工作", vm::finish, Modifier.weight(1f), loading = state.saving)
            }
        }
    }
}

// ---------------- ① 家里的情况 ----------------

@Composable
private fun ProfileStep(state: SetupUiState, onAnswer: (ProfileQuestion, String) -> Unit) {
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = Spacing.page, vertical = Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        item {
            Intro("像跟新来的管家交代一样，简单说说家里的情况。不想填的空着就行，以后在对话里随时补充。所有内容只存在家里的 Hearth 上。")
        }
        var lastCategory: String? = null
        PROFILE_QUESTIONS.forEach { q ->
            if (q.category != lastCategory) {
                val c = q.category
                item(key = "c-$c") {
                    Text(c, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = Spacing.xs))
                }
                lastCategory = c
            }
            item(key = "${q.category}/${q.key}") {
                OutlinedTextField(
                    value = state.answers["${q.category}/${q.key}"].orEmpty(),
                    onValueChange = { onAnswer(q, it.take(500)) },
                    label = { Text(q.key) },
                    placeholder = { Text(q.hint) },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 1,
                    maxLines = 4,
                )
            }
        }
    }
}

// ---------------- ② 重点目标 ----------------

@Composable
private fun GoalsStep(state: SetupUiState, onToggle: (Goal) -> Unit) {
    val candidates = state.goals.filter { it.missing.isEmpty() }
    val focus = candidates.count { it.effectiveTier == GoalTier.Focus }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = Spacing.page, vertical = Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        item {
            Intro("管家一开始只主动推进少数几件事，做好了再加。选 3–${state.maxFocus} 个最在意的（已选 $focus 个）。其余目标会“守望”：有异常才提醒你。")
        }
        items(candidates, key = { it.id }) { g ->
            val selected = g.effectiveTier == GoalTier.Focus
            HearthCard(
                onClick = { onToggle(g) },
                color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.semantics {
                    role = Role.Checkbox
                    stateDescription = if (selected) "已选为重点" else "未选"
                },
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Icon(
                        if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.Flag,
                        null,
                        tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Column(Modifier.weight(1f)) {
                        Text(g.title, style = MaterialTheme.typography.titleSmall)
                        g.does.firstOrNull()?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        val dormant = state.goals.count { it.missing.isNotEmpty() }
        if (dormant > 0) {
            item {
                Text(
                    "另有 $dormant 个目标需要的能力还没达标（例如识别作业照片），先休眠，能力提升后会提醒你唤醒。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = Spacing.sm),
                )
            }
        }
    }
}

// ---------------- ③ 信息来源 ----------------

@Composable
private fun PermissionsStep(state: SetupUiState, vm: SetupViewModel) {
    val context = LocalContext.current
    // 从系统设置返回时刷新授权状态
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        tick++
        onPauseOrDispose { }
    }
    val smsGranted = remember(tick) { granted(context, Manifest.permission.RECEIVE_SMS) && granted(context, Manifest.permission.READ_SMS) }
    val notifGranted = remember(tick) { SignalAccess.notificationListenerEnabled(context) }
    val locationGranted = remember(tick) { granted(context, Manifest.permission.ACCESS_FINE_LOCATION) }
    val calendarGranted = remember(tick) { granted(context, Manifest.permission.READ_CALENDAR) }
    val calendarLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        tick++
        if (ok) vm.syncCalendarNow()
    }

    val smsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        tick++
        if (r.values.all { it }) vm.backfillSms()
    }
    // Android 12+ 要求精确定位与大致定位一起申请
    val locationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        tick++
        if (r[Manifest.permission.ACCESS_FINE_LOCATION] == true) vm.useCurrentWifiAsHome()
    }
    val needs = state.sources.associateBy { it.id }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = Spacing.page, vertical = Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        item {
            Intro("管家只能处理它看得到的事。下面每一项都写明了是哪些目标需要它。验证码和聊天内容在手机上就会被丢弃，不会传出去。")
        }
        item {
            SourceCard(
                icon = Icons.Rounded.Sms,
                title = "短信",
                body = "识别信用卡账单、快递取件码、火车机票、挂号预约、银行动账。" +
                    (state.backfilled?.let { " 已导入近 30 天 $it 条服务短信。" } ?: ""),
                goals = needs["sms"]?.goals.orEmpty(),
                granted = smsGranted,
                actionLabel = "允许",
                onAction = { smsLauncher.launch(arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS)) },
            )
        }
        item {
            SourceCard(
                icon = Icons.Rounded.CalendarMonth,
                title = "日历",
                body = "只读：同步未来 30 天日程的标题、地点和时间，用来提醒冲突、在早安简报里说今天的安排。不会改你的日历。",
                goals = needs["calendar"]?.goals.orEmpty(),
                granted = calendarGranted,
                actionLabel = "允许",
                onAction = { calendarLauncher.launch(Manifest.permission.READ_CALENDAR) },
            )
        }
        item {
            SourceCard(
                icon = Icons.Rounded.Notifications,
                title = "通知使用权",
                body = "只读取银行、快递、出行、缴费等 App 的通知；微信、QQ 等聊天通知不读取。需要在系统设置里打开。",
                goals = needs["notification"]?.goals.orEmpty(),
                granted = notifGranted,
                actionLabel = "去打开",
                onAction = { context.startActivity(SignalAccess.notificationListenerSettings(context)) },
            )
        }
        item {
            SourceCard(
                icon = if (state.homeWifi != null) Icons.Rounded.Home else Icons.Rounded.Wifi,
                title = "到家离家",
                body = state.homeWifi?.let { "家里的 Wi-Fi：$it。连上即视为到家，用于“到家时提醒取快递”等。" }
                    ?: "连上家里的 Wi-Fi 视为到家，不使用 GPS。读取 Wi-Fi 名称需要位置权限（系统要求）。",
                goals = needs["location"]?.goals.orEmpty(),
                granted = locationGranted && state.homeWifi != null,
                actionLabel = if (locationGranted) "用当前 Wi-Fi" else "允许",
                onAction = {
                    if (locationGranted) {
                        vm.useCurrentWifiAsHome()
                    } else {
                        locationLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    }
                },
            )
        }
        val later = state.sources.filterNot { it.id in setOf("sms", "notification", "location", "calendar", "manual", "share") }
        if (later.isNotEmpty()) {
            item {
                Text(
                    "以后会用到：" + later.joinToString("、") { sourceLabel(it.id) } + "。等对应能力上线时再询问你。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SourceCard(
    icon: ImageVector,
    title: String,
    body: String,
    goals: List<String>,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    val s = HearthTheme.semantic
    HearthCard {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 2.dp).size(22.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(title, style = MaterialTheme.typography.titleSmall)
                    if (granted) Tag("已开启", icon = Icons.Rounded.CheckCircle, container = s.safeContainer, content = s.safe)
                }
                Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (goals.isNotEmpty()) {
                    Text("用于：" + goals.joinToString("、"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
        if (!granted) {
            HearthButton(actionLabel, onAction, Modifier.padding(top = Spacing.xs).align(Alignment.End), style = ButtonStyle.Tonal)
        }
    }
}

@Composable
private fun Intro(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = Spacing.xs))
}

private fun granted(context: Context, permission: String) =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
