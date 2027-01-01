package com.hearth.feature.today

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.hearth.core.designsystem.component.ContentWidth
import com.hearth.core.designsystem.component.ErrorState
import com.hearth.core.data.team.AgentDef
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.IconTile
import com.hearth.core.designsystem.component.InfoChipRow
import com.hearth.core.designsystem.component.LargeTitleHeader
import com.hearth.core.designsystem.component.PortraitTile
import com.hearth.core.designsystem.component.LocalWindowClass
import com.hearth.core.designsystem.component.WindowClass
import com.hearth.core.designsystem.component.RoundIconButton
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.SkeletonBlock
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.GlassShape
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.designsystem.theme.Tone
import com.hearth.core.model.PendingAction
import com.hearth.core.model.Reminder
import com.hearth.core.ui.HomeNavigator
import com.hearth.core.ui.HomeSection
import com.hearth.core.ui.LocalDeviceSetup
import com.hearth.core.ui.LocalSessionUi
import com.hearth.core.ui.ReminderRow
import com.hearth.core.ui.engineLabel
import kotlinx.serialization.Serializable
import java.time.Instant

@Serializable
data object TodayDestination

fun NavGraphBuilder.todayScreen(navigator: HomeNavigator, extraSections: Set<HomeSection>, onSettings: () -> Unit) {
    composable<TodayDestination> { TodayRoute(navigator, extraSections, onSettings) }
}

@Composable
fun TodayRoute(
    navigator: HomeNavigator,
    extraSections: Set<HomeSection>,
    onSettings: () -> Unit,
    viewModel: TodayViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val routeTime = LocalSessionUi.current.time
    LifecycleResumeEffect(Unit) {
        viewModel.refresh()
        onPauseOrDispose { }
    }
    LaunchedEffect(viewModel) {
        viewModel.eventFlow.collect { e ->
            when (e) {
                is TodayEvent.Message -> snackbar.showSnackbar(e.text)
                is TodayEvent.Captured -> snackbar.showSnackbar(captureMessage(e.result, routeTime))
                is TodayEvent.Completed -> {
                    val r = snackbar.showSnackbar("已完成：${e.reminder.title}", actionLabel = "撤销", duration = SnackbarDuration.Short)
                    if (r == SnackbarResult.ActionPerformed) viewModel.undoComplete(e.reminder)
                }
                // 卡片 ask（R06 B-10）：开新对话并预填这句话
                is TodayEvent.Ask -> navigator.newConversation(e.prompt)
                // 卡片 open（R06 B-10）：按目标类型跳转；日历暂无独立页（偏离已在汇报标注）
                is TodayEvent.Open -> when (e.target) {
                    "reminder" -> navigator.openReminders()
                    "memory" -> navigator.openMemory(null)
                    "money" -> navigator.openFinance()
                    "matter" -> navigator.openTasks()
                    // V3 3.8 新卡片指向的已有页面（只是跳转，没有新入口）
                    "plan", "goal" -> navigator.openPlans()
                    "review" -> navigator.openReviews()
                    "facts" -> navigator.openMemory(null)
                    else -> snackbar.showSnackbar("这类内容暂时打不开")
                }
            }
        }
    }
    TodayScreen(
        state = state,
        snackbar = snackbar,
        navigator = navigator,
        extraSections = remember(extraSections) { extraSections.sortedBy { it.order } },
        onRefresh = { viewModel.refresh(pull = true) },
        onDecide = viewModel::decide,
        onComplete = viewModel::complete,
        onSnooze = { r -> viewModel.snooze(r) },
        onSnoozeOverdue = { preset -> viewModel.snoozeOverdue(preset, routeTime.zone) },
        onSettings = onSettings,
        onToggleBriefPeriod = viewModel::setBriefPeriod,
        onCardAction = viewModel::cardAction,
        onCardDismiss = viewModel::cardDismiss,
        onCardUndo = viewModel::cardUndo,
        host = viewModel.chief,
        calmHost = viewModel.calmHost,
    )
}

/**
 * Today 页（docs/UI_REDESIGN.md 5.1）：
 * 细体大标题 + 右上筛选钮 → 日期与时段 → 简报卡（时间线 / 待开启）→ 建议气泡 → 待确认 →
 * 扩展区块（发现、决策、事务）→ 今日安排（按时段分组）→ 接下来 → 最近对话。
 * 底部输入与导航由应用外壳的悬浮层提供，这里只预留底部空间。宽屏下分成左右两列。
 */
