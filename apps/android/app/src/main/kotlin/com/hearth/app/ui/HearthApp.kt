package com.hearth.app.ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.toRoute
import androidx.compose.ui.unit.dp
import com.hearth.core.designsystem.component.HearthBackdrop
import com.hearth.core.designsystem.component.Motion
import com.hearth.core.designsystem.component.ProvideWindowClass
import com.hearth.core.designsystem.component.LocalWindowClass
import com.hearth.core.ui.HomeNavigator
import com.hearth.core.ui.HomeSection
import com.hearth.core.ui.LocalAssistant
import com.hearth.core.ui.LocalDeviceMetrics
import com.hearth.core.ui.LocalDeviceSetup
import com.hearth.core.ui.LocalEndpoint
import com.hearth.feature.butler.AssistantDestination
import com.hearth.feature.butler.ButlerSetupDestination
import com.hearth.feature.butler.CaptureSheet
import com.hearth.feature.butler.DeviceAgentDestination
import com.hearth.feature.butler.FinanceDestination
import com.hearth.feature.butler.GoalsDestination
import com.hearth.feature.butler.ImageCaptureSheet
import com.hearth.feature.butler.JournalDestination
import com.hearth.feature.butler.MediaBatchSheet
import com.hearth.feature.butler.PhoneHarnessDestination
import com.hearth.feature.butler.TasksDestination
import com.hearth.feature.butler.TermuxDestination
import com.hearth.feature.butler.butlerScreens
import com.hearth.feature.chat.ChatsDestination
import com.hearth.feature.chat.chatsScreen
import com.hearth.feature.chat.conversationScreen
import com.hearth.feature.chat.newConversation
import com.hearth.feature.chat.openAdviceConversation
import com.hearth.feature.chat.openConversation
import com.hearth.feature.chat.openAgentThread
import com.hearth.feature.chat.teamScreens
import com.hearth.feature.advice.AdviceDestination
import com.hearth.feature.advice.adviceScreen
import com.hearth.feature.memory.MemoryDestination
import com.hearth.feature.memory.memoryScreen
import com.hearth.feature.reminders.RemindersDestination
import com.hearth.feature.settings.AutonomyDestination
import com.hearth.feature.settings.DiagnosticsDestination
import com.hearth.feature.settings.EndpointDestination
import com.hearth.feature.settings.EgressDestination
import com.hearth.feature.settings.SettingsDestination
import com.hearth.feature.settings.settingsScreens
import com.hearth.feature.today.ConfirmationsSheet
import com.hearth.feature.today.TodayDestination
import com.hearth.feature.today.todayScreen
import kotlinx.serialization.Serializable
import kotlin.reflect.KClass

/** 任务中心（底部导航第三个标签）：分段“任务 | 定时”。旧的提醒路由会落到这里的“定时”。 */
@Serializable
data class TasksHubDestination(val timers: Boolean = false)

/** 底部导航的五个一级页面（docs/UI_REDESIGN.md 第 3 章）。 */
private enum class TopLevel(
    val key: String,
    val routeClass: KClass<*>,
    val label: String,
    val icon: ImageVector,
    val avatar: Boolean = false,
) {
    Chats("chats", ChatsDestination::class, "聊天", Icons.Outlined.ChatBubbleOutline),
    Today("today", TodayDestination::class, "Today", Icons.Outlined.CalendarToday),
    Tasks("tasks", TasksHubDestination::class, "任务", Icons.Outlined.Checklist),
    Memory("memory", MemoryDestination::class, "我的", Icons.Outlined.AutoAwesome),
    // 智能体团队（docs/AGENT_TEAM_DESIGN.md 第 6 节）：原「助手」页从团队页进
    Team("team", com.hearth.feature.chat.TeamDestination::class, "团队", Icons.Outlined.Groups),
}

/**
 * 登录后的主界面（docs/UI_REDESIGN.md）：
 * 整屏渐变背景 → 导航图 → 底部悬浮的“输入胶囊 + 导航胶囊”（竖屏）或左侧悬浮竖条 + 底部输入条（宽屏）。
 * 功能模块之间不互相依赖，跨功能跳转都在这里连接。
 */
