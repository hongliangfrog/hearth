package com.hearth.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForwardIos
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Face
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.hearth.core.data.prefs.ThemePreference
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.HearthShape
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.ProviderStatus
import com.hearth.core.model.Zone
import com.hearth.core.ui.LocalSessionUi
import com.hearth.core.ui.engineLabel
import com.hearth.core.ui.label
import kotlinx.serialization.Serializable

@Serializable
data object SettingsDestination

@Serializable
data object EgressDestination

fun NavGraphBuilder.settingsScreens(
    onBack: () -> Unit,
    onOpenEgress: () -> Unit,
    onOpenGoals: () -> Unit,
    onOpenButlerSetup: () -> Unit,
    onSignedOut: () -> Unit,
    onOpenDeviceAgent: () -> Unit = {},
    onOpenPhoneHarness: () -> Unit = {},
    onOpenFamily: () -> Unit = {},
    onOpenSteward: () -> Unit = {},
    onOpenUsage: () -> Unit = {},
    onOpenDevices: () -> Unit = {},
    onOpenPermissions: () -> Unit = {},
    onOpenTraits: () -> Unit = {},
    onOpenReviews: () -> Unit = {},
    onOpenMind: () -> Unit = {},
    onOpenUsageLog: () -> Unit = {},
    /** 在哪里办（docs/R05_PLAN.md W11.1） */
    onOpenEndpoint: () -> Unit = {},
    /** 放手档位（W11.5） */
    onOpenAutonomy: () -> Unit = {},
    /** 诊断（W11.4，设置页底部入口） */
    onOpenDiagnostics: () -> Unit = {},
    /** 手机上的 Hearth（W11.2，在 feature/butler） */
    onOpenTermux: () -> Unit = {},
) {
    composable<SettingsDestination> {
        SettingsRoute(
            onBack, onOpenEgress, onOpenGoals, onOpenButlerSetup, onSignedOut, onOpenDeviceAgent, onOpenPhoneHarness, onOpenFamily, onOpenSteward,
            onOpenUsage = onOpenUsage,
            onOpenDevices = onOpenDevices,
            onOpenPermissions = onOpenPermissions,
            onOpenTraits = onOpenTraits,
            onOpenReviews = onOpenReviews,
            onOpenMind = onOpenMind,
            onOpenUsageLog = onOpenUsageLog,
            onOpenEndpoint = onOpenEndpoint,
            onOpenAutonomy = onOpenAutonomy,
            onOpenDiagnostics = onOpenDiagnostics,
            onOpenTermux = onOpenTermux,
        )
    }
    composable<EgressDestination> { EgressRoute(onBack) }
    // 三个新页面各自注册自己的路由（同一模块，不重复写 composable）
    endpointScreen(onBack = onBack, onOpenTermux = onOpenTermux)
    autonomyScreen(onBack = onBack)
    diagnosticsScreen(onBack = onBack)
    familyScreen(onBack)
    accountScreens(onBack)
}