@Composable
fun TodayScreen(
    state: TodayUiState,
    snackbar: SnackbarHostState,
    navigator: HomeNavigator,
    extraSections: List<HomeSection>,
    onRefresh: () -> Unit,
    onDecide: (PendingAction, Boolean) -> Unit,
    onComplete: (Reminder) -> Unit,
    onSettings: () -> Unit,
    onSnooze: (Reminder) -> Unit = {},
    onSnoozeOverdue: (SnoozePreset) -> Unit = {},
    /** 简报开关（需求 11.6） */
    onToggleBriefPeriod: (BriefPeriod, Boolean) -> Unit = { _, _ -> },
    /** 呈现卡（R06 B-10）：按钮 / 收起 / 撤销；String 是卡 id，Int 是动作下标 */
    onCardAction: (String, Int) -> Unit = { _, _ -> },
    onCardDismiss: (String) -> Unit = {},
    onCardUndo: (String) -> Unit = {},
    /** 时间骨架卡上「谁在说」（大总管）；null 时退回分类标签 */
    host: AgentDef? = null,
    /** 「今天没有安排」卡上的人（事务秘书） */
    calmHost: AgentDef? = null,
) {
    val session = LocalSessionUi.current
    val time = session.time
    val today = time.today()
    val setup = LocalDeviceSetup.current
    val (todays, later) = remember(state.reminders) {
        state.reminders.partition { r -> time.parse(r.dueAt)?.toLocalDate()?.let { !it.isAfter(today) } ?: false }
    }
    val next7 = remember(later) { later.filter { r -> time.parse(r.dueAt)?.toLocalDate()?.isBefore(today.plusDays(8)) ?: false }.take(5) }
    // 「待开启」清单是一次性引导：点过「稍后」就不再自动出现（价值闸：不重复打扰），权限页仍可随时进入
    val uiPrefs = androidx.compose.ui.platform.LocalContext.current.getSharedPreferences("hearth_ui", android.content.Context.MODE_PRIVATE)
    var setupDismissed by rememberSaveable { mutableStateOf(uiPrefs.getBoolean("setup_dismissed", false)) }
    val steps = remember(setup) {
        setupSteps(
            setup.permissionsGranted,
            setup.permissionsTotal,
            setup.onDuty,
            alarmsAllowed = setup.alarmsAllowed,
            batteryOk = setup.batteryOk,
        )
    }
    val showSetup = !setupDismissed && !setupComplete(steps) && setup.permissionsTotal > 0
    val overdueCount = state.reminders.count { r -> time.parse(r.dueAt)?.toInstant()?.isBefore(Instant.now()) == true }
    val suggestions = remember(overdueCount, state.pending.size, time.now().hour) {
        suggestionsFor(overdueCount, state.pending.size, time.now().hour, hasInsights = false).take(3)
    }
    // 简报设置抽屉（需求 11.6）
    var briefSheet by rememberSaveable { mutableStateOf(false) }
    // 分类芯片选中哪一类（null = 不过滤）
    var infoFilter by rememberSaveable { mutableStateOf<InfoClass?>(null) }
    val infoItems = remember(state.pending, state.reminders, state.events) {
        todayInfoItems(state.pending, state.reminders, state.events, Instant.now())
    }
    val chips = remember(infoItems) { infoChips(infoItems) }
    val visible = remember(infoItems, infoFilter) { visibleIds(infoItems, infoFilter) }
    val showPending = if (infoFilter == null) state.pending else state.pending.filter { "p:${it.id}" in visible }
    val showToday = if (infoFilter == null) todays else todays.filter { "r:${it.id}" in visible }
    val showNext = if (infoFilter == null) next7 else next7.filter { "r:${it.id}" in visible }
    val showEvents = if (infoFilter == null) state.events else state.events.filter { "e:${it.eventId}" in visible }

    // 时间线简报在外面算：它说「今天没有要操心的」时，下面「今日安排」不再用另一张卡把同一句话说第二遍
    val timelineBrief = remember(state.reminders, state.events, state.pending.size) {
        computeTimelineBrief(state.reminders, state.events, state.pending.size, Instant.now(), time.zone)
    }
    val dayIsEmpty = infoFilter == null && timelineBrief.nodes.isEmpty() && showToday.isEmpty() && showEvents.isEmpty()

    if (briefSheet) {
        BriefSettingsSheet(
            enabled = state.briefPeriods,
            onToggle = onToggleBriefPeriod,
            onOpenSettings = {
                briefSheet = false
                onSettings()
            },
            onDismiss = { briefSheet = false },
        )
    }

    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        PullToRefreshBox(state.refreshing, onRefresh, Modifier.padding(padding).fillMaxSize()) {
            val wide = LocalWindowClass.current == WindowClass.Expanded
            // 标题是一句问候（「下午好，宏亮」），下面一行是日期和时段；以前是细体的「Today」加一行居中的小字
            val titleBlock: @Composable () -> Unit = {
                val period = briefHeading(briefPeriod(time.now().hour), state.briefPeriods)
                LargeTitleHeader(
                    greeting(time.now().hour, session.memberName),
                    subtitle = listOfNotNull(time.todayLabel().replace(" ", " · "), period).joinToString(" · "),
                ) {
                    RoundIconButton(Icons.Rounded.Tune, "简报设置", { briefSheet = true })
                }
            }
            // part：0 = 单列全部（含标题）；1 = 宽屏左列；2 = 宽屏右列；3 = 宽屏下的加载 / 出错占位
            val body: LazyListScope.(Int) -> Unit = body@{ part ->
                    if (part == 0) item(key = "title") { titleBlock() }

                    if (part == 0 || part == 3) {
                        if (state.loading) {
                            items(3) { SkeletonBlock(Modifier.padding(horizontal = Spacing.page), height = 120.dp) }
                            return@body
                        }
                        if (state.error != null) {
                            item(key = "error") { ErrorState(state.error.orEmpty(), onRefresh) }
                            return@body
                        }
                    }

                    if (part == 0 || part == 1) {
                    // ⓪a 管家今天的判断（R06 B-8）：/cards?surface=today 的呈现卡，第一张作主卡；放在时间轴之前，现有内容不删
                    val liveCards = state.cards.filterNot { it.dismissed }
                    if (liveCards.isNotEmpty()) {
                        item(key = "judgment-h") { SectionHeader("管家今天的判断", count = liveCards.size, modifier = Modifier.padding(top = Spacing.md).animateItem()) }
                        items(liveCards, key = { "card-${it.card.id}" }) { pc ->
                            com.hearth.core.ui.CardView(
                                card = pc.card,
                                resultText = pc.result,
                                busy = pc.busy,
                                undoAvailable = pc.undoJournalId != null,
                                onAction = { ai -> onCardAction(pc.card.id, ai) },
                                onUndo = { onCardUndo(pc.card.id) },
                                onDismiss = { onCardDismiss(pc.card.id) },
                                // R06 M7 B-11：卡片入口 + 版本徽标
                                onAdvise = if (LocalSessionUi.current.onDevice) null else ({ navigator.openAdvice("card", pc.card.id, pc.card.headline) }),
                                adviceVersion = state.adviceBadges["card:${pc.card.id}"]?.version ?: 0,
                                modifier = CardGap.animateItem(),
                            )
                        }
                    }

                    // ⓪ 今日时间线简报
                    item(key = "timeline") {
                        TimelineBriefCard(
                            timelineBrief,
                            host = host,
                            onAction = { a ->
                                when (a) {
                                    is BriefAction.SnoozeOverdue -> onSnoozeOverdue(a.preset)
                                    is BriefAction.CompleteNext -> onComplete(a.reminder)
                                    is BriefAction.OpenReminders -> navigator.openTasksHub(timers = true)
                                }
                            },
                            modifier = CardGap.animateItem(),
                        )
                    }

                    // ⓪b 分类芯片：点一类就只看那一类（需求 11.1）
                    if (chips.isNotEmpty()) {
                        item(key = "info-chips") {
                            InfoChipRow(
                                labels = chips.map { "${it.first.label} ${it.second}" },
                                tone = Tone.Teal,
                                selected = chips.indexOfFirst { it.first == infoFilter }.takeIf { infoFilter != null },
                                onSelect = { i -> infoFilter = if (infoFilter == chips[i].first) null else chips[i].first },
                                modifier = CardGap.then(Modifier.animateItem()).padding(horizontal = Spacing.page),
                            )
                        }
                    }

                    // ① 待开启
                    if (showSetup) {
                        item(key = "setup") {
                            SetupChecklistCard(
                                steps,
                                onStep = { s ->
                                    // 提醒双保险：先要精确闹钟，再要电池优化白名单（需求 15.6）
                                    when (s.target) {
                                        "permissions" -> navigator.openPermissions()
                                        "alarms" -> navigator.openAlarmSettings()
                                        "battery" -> navigator.openBatterySettings()
                                        else -> navigator.openSettings()
                                    }
                                },
                                onLater = { setupDismissed = true; uiPrefs.edit().putBoolean("setup_dismissed", true).apply() },
                                modifier = CardGap.animateItem(),
                            )
                        }
                    }

                    // ② 建议气泡
                    if (suggestions.isNotEmpty()) {
                        item(key = "suggestions") {
                            SuggestionChips(
                                suggestions,
                                onPick = { s ->
                                    when (s.id) {
                                        "snooze_overdue_tonight" -> onSnoozeOverdue(SnoozePreset.Tonight)
                                        "snooze_overdue_tomorrow" -> onSnoozeOverdue(SnoozePreset.TomorrowMorning)
                                        "open_mind" -> navigator.openMind()
                                        "review_today" -> navigator.openReviews()
                                        "open_pending" -> Unit
                                    }
                                },
                                modifier = CardGap.animateItem(),
                            )
                        }
                    }

                    // ③ 需要你处理
                    if (showPending.isNotEmpty()) {
                        item(key = "pending-h") { SectionHeader("需要你处理", count = showPending.size, modifier = Modifier.animateItem()) }
                        items(showPending, key = { "p-${it.id}" }) { a ->
                            ConfirmationCard(
                                action = a,
                                busy = a.id in state.busyIds,
                                onApprove = { onDecide(a, true) },
                                onReject = { onDecide(a, false) },
                                modifier = CardGap.animateItem(),
                            )
                        }
                    }

                    // ④ 扩展区块（order < 200：发现、决策、管家简报）
                    extraSections.filter { it.order < 200 }.forEach { section ->
                        item(key = "x-${section.key}") { section.Content(state.refreshKey, navigator) }
                    }
                    }

                    if (part == 0 || part == 2) {
                    // ⑤ 今日安排（今天一件事都没有、顶部那张卡已经说过了，就整段不出）
                    if (!dayIsEmpty) item(key = "today-h") {
                        SectionHeader("今日安排", count = showToday.size.takeIf { it > 0 }, modifier = Modifier.padding(top = Spacing.md).animateItem())
                    }
                    if (!dayIsEmpty) items(showEvents, key = { "e-${it.eventId}" }) { ev -> EventRow(ev, time, CardGap.animateItem()) }
                    if (dayIsEmpty) {
                        // 什么都不画
                    } else if (showToday.isEmpty() && showEvents.isEmpty()) {
                        item(key = "today-empty") { CalmDay(calmHost, Modifier.animateItem()) }
                    } else {
                        val groups = groupByDayPart(showToday, Instant.now(), time.zone)
                        groups.forEach { (dayPart, list) ->
                            if (groups.size > 1) item(key = "part-${dayPart.name}") { PartHeader(dayPart, list.size, Modifier.animateItem()) }
                            items(list, key = { "t-${it.id}" }) { r ->
                                ReminderRow(
                                    r,
                                    onComplete = { onComplete(r) },
                                    showDate = time.isOverdue(r.dueAt),
                                    modifier = CardGap.animateItem(),
                                    onSnooze = { onSnooze(r) },
                                    tags = tagsOf(r).map { it.label },
                                    onAdvise = if (LocalSessionUi.current.onDevice) null else ({ navigator.openAdvice("reminder", r.id, r.title) }),
                                    adviceVersion = state.adviceBadges["reminder:${r.id}"]?.version ?: 0,
                                )
                            }
                        }
                    }

                    // ⑥ 接下来
                    if (showNext.isNotEmpty()) {
                        item(key = "next-h") {
                            SectionHeader(
                                "接下来",
                                actionLabel = "查看全部",
                                onAction = { navigator.openTasksHub(timers = true) },
                                modifier = Modifier.padding(top = Spacing.md).animateItem(),
                            )
                        }
                        items(showNext, key = { "n-${it.id}" }) { r ->
                            ReminderRow(
                                r,
                                onComplete = { onComplete(r) },
                                showDate = true,
                                modifier = CardGap.animateItem(),
                                onSnooze = { onSnooze(r) },
                                tags = tagsOf(r).map { it.label },
                                onAdvise = if (LocalSessionUi.current.onDevice) null else ({ navigator.openAdvice("reminder", r.id, r.title) }),
                                adviceVersion = state.adviceBadges["reminder:${r.id}"]?.version ?: 0,
                            )
                        }
                    }

                    // ⑦ 其他扩展区块
                    extraSections.filter { it.order >= 200 }.forEach { section ->
                        item(key = "x-${section.key}") { section.Content(state.refreshKey, navigator) }
                    }

                    // ⑧ 最近对话
                    if (state.conversations.isNotEmpty()) {
                        item(key = "chats-h") {
                            SectionHeader(
                                "最近对话",
                                actionLabel = "全部",
                                onAction = navigator::openChats,
                                modifier = Modifier.padding(top = Spacing.md).animateItem(),
                            )
                        }
                        items(state.conversations, key = { "c-${it.id}" }) { c ->
                            HearthCard(onClick = { navigator.openConversation(c.id) }, modifier = CardGap.animateItem()) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                                    IconTile(Icons.Outlined.ChatBubbleOutline, Tone.Blue, size = 36.dp)
                                    Column(Modifier.weight(1f)) {
                                        Text(c.title ?: "新对话", style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(time.ago(c.updatedAt), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Tag(engineLabel(c.engineId))
                                }
                            }
                        }
                    }
                    }
            }

            val listPadding = PaddingValues(bottom = 200.dp)
            val listGap = Arrangement.spacedBy(Spacing.sm)
            if (wide) {
                // 宽屏：标题通栏，下面分左右两列（左：简报与待处理；右：今日安排与接下来）
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    Column(Modifier.widthIn(max = 1120.dp).fillMaxSize()) {
                        titleBlock()
                        if (state.loading || state.error != null) {
                            LazyColumn(contentPadding = listPadding, verticalArrangement = listGap, modifier = Modifier.fillMaxSize()) { body(3) }
                        } else {
                            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                                LazyColumn(
                                    contentPadding = listPadding,
                                    verticalArrangement = listGap,
                                    modifier = Modifier.weight(1f).fillMaxHeight(),
                                ) { body(1) }
                                LazyColumn(
                                    contentPadding = listPadding,
                                    verticalArrangement = listGap,
                                    modifier = Modifier.weight(1f).fillMaxHeight(),
                                ) { body(2) }
                            }
                        }
                    }
                }
            } else {
                ContentWidth {
                    // 底部留出悬浮输入 + 导航的高度
                    LazyColumn(contentPadding = listPadding, verticalArrangement = listGap, modifier = Modifier.fillMaxSize()) { body(0) }
                }
            }
        }
    }
}