@Composable
fun HearthMainApp(
    nav: NavHostController,
    homeSections: Set<HomeSection>,
    onSignedOut: () -> Unit,
    /** 访客模式（未配对）：只开对话，入口即手机端云端（内置千问按量付费） */
    guest: Boolean = false,
    /** 访客页上的“连接家里的主机” */
    onOpenPairing: () -> Unit = {},
    /** 从其他 App 分享过来、等待交给管家的文字；处理后调用 onSharedConsumed */
    sharedText: String? = null,
    onSharedConsumed: () -> Unit = {},
    sharedImage: android.net.Uri? = null,
    onSharedImageConsumed: () -> Unit = {},
    /** 一次分享过来的多张图片（相册多选 → 分享） */
    sharedImages: List<android.net.Uri> = emptyList(),
    onSharedImagesConsumed: () -> Unit = {},
    /** 系统助手入口（长按电源键 / Home）：进入语音对话 */
    voiceRequested: Boolean = false,
    onVoiceConsumed: () -> Unit = {},
) {
    HearthBackdrop {
        ProvideWindowClass {
            MainContent(
                nav, homeSections, onSignedOut, guest, onOpenPairing,
                sharedText, onSharedConsumed, sharedImage, onSharedImageConsumed, sharedImages, onSharedImagesConsumed,
                voiceRequested, onVoiceConsumed,
            )
        }
    }
}