@Composable
fun SettingsRoute(
    onBack: () -> Unit,
    onOpenEgress: () -> Unit,
    onOpenGoals: () -> Unit,
    onOpenButlerSetup: () -> Unit,
    onSignedOut: () -> Unit,
    onOpenDeviceAgent: () -> Unit = {},
    onOpenPhoneHarness: () -> Unit = {},
    onOpenFamily: () -> Unit = {},
    onOpenSteward: () -> Unit = {},
    onOpenUsage: () -> Unit = {},
    onOpenDevices: () -> Unit = {},
    onOpenPermissions: () -> Unit = {},
    onOpenTraits: () -> Unit = {},
    onOpenReviews: () -> Unit = {},
    onOpenMind: () -> Unit = {},
    onOpenUsageLog: () -> Unit = {},
    onOpenEndpoint: () -> Unit = {},
    onOpenAutonomy: () -> Unit = {},
    onOpenDiagnostics: () -> Unit = {},
    onOpenTermux: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var confirmSignOut by remember { mutableStateOf(false) }
    var editingPersona by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    // 导出：系统“另存为”选择位置，不需要存储权限（R3.1）
    val context = LocalContext.current
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        viewModel.export { bytes ->
            withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("无法写入所选文件")
            }
        }
    }
    LaunchedEffect(viewModel) { viewModel.messageFlow.collect { snackbar.showSnackbar(it) } }
    val session = LocalSessionUi.current

    Scaffold(
        topBar = { HearthTopBar("设置", onBack = onBack) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(bottom = Spacing.xxl),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            item {
                ProfileCard(session.memberName, session.householdName, session.timezone, session.isAdmin)
            }

            // ---------- 你的管家（人设）----------
            state.server?.persona?.let { persona ->
                item { SectionHeader("你的管家", modifier = Modifier.padding(top = Spacing.lg)) }
                item {
                    Group {
                        PersonaRow(persona, enabled = session.isAdmin && !state.saving, onClick = { editingPersona = true })
                    }
                }
                if (editingPersona) {
                    item {
                        PersonaDialog(persona, onDismiss = { editingPersona = false }, onSave = {
                            editingPersona = false
                            viewModel.setPersona(it)
                        })
                    }
                }
            }

            // ---------- 智能体 ----------
            item { SectionHeader("智能体", modifier = Modifier.padding(top = Spacing.lg)) }
            item {
                Group {
                    if (state.engines.isEmpty()) {
                        Row(Modifier.padding(Spacing.md)) { Text("加载中…", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                    state.engines.forEachIndexed { i, e ->
                        if (i > 0) Divider()
                        val selected = state.server?.defaultEngine == e.id
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = selected,
                                    enabled = session.isAdmin && !state.saving,
                                    role = Role.RadioButton,
                                    onClick = { viewModel.setDefaultEngine(e.id) },
                                )
                                .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.SmartToy, null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.size(Spacing.md))
                            Column(Modifier.weight(1f)) {
                                Text(engineLabel(e.id), style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    if (e.health.ok) "运行正常" else "不可用${e.health.detail?.let { "：$it" } ?: ""}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (e.health.ok) HearthTheme.semantic.safe else MaterialTheme.colorScheme.error,
                                    maxLines = 2,
                                )
                            }
                            RadioButton(selected = selected, onClick = null, enabled = session.isAdmin)
                        }
                    }
                }
            }
            item { Hint("默认智能体只影响新对话，已有对话继续使用原来的智能体。" + if (!session.isAdmin) "需要管理员才能修改。" else "") }

            // ---------- 管家 ----------
            item { SectionHeader("管家", modifier = Modifier.padding(top = Spacing.lg)) }
            item {
                Group {
                    NavRow(Icons.Rounded.Flag, "家庭目标", "管家围绕哪些目标做事，重点与守望", onClick = onOpenGoals)
                    Divider()
                    NavRow(Icons.Rounded.AutoAwesome, "管家的感官与双手", "给管家开哪些信息和手机能力；看它最近在想什么", onClick = onOpenSteward)
                    Divider()
                    NavRow(Icons.Rounded.Shield, "权限中心", "一键授予全部手机权限，越全管家越懂你", onClick = onOpenPermissions)
                    Divider()
                    NavRow(Icons.Rounded.Face, "管家眼中的我", "它对你的了解，说得不对可以改", onClick = onOpenTraits)
                    Divider()
                    NavRow(Icons.Rounded.Lightbulb, "管家发现与决策", "它发现的问题、等你拍板的事", onClick = onOpenMind)
                    Divider()
                    NavRow(Icons.Rounded.History, "复盘", "每日 / 每周 / 每月和每件事的复盘与下一步", onClick = onOpenReviews)
                    Divider()
                    NavRow(Icons.Rounded.Visibility, "使用记录", "管家什么时候看了短信、位置、屏幕", onClick = onOpenUsageLog)
                    Divider()
                    // 家庭成员要家里的 Hearth 发邀请码；端侧模式（没有家里）不显示，免得点进去一片空
                    if (!session.onDevice) {
                        NavRow(Icons.Rounded.Home, "家庭成员", "邀请家人用自己的手机使用管家", onClick = onOpenFamily)
                        Divider()
                    }
                    NavRow(Icons.Rounded.AutoAwesome, "重新交代", "家里的情况、重点目标、信息来源", enabled = session.isAdmin, onClick = onOpenButlerSetup)
                    Divider()
                    NavRow(Icons.Rounded.Cloud, "大脑与模型", "换大脑（本机 / 云端 / 家里）、下载本机模型、日记检索与屏幕记忆", onClick = onOpenDeviceAgent)
                    Divider()
                    NavRow(Icons.Rounded.Memory, "手机上的 DeepSeek Harness", "在手机上运行完整的智能体（Termux），适合复杂任务", onClick = onOpenPhoneHarness)
                    Divider()
                    NavRow(Icons.Rounded.PhoneAndroid, "手机上的 Hearth", "Termux 里的本机服务：装没装、在不在跑、粘配对地址", onClick = onOpenTermux)
                }
            }

            // ---------- 管家偏好（docs/ENTERPRISE_ROUNDS.md R1）----------
            state.server?.let { server ->
                item { SectionHeader("管家偏好", modifier = Modifier.padding(top = Spacing.lg)) }
                item {
                    Group {
                        ButlerControls(
                            prefs = server.butlerPrefs,
                            pausedUntil = server.pausedUntil,
                            enabled = session.isAdmin && !state.saving,
                            onPrefs = viewModel::setButlerPrefs,
                            onPause = viewModel::pause,
                        )
                    }
                }
                if (!session.isAdmin) item { Hint("需要管理员才能修改。") }
            }

            // ---------- 隐私 ----------
            item { SectionHeader("隐私", modifier = Modifier.padding(top = Spacing.lg)) }
            item {
                Group {
                    NavRow(Icons.Rounded.Home, "在哪里办", "问题交给家里还是手机上的 Hearth；家庭数据能不能交给云端模型", onClick = onOpenEndpoint)
                    Divider()
                    // 放手档位、仅本地模式、我的设备、诊断都是家里 Hearth 的东西。端侧模式下它们只会显示
                    // 「每一件事都先问你」「家里连不上」这类和实际不符的话（2026-11-01 真机自测），所以不显示
                    if (!session.onDevice) {
                        NavRow(Icons.Rounded.Tune, "放手档位", "每一类事管家可以自己做到哪一步", onClick = onOpenAutonomy)
                        Divider()
                        SwitchRow(
                            icon = Icons.Rounded.CloudOff,
                            title = "仅本地模式",
                            body = "所有问题都只交给家里的模型处理，不使用云端",
                            checked = state.server?.localOnly == true,
                            enabled = session.isAdmin && state.server != null && !state.saving,
                            onChange = viewModel::setLocalOnly,
                        )
                        Divider()
                    }
                    NavRow(Icons.Rounded.Public, "出网记录", "查看哪些请求发到了云端", enabled = session.isAdmin, onClick = onOpenEgress)
                    Divider()
                    NavRow(Icons.Rounded.BarChart, "用量", "今天和本月的模型调用、token、云端占比", onClick = onOpenUsage)
                    if (!session.onDevice) {
                        Divider()
                        NavRow(Icons.Rounded.Devices, "我的设备", "已配对的手机；丢了或换了在这里移除", onClick = onOpenDevices)
                        Divider()
                        NavRow(Icons.Rounded.BugReport, "诊断", "现在谁在处理、引擎与模型、漏发与复制、性能与花费、最近 20 轮", onClick = onOpenDiagnostics)
                    }
                }
            }
            if (session.onDevice) {
                item { Hint("现在是手机上的管家：数据存在这台手机上，大脑在「大脑与模型」里选。家庭成员、我的设备、放手档位、诊断要配对家里的 Hearth 才有。") }
            }

            // ---------- 我的数据（R3）----------
            item { SectionHeader("我的数据", modifier = Modifier.padding(top = Spacing.lg)) }
            item {
                Group {
                    NavRow(
                        Icons.Rounded.Download,
                        if (state.exporting) "正在导出…" else "导出我的数据",
                        "记忆、提醒、事务、计划、账目、画像，保存为一个 JSON 文件",
                        enabled = !state.exporting,
                        onClick = { exportLauncher.launch("hearth-export-${java.time.LocalDate.now()}.json") },
                    )
                    Divider()
                    NavRow(
                        Icons.Rounded.DeleteSweep,
                        "清除管家的学习",
                        "清空观察记录、做事规矩和“眼中的我”；记忆和账目不受影响",
                        danger = true,
                        onClick = { confirmReset = true },
                    )
                }
            }

            // ---------- 模型 ----------
            if (state.providers.isNotEmpty()) {
                item { SectionHeader("模型来源", modifier = Modifier.padding(top = Spacing.lg)) }
                item {
                    Group {
                        state.providers.forEachIndexed { i, p ->
                            if (i > 0) Divider()
                            ProviderRow(p)
                        }
                    }
                }
            }

            // ---------- 安全 ----------
            item { SectionHeader("安全", modifier = Modifier.padding(top = Spacing.lg)) }
            item {
                Group {
                    SwitchRow(Icons.Rounded.Fingerprint, "应用锁", "离开超过 1 分钟后，需要指纹或密码解锁", state.local.appLock, onChange = viewModel::setAppLock)
                    Divider()
                    SwitchRow(Icons.Rounded.VisibilityOff, "隐藏预览", "最近任务中不显示内容，并禁止截屏", state.local.hidePreviews, onChange = viewModel::setHidePreviews)
                }
            }

            // ---------- 通知 ----------
            item { SectionHeader("通知", modifier = Modifier.padding(top = Spacing.lg)) }
            item {
                Group {
                    SwitchRow(Icons.Rounded.NotificationsActive, "本机提醒", "把提醒同步到手机，到点由系统准时提醒（离线也能响）", state.local.localReminders, onChange = viewModel::setLocalReminders)
                    Divider()
                    SwitchRow(Icons.Rounded.TaskAlt, "待确认通知", "有操作等你确认时提醒你（不显示具体内容）", state.local.confirmationAlerts, onChange = viewModel::setConfirmationAlerts)
                    Divider()
                    // 管家值班（docs/LEAP.md L3.3）：可见的前台服务，家里有新情况几秒内就到
                    SwitchRow(
                        Icons.Rounded.Bolt,
                        "管家值班",
                        "通知栏常驻一条，家里有新情况几秒内就告诉你；关闭后约 15 分钟同步一次",
                        state.local.onDuty,
                        onChange = { on ->
                            viewModel.setOnDuty(on)
                            if (on && !batteryExempt(context)) askBatteryExempt(context)
                        },
                    )
                    if (state.local.onDuty && !batteryExempt(context)) {
                        Divider()
                        NavRow(
                            Icons.Rounded.BatteryAlert,
                            "允许后台运行",
                            "系统可能会在省电时停掉值班。点这里把 Hearth 加入电池优化白名单",
                            onClick = { askBatteryExempt(context) },
                        )
                    }
                    // R08 P2：没有精确闹钟权限时，系统休眠期间提醒可能推迟十几分钟
                    if (state.local.localReminders && !exactAlarmAllowed(context)) {
                        Divider()
                        NavRow(
                            Icons.Rounded.Alarm,
                            "允许准时提醒",
                            "现在的提醒可能被系统推迟。点这里允许 Hearth 设置精确闹钟",
                            onClick = { askExactAlarm(context) },
                        )
                    }
                    // 荣耀 / 华为：不允许自启动时，开机和被清理后值班回不来（系统不提供检测接口，只给入口）
                    if (state.local.onDuty && isHonorOrHuawei()) {
                        Divider()
                        NavRow(
                            Icons.Rounded.PhoneAndroid,
                            "允许自启动",
                            "在手机管家的启动管理里把 Hearth 设为“手动管理”，并打开自启动、关联启动、后台活动",
                            onClick = { openAutostartSettings(context) },
                        )
                    }
                }
            }

            // ---------- 外观 ----------
            item { SectionHeader("外观", modifier = Modifier.padding(top = Spacing.lg)) }
            item {
                Group {
                    Row(Modifier.padding(Spacing.md), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.DarkMode, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.size(Spacing.md))
                        SingleChoiceSegmentedButtonRow(Modifier.weight(1f)) {
                            val options = listOf(ThemePreference.System to "跟随系统", ThemePreference.Light to "浅色", ThemePreference.Dark to "深色")
                            options.forEachIndexed { i, (value, label) ->
                                SegmentedButton(
                                    selected = state.local.theme == value,
                                    onClick = { viewModel.setTheme(value) },
                                    shape = SegmentedButtonDefaults.itemShape(i, options.size),
                                    label = { Text(label, maxLines = 1) },
                                )
                            }
                        }
                    }
                    Divider()
                    SwitchRow(Icons.Rounded.Palette, "壁纸取色", "使用系统壁纸的配色（Android 12 及以上）", state.local.dynamicColor, onChange = viewModel::setDynamicColor)
                }
            }

            // ---------- 连接 ----------
            item { SectionHeader("连接", modifier = Modifier.padding(top = Spacing.lg)) }
            item {
                Group {
                    Row(Modifier.padding(Spacing.md), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Home, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.size(Spacing.md))
                        Column(Modifier.weight(1f)) {
                            Text("服务器", style = MaterialTheme.typography.bodyLarge)
                            Text(session.serverUrl, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Divider()
                    NavRow(Icons.AutoMirrored.Rounded.Logout, "退出登录", "清除本机保存的令牌和缓存", danger = true, onClick = { confirmSignOut = true })
                }
            }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("清除管家的学习？") },
            text = { Text("管家会忘掉从短信、通知、截图里看到的内容，以及它总结的做事规矩和对你的画像，重新开始了解你。这一步不能撤销。记忆、提醒、事务、账目都保留。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    viewModel.resetSteward()
                }) { Text("清除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("取消") } },
        )
    }

    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text("退出登录？") },
            text = { Text("会清除这台手机上的令牌、提醒缓存和本机提醒。家里 Hearth 中的数据不受影响。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmSignOut = false
                    viewModel.signOut(onSignedOut)
                }) { Text("退出", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmSignOut = false }) { Text("取消") } },
        )
    }
}