/** 时段小标题：已逾期用警示色，其余安静。 */
@Composable
private fun PartHeader(part: DayPart, count: Int, modifier: Modifier = Modifier) {
    val color = if (part == DayPart.Overdue) HearthTheme.semantic.overdue else MaterialTheme.colorScheme.onSurfaceVariant
    Text(
        "${part.label} · $count",
        style = MaterialTheme.typography.labelLarge,
        color = color,
        modifier = modifier.padding(horizontal = Spacing.page, vertical = Spacing.xxs),
    )
}

/** 建议气泡：一排，点一下就办。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SuggestionChips(items: List<TodaySuggestion>, onPick: (TodaySuggestion) -> Unit, modifier: Modifier = Modifier) {
    val haptics = com.hearth.core.designsystem.component.rememberHaptics()
    val g = HearthTheme.glass
    FlowRow(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        items.forEach { s ->
            AssistChip(
                onClick = {
                    haptics.tick()
                    onPick(s)
                },
                label = { Text(s.label) },
                colors = AssistChipDefaults.assistChipColors(containerColor = g.cardStrong, labelColor = g.ink),
                border = null,
            )
        }
    }
}

/** 一条日程：左侧时间，右侧标题与地点。只读。 */
@Composable
private fun EventRow(ev: com.hearth.core.model.CalendarEvent, time: com.hearth.core.ui.TimeFormat, modifier: Modifier = Modifier) {
    val start = time.parse(ev.startAt)
    val end = time.parse(ev.endAt)
    val fmt = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
    HearthCard(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
            Column(horizontalAlignment = Alignment.End, modifier = Modifier.padding(end = Spacing.xxs)) {
                Text(
                    if (ev.allDay) "全天" else start?.format(fmt) ?: "",
                    style = MaterialTheme.typography.titleSmall,
                    color = HearthTheme.glass.accent,
                )
                if (!ev.allDay && end != null) {
                    Text(end.format(fmt), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Box(
                Modifier
                    .size(width = 3.dp, height = 36.dp)
                    .background(HearthTheme.glass.accent.copy(alpha = 0.5f), GlassShape.Pill),
            )
            Column(Modifier.weight(1f)) {
                Text(ev.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                ev.location?.let {
                    Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** 今天没有安排：事务秘书的头像 + 一句话（没有头像时用太阳图标方块）。 */
@Composable
private fun CalmDay(host: AgentDef?, modifier: Modifier = Modifier) {
    HearthCard(modifier = CardGap.then(modifier)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            if (host != null) PortraitTile(host.portrait, androidx.compose.ui.graphics.Color(host.color), size = 48.dp, fallback = host.avatar)
            else IconTile(Icons.Outlined.WbSunny, Tone.Orange, size = 48.dp)
            Column {
                Text("今天没有安排", style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (host != null) "${host.name}：享受从容的一天，有事随时说" else "享受从容的一天",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