@Composable
private fun MainContent(
    nav: NavHostController,
    homeSections: Set<HomeSection>,
    onSignedOut: () -> Unit,
    guest: Boolean,
    onOpenPairing: () -> Unit,
    sharedText: String?,
    onSharedConsumed: () -> Unit,
    sharedImage: android.net.Uri?,
    onSharedImageConsumed: () -> Unit,
    sharedImages: List<android.net.Uri>,
    onSharedImagesConsumed: () -> Unit,
    voiceRequested: Boolean,
    onVoiceConsumed: () -> Unit,
) {
    var confirmations by remember { mutableStateOf(false) }
    val window = LocalWindowClass.current
    val shell: ShellViewModel = hiltViewModel()
    val dock: DockViewModel = hiltViewModel()
    val shellState by shell.state.collectAsStateWithLifecycle()
    val dockState by dock.state.collectAsStateWithLifecycle()
    val snackbar = remember { androidx.compose.material3.SnackbarHostState() }

    LifecycleResumeEffect(guest) {
        shell.refresh(signedIn = !guest)
        if (!guest) dock.refresh()
        onPauseOrDispose { }
    }
    LaunchedEffect(voiceRequested) {
        if (voiceRequested) {
            nav.newConversation(listen = true)
            onVoiceConsumed()
        }
    }
    LaunchedEffect(dock) {
        dock.eventFlow.collect { e ->
            when (e) {
                is DockEvent.OpenChat -> nav.newConversation(prefill = e.prefill)
                is DockEvent.Captured -> snackbar.showSnackbar(dockCaptureMessage(e.result))
                DockEvent.Delegated -> snackbar.showSnackbar("已交给管家，办好了会通知你")
                is DockEvent.Message -> snackbar.showSnackbar(e.text)
            }
        }
    }

    val entry by nav.currentBackStackEntryAsState()
    val backStackDestination = entry?.destination
    val current = TopLevel.entries.firstOrNull { t -> backStackDestination?.hierarchy?.any { it.hasRoute(t.routeClass) } == true }
    // 旧的提醒路由（通知、深链）不是标签，但要让“任务”标签高亮
    val selectedKey = current?.key ?: if (backStackDestination?.hierarchy?.any { it.hasRoute(RemindersDestination::class) } == true) TopLevel.Tasks.key else null
    val isTopLevel = current != null

    val navigator = remember(nav, shell) {
        object : HomeNavigator {
            override fun openConversation(id: String) = nav.openConversation(id)
            override fun newConversation(prefill: String?) = nav.newConversation(prefill)
            override fun openReminders() = nav.switchTo(TopLevel.Tasks, TasksHubDestination(timers = true))
            override fun openMemory(query: String?) = nav.switchTo(TopLevel.Memory, MemoryDestination(query))
            override fun openChats() = nav.switchTo(TopLevel.Chats)
            override fun openGoals() = nav.navigate(GoalsDestination)
            override fun openButlerSetup() = nav.navigate(ButlerSetupDestination)
            override fun openFinance() = nav.navigate(FinanceDestination)
            override fun openJournal() = nav.navigate(JournalDestination)
            override fun openTasks() = nav.switchTo(TopLevel.Tasks, TasksHubDestination(timers = false))
            override fun openTasksHub(timers: Boolean) = nav.switchTo(TopLevel.Tasks, TasksHubDestination(timers = timers))
            override fun openSteward(focus: String?) = nav.navigate(com.hearth.feature.butler.StewardDestination(focus))
            override fun openPlans() = nav.navigate(com.hearth.feature.butler.PlansDestination)
            override fun openMind() = nav.navigate(com.hearth.feature.butler.MindDestination)
            override fun openReviews() = nav.navigate(com.hearth.feature.butler.ReviewsDestination)
            override fun openTraits() = nav.navigate(com.hearth.feature.butler.TraitsDestination)
            override fun openPermissions() = nav.navigate(com.hearth.feature.butler.PermissionsDestination)
            override fun openAlarmSettings() = shell.requestAlarmPermission()
            override fun openBatterySettings() = shell.requestBatteryWhitelist()
            override fun openSettings() = nav.navigate(SettingsDestination)
            override fun openAssistant() = nav.navigate(AssistantDestination)
            // R06 M7 B-11：七类对象的「专家建议」入口 → 建议页
            override fun openAdvice(kind: String, id: String?, title: String?) = nav.navigate(AdviceDestination(kind, id, title))
        }
    }
    val openSettings = { nav.navigate(SettingsDestination) }

    val items = (if (guest) listOf(TopLevel.Chats) else TopLevel.entries).map { t ->
        DockItem(t.key, t.label, t.icon, avatar = t.avatar, badge = t == TopLevel.Today && dockState.unread)
    }
    val onSelect: (String) -> Unit = { key ->
        TopLevel.entries.firstOrNull { it.key == key }?.let { t ->
            nav.switchTo(t, if (t == TopLevel.Tasks) TasksHubDestination() else null)
        }
    }
    val assistant = shellState.assistant
    val showDock = isTopLevel || selectedKey != null

    CompositionLocalProvider(
        LocalDeviceSetup provides shellState.setup,
        LocalDeviceMetrics provides shellState.metrics,
        LocalAssistant provides assistant,
        LocalEndpoint provides shellState.endpoint,
    ) {
        Scaffold(
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets(0),
            snackbarHost = {
                androidx.compose.material3.SnackbarHost(snackbar, Modifier.padding(bottom = if (window.useRail) 72.dp else 190.dp))
            },
        ) { _ ->
            Box(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxSize()) {
                    // 宽屏：左侧悬浮竖条
                    if (showDock && window.useRail) {
                        FloatingRail(items, selectedKey, onSelect, assistant.name, assistant.style, Modifier.fillMaxHeight())
                    }
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        NavHost(
                            navController = nav,
                            // 访客模式打开即用：直接进对话页
                            startDestination = if (guest) ChatsDestination else TodayDestination,
                            enterTransition = { enter() },
                            exitTransition = { exit() },
                            popEnterTransition = { popEnter() },
                            popExitTransition = { popExit() },
                        ) {
                            todayScreen(navigator, homeSections, onSettings = openSettings)
                            chatsScreen(
                                onOpen = nav::openConversation,
                                onNew = { nav.newConversation() },
                                onSettings = openSettings,
                                onNewOnDevice = { nav.newConversation(onDevice = true) },
                                onTasks = { nav.switchTo(TopLevel.Tasks, TasksHubDestination()) },
                                onNewPhoneHarness = { nav.newConversation(harness = true) },
                                guest = guest,
                                onOpenPairing = onOpenPairing,
                                onOpenTopics = { nav.navigate(com.hearth.feature.chat.TopicsDestination) },
                                onBack = { nav.popBackStack() },
                            )
                            teamScreens(
                                onOpenAgent = { nav.navigate(com.hearth.feature.chat.AgentProfileDestination(it)) },
                                onChat = { nav.openAgentThread(it) },
                                onBack = { nav.popBackStack() },
                                onOpenPersona = { nav.navigate(AssistantDestination) },
                                onOpenConversation = nav::openConversation,
                            )
                            composable<TasksHubDestination> { e ->
                                val route = e.toRoute<TasksHubDestination>()
                                TasksHubScreen(
                                    startOnTimers = route.timers,
                                    onOpenConversation = nav::openConversation,
                                    onFocusInput = { nav.newConversation(prefill = "") },
                                )
                            }
                            // 旧的提醒路由（通知点开、深链）：转到任务中心的“定时”
                            composable<RemindersDestination> {
                                LaunchedEffect(Unit) {
                                    nav.navigate(TasksHubDestination(timers = true)) {
                                        popUpTo(RemindersDestination) { inclusive = true }
                                        launchSingleTop = true
                                    }
                                }
                            }
                            memoryScreen(
                                onRemember = { nav.newConversation(prefill = "请记住：") },
                                onSettings = openSettings,
                                onOpenTraits = { nav.navigate(com.hearth.feature.butler.TraitsDestination) },
                                onOpenPermissions = { nav.navigate(com.hearth.feature.butler.PermissionsDestination) },
                                onOpenFinance = { nav.navigate(FinanceDestination) },
                            )
                            conversationScreen(
                                onBack = { nav.popBackStack() },
                                onOpenConfirmations = { confirmations = true },
                                // 对话里的“记忆已更新”跳到记忆页，并把标题当搜索词（需求 11.2）
                                onOpenMemory = { title -> nav.navigate(MemoryDestination(query = title)) },
                                // 顶栏那颗「在哪里办」一点就进设置（需求 17.2）
                                onOpenEndpoint = { nav.navigate(EndpointDestination) },
                                // 建议讨论横幅「查看建议」→ 回到该对象的建议页（R06 M7 B-13）
                                onOpenAdvice = { k, i, t -> nav.navigate(AdviceDestination(k, i, t)) },
                                // 智能体团队：「转给 XX」带着那句话进它的会话并发出去；点顶栏看资料卡
                                onForward = { agentId, text -> nav.openAgentThread(agentId, text.ifBlank { null }, autoSend = text.isNotBlank()) },
                                onOpenAgent = { nav.navigate(com.hearth.feature.chat.AgentProfileDestination(it)) },
                            )
                            adviceScreen(
                                onBack = { nav.popBackStack() },
                                // 「继续讨论」/问题胶囊 → 打开绑定会话并带横幅（R06 M7 B-13）
                                onDiscuss = { d -> nav.openAdviceConversation(d.conversationId, d.prefill, d.kind, d.id, d.title, d.version) },
                            )
                            settingsScreens(
                                onBack = { nav.popBackStack() },
                                onOpenEgress = { nav.navigate(EgressDestination) },
                                onOpenGoals = { nav.navigate(GoalsDestination) },
                                onOpenButlerSetup = { nav.navigate(ButlerSetupDestination) },
                                onOpenDeviceAgent = { nav.navigate(DeviceAgentDestination) },
                                onOpenPhoneHarness = { nav.navigate(PhoneHarnessDestination) },
                                onOpenFamily = { nav.navigate(com.hearth.feature.settings.FamilyDestination) },
                                onOpenSteward = { nav.navigate(com.hearth.feature.butler.StewardDestination()) },
                                onOpenUsage = { nav.navigate(com.hearth.feature.settings.UsageDestination) },
                                onOpenDevices = { nav.navigate(com.hearth.feature.settings.DevicesDestination) },
                                onOpenPermissions = { nav.navigate(com.hearth.feature.butler.PermissionsDestination) },
                                onOpenTraits = { nav.navigate(com.hearth.feature.butler.TraitsDestination) },
                                onOpenReviews = { nav.navigate(com.hearth.feature.butler.ReviewsDestination) },
                                onOpenMind = { nav.navigate(com.hearth.feature.butler.MindDestination) },
                                onOpenUsageLog = { nav.navigate(com.hearth.feature.butler.UsageLogDestination) },
                                onOpenEndpoint = { nav.navigate(EndpointDestination) },
                                onOpenAutonomy = { nav.navigate(AutonomyDestination) },
                                onOpenDiagnostics = { nav.navigate(DiagnosticsDestination) },
                                onOpenTermux = { nav.navigate(TermuxDestination) },
                                onSignedOut = onSignedOut,
                            )
                            butlerScreens(
                                onBack = { nav.popBackStack() },
                                onOpenConversation = nav::openConversation,
                                onNewPlan = { nav.newConversation(prefill = "帮我定个计划：") },
                                navigator = navigator,
                            )
                        }

                        // 宽屏：输入条放在内容区底部居中
                        if (showDock && window.useRail) {
                            Box(Modifier.align(Alignment.BottomCenter)) {
                                RailInputBar {
                                    InputPill(
                                        input = dockState.input,
                                        placeholder = dockState.placeholder,
                                        busy = dockState.busy,
                                        onInput = dock::onInput,
                                        onSubmit = { dock.submit() },
                                        onVoice = dock::onVoice,
                                        onAdd = { nav.newConversation(prefill = "") },
                                    )
                                }
                            }
                        }
                    }
                }

                // 竖屏：底部悬浮 输入胶囊 + 导航胶囊
                if (showDock && !window.useRail) {
                    FloatingDock(
                        items = items,
                        selectedKey = selectedKey,
                        onSelect = onSelect,
                        assistantName = assistant.name,
                        assistantStyle = assistant.style,
                        input = dockState.input,
                        placeholder = dockState.placeholder,
                        busy = dockState.busy,
                        newMessage = dockState.newMessage,
                        onInput = dock::onInput,
                        onSubmit = { dock.submit() },
                        onVoice = dock::onVoice,
                        onOpenNewMessage = {
                            dock.markPushesSeen()
                            nav.switchTo(TopLevel.Today)
                            // 有待确认时直接打开待确认面板（S3 演练：在 Today 上点「待确认 · 1」原来什么都不发生）
                            if (dockState.pending > 0) confirmations = true
                        },
                        onAdd = { nav.newConversation(prefill = "") },
                        // 助手主页不显示输入胶囊，让主视觉完整
                        showInput = true,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }
    }

    if (confirmations) ConfirmationsSheet(onDismiss = { confirmations = false })
    if (sharedText != null) {
        CaptureSheet(initialText = sharedText, source = if (sharedText.isEmpty()) "manual" else "share", onDismiss = onSharedConsumed)
    }
    if (sharedImage != null) ImageCaptureSheet(uri = sharedImage, onDismiss = onSharedImageConsumed)
    // 多张图片一起交给管家（需求 24）
    if (sharedImages.isNotEmpty()) MediaBatchSheet(uris = sharedImages, onDismiss = onSharedImagesConsumed)
}

private fun NavHostController.switchTo(t: TopLevel, route: Any? = null) {
    val target: Any = route ?: when (t) {
        TopLevel.Chats -> ChatsDestination
        TopLevel.Today -> TodayDestination
        TopLevel.Tasks -> TasksHubDestination()
        TopLevel.Memory -> MemoryDestination()
        TopLevel.Team -> com.hearth.feature.chat.TeamDestination
    }
    navigate(target) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        // 带参数的目标（任务中心的 timers）要按新参数重建，不能恢复旧状态
        restoreState = route == null
    }
}