/** 是否已在电池优化白名单（docs/LEAP.md L3.5）。 */
private fun batteryExempt(context: android.content.Context): Boolean =
    context.getSystemService(android.os.PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true

/**
 * 请主人把 Hearth 加入白名单：先用系统弹窗；部分国产 ROM 不支持该弹窗时打开电池优化列表。
 * 都失败时打开 App 详情页，主人可在“电池 / 后台运行”里手动允许。
 */
private fun askBatteryExempt(context: android.content.Context) {
    val pkg = android.net.Uri.parse("package:${context.packageName}")
    val attempts = listOf(
        android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg),
        android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg),
    )
    for (i in attempts) {
        if (runCatching { context.startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
    }
}

/** 能否设置精确闹钟（R08 P2）。Android 12 以下不需要授权；清单里有 USE_EXACT_ALARM 时通常直接为 true。 */
private fun exactAlarmAllowed(context: android.content.Context): Boolean =
    android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
        context.getSystemService(android.app.AlarmManager::class.java)?.canScheduleExactAlarms() == true

/** 打开“闹钟和提醒”授权页；打不开时退回应用详情页。 */
private fun askExactAlarm(context: android.content.Context) {
    val pkg = android.net.Uri.parse("package:${context.packageName}")
    val attempts = buildList {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            add(android.content.Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg))
        }
        add(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))
    }
    for (i in attempts) {
        if (runCatching { context.startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
    }
}

private fun isHonorOrHuawei(): Boolean =
    android.os.Build.MANUFACTURER.lowercase() in setOf("honor", "huawei")

/**
 * 打开手机管家的启动管理（荣耀拆分后包名为 com.hihonor.systemmanager，老机型为 com.huawei.systemmanager）。
 * 组件名来自公开资料，未在主人真机上验证；都打不开时退回应用详情页。
 */
private fun openAutostartSettings(context: android.content.Context) {
    val components = listOf(
        "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity",
    )
    val attempts = components.map { (pkg, cls) ->
        android.content.Intent().setComponent(android.content.ComponentName(pkg, cls))
    } + android.content.Intent(
        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        android.net.Uri.parse("package:${context.packageName}"),
    )
    for (i in attempts) {
        if (runCatching { context.startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
    }
}

@Composable
private fun ProfileCard(name: String, household: String, timezone: String, admin: Boolean) {
    Surface(
        shape = HearthShape.Card,
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = Spacing.xs),
    ) {
        Row(Modifier.padding(Spacing.card), verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = HearthShape.Chip, color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(52.dp)) {
                Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Text(name.take(1), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onPrimary)
                }
            }
            Spacer(Modifier.size(Spacing.md))
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onPrimaryContainer)
                Text("$household · $timezone", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            if (admin) Tag("管理员")
        }
    }
}

@Composable
private fun ProviderRow(p: ProviderStatus) {
    val s = HearthTheme.semantic
    val local = p.effectiveZone == Zone.Home || p.effectiveZone == Zone.Device
    Row(Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (local) Icons.Rounded.Home else Icons.Rounded.Public,
            null,
            tint = if (local) s.safe else s.cloud,
        )
        Spacer(Modifier.size(Spacing.md))
        Column(Modifier.weight(1f)) {
            Text(p.id, style = MaterialTheme.typography.bodyLarge)
            val status = when {
                p.overBudget -> "本月额度已用完"
                p.healthy == false -> "不可用${p.lastError?.let { "：$it" } ?: ""}"
                p.healthy == true -> "可用" + if (p.queue.waiting > 0) " · 排队 ${p.queue.waiting}" else ""
                else -> "未检测"
            }
            Text(
                "${p.effectiveZone.label()} · $status",
                style = MaterialTheme.typography.bodySmall,
                color = if (p.healthy == false || p.overBudget) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
            )
        }
        Icon(Icons.Rounded.Memory, null, tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(18.dp))
    }
}

@Composable
internal fun Group(content: @Composable () -> Unit) {
    Surface(
        shape = HearthShape.Card,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = androidx.compose.foundation.BorderStroke(1.dp, com.hearth.core.designsystem.theme.HearthTheme.glass.cardStroke),
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page),
    ) { Column { content() } }
}