/** 底部输入的回执：复用“交代”的结果文案。 */
private fun dockCaptureMessage(r: com.hearth.core.model.CaptureResult): String = when (r.kind) {
    "reminder" -> "好的，已建提醒：${r.matter?.title.orEmpty()}"
    "parcel" -> "记下了快递：${r.matter?.title.orEmpty()}"
    "bill" -> "记下了账单，到期前提醒你"
    "trip" -> "记下了行程：${r.matter?.title.orEmpty()}"
    "appointment" -> "记下了预约，会提前提醒你"
    "payment" -> "记了一笔账"
    "dropped" -> "这是验证码，没有保存"
    "queued" -> "现在连不上家里的管家，已记下；联网后自动交给它"
    else -> "收到，管家在整理：${r.matter?.title.orEmpty()}".trimEnd('：')
}

// ---------------- 转场 ----------------
// 一级页面之间淡入淡出；进入详情为共享 X 轴滑动（docs/ANDROID.md 2.5）

private fun NavBackStackEntry.isTopLevel(): Boolean =
    destination.hierarchy.any { d -> TopLevel.entries.any { d.hasRoute(it.routeClass) } }

private fun AnimatedContentTransitionScope<NavBackStackEntry>.isTopLevelSwitch(): Boolean =
    initialState.isTopLevel() && targetState.isTopLevel()