// 分隔线从文字开始（行内边距 16 + 图标方块 36 + 间距 12）
@Composable
internal fun Divider() = HorizontalDivider(Modifier.padding(start = 64.dp), color = MaterialTheme.colorScheme.outlineVariant)

@Composable
internal fun Hint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = Spacing.page + Spacing.xs, vertical = Spacing.xxs),
    )
}

@Composable
internal fun SwitchRow(
    icon: ImageVector,
    title: String,
    body: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = Spacing.md, vertical = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        com.hearth.core.designsystem.component.IconTile(icon, com.hearth.core.designsystem.theme.Tone.Blue, size = 36.dp)
        Spacer(Modifier.size(Spacing.sm))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.size(Spacing.sm))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
internal fun NavRow(icon: ImageVector, title: String, body: String, enabled: Boolean = true, danger: Boolean = false, onClick: () -> Unit) {
    val color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    // 行本身透明：分组 Group 已经是玻璃底，再叠一层半透明会变深
    Surface(onClick = onClick, enabled = enabled, color = androidx.compose.ui.graphics.Color.Transparent) {
        Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            // 浅色图标方块，和智能体头像一个路子（2026-11-01 精装修）
            com.hearth.core.designsystem.component.IconTile(
                icon,
                if (danger) com.hearth.core.designsystem.theme.Tone.Red else com.hearth.core.designsystem.theme.Tone.Blue,
                size = 36.dp,
            )
            Spacer(Modifier.size(Spacing.sm))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, color = if (danger) color else MaterialTheme.colorScheme.onSurface)
                Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!danger) Icon(Icons.AutoMirrored.Rounded.ArrowForwardIos, null, tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(14.dp))
        }
    }
}