private fun AnimatedContentTransitionScope<NavBackStackEntry>.enter(): EnterTransition =
    if (isTopLevelSwitch()) fadeIn(tween(Motion.SHORT))
    else slideIntoContainer(AnimatedContentTransitionScope.SlideDirection.Start, tween(Motion.MEDIUM, easing = Motion.Emphasized)) { it / 5 } + fadeIn(tween(Motion.MEDIUM))

private fun AnimatedContentTransitionScope<NavBackStackEntry>.exit(): ExitTransition =
    if (isTopLevelSwitch()) fadeOut(tween(Motion.SHORT))
    else slideOutOfContainer(AnimatedContentTransitionScope.SlideDirection.Start, tween(Motion.MEDIUM, easing = Motion.Emphasized)) { it / 5 } + fadeOut(tween(Motion.MEDIUM))

private fun AnimatedContentTransitionScope<NavBackStackEntry>.popEnter(): EnterTransition =
    if (isTopLevelSwitch()) fadeIn(tween(Motion.SHORT))
    else slideIntoContainer(AnimatedContentTransitionScope.SlideDirection.End, tween(Motion.MEDIUM, easing = Motion.Emphasized)) { it / 5 } + fadeIn(tween(Motion.MEDIUM))

private fun AnimatedContentTransitionScope<NavBackStackEntry>.popExit(): ExitTransition =
    if (isTopLevelSwitch()) fadeOut(tween(Motion.SHORT))
    else slideOutOfContainer(AnimatedContentTransitionScope.SlideDirection.End, tween(Motion.MEDIUM, easing = Motion.Emphasized)) { it / 5 } + fadeOut(tween(Motion.MEDIUM))
