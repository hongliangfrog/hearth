package com.hearth.feature.reminders

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.NotificationsNone
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.hearth.core.designsystem.component.EmptyState
import com.hearth.core.designsystem.component.ErrorState
import com.hearth.core.designsystem.component.HearthButton
import com.hearth.core.designsystem.component.HearthLargeTopBar
import com.hearth.core.designsystem.component.SectionHeader
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.Reminder
import com.hearth.core.model.Repeat
import com.hearth.core.ui.LocalSessionUi
import com.hearth.core.ui.ReminderRow
import kotlinx.serialization.Serializable

@Serializable
data object RemindersDestination

fun NavGraphBuilder.remindersScreen(onSettings: () -> Unit) {
    composable<RemindersDestination> { RemindersRoute(onSettings) }
}

/** 独立的提醒页（旧路由，通知和深链仍指向这里）。 */
@Composable
fun RemindersRoute(onSettings: () -> Unit, viewModel: RemindersViewModel = hiltViewModel()) {
    val snackbar = remember { SnackbarHostState() }
    var showSheet by rememberSaveable { mutableStateOf(false) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    RemindersEvents(viewModel, snackbar) { showSheet = false }
    RemindersScreen(
        state = state,
        snackbar = snackbar,
        onRefresh = { viewModel.sync(pull = true) },
        onRetry = { viewModel.sync() },
        onComplete = viewModel::complete,
        onNew = { showSheet = true },
        onSettings = onSettings,
    )
    if (showSheet) {
        NewReminderSheet(
            saving = state.saving,
            onDismiss = { showSheet = false },
            onSave = { title, due, repeat: Repeat, note -> viewModel.create(title, due, repeat, note) },
        )
    }
}

/** 订阅提醒页的一次性事件：完成后给“撤销”，保存后关闭表单。 */
@Composable
private fun RemindersEvents(viewModel: RemindersViewModel, snackbar: SnackbarHostState, onCreated: () -> Unit) {
    LaunchedEffect(viewModel) {
        viewModel.eventFlow.collect { event ->
            when (event) {
                is RemindersEvent.Completed -> {
                    val result = snackbar.showSnackbar(
                        message = "已完成：${event.reminder.title}",
                        actionLabel = "撤销",
                        duration = SnackbarDuration.Short,
                    )
                    if (result == SnackbarResult.ActionPerformed) viewModel.undoComplete(event.reminder)
                }
                RemindersEvent.Created -> {
                    onCreated()
                    snackbar.showSnackbar("提醒已保存")
                }
                is RemindersEvent.Failed -> snackbar.showSnackbar(event.message)
            }
        }
    }
}

/**
 * “任务中心 › 定时”分段的内容（无顶栏、无浮动按钮）。
 * 新建由任务中心右上角的“+”触发：[newRequest] 每增加一次就弹出一次新建表单。
 */
@Composable
fun RemindersContent(newRequest: Int, snackbar: SnackbarHostState, modifier: Modifier = Modifier, viewModel: RemindersViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var showSheet by rememberSaveable { mutableStateOf(false) }
    var handled by rememberSaveable { mutableStateOf(newRequest) }
    LaunchedEffect(newRequest) {
        if (newRequest > handled) {
            showSheet = true
            handled = newRequest
        }
    }
    RemindersEvents(viewModel, snackbar) { showSheet = false }
    Box(modifier.fillMaxSize()) {
        RemindersList(
            state = state,
            onRefresh = { viewModel.sync(pull = true) },
            onRetry = { viewModel.sync() },
            onComplete = viewModel::complete,
            onNew = { showSheet = true },
            bottomPadding = 200.dp,
        )
    }
    if (showSheet) {
        NewReminderSheet(
            saving = state.saving,
            onDismiss = { showSheet = false },
            onSave = { title, due, repeat: Repeat, note -> viewModel.create(title, due, repeat, note) },
        )
    }
}

@Composable
fun RemindersScreen(
    state: RemindersUiState,
    snackbar: SnackbarHostState,
    onRefresh: () -> Unit,
    onRetry: () -> Unit,
    onComplete: (Reminder) -> Unit,
    onNew: () -> Unit,
    onSettings: () -> Unit,
) {
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            HearthLargeTopBar("提醒", scroll, actions = {
                IconButton(onClick = onSettings) { Icon(Icons.Rounded.Settings, contentDescription = "设置") }
            })
        },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            ExtendedFloatingActionButton(onClick = onNew, icon = { Icon(Icons.Rounded.Add, null) }, text = { Text("新提醒") })
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            RemindersList(state, onRefresh, onRetry, onComplete, onNew, bottomPadding = 96.dp)
        }
    }
}

/** 提醒列表本体（加载、错误、空、分组）。 */
@Composable
private fun RemindersList(
    state: RemindersUiState,
    onRefresh: () -> Unit,
    onRetry: () -> Unit,
    onComplete: (Reminder) -> Unit,
    onNew: () -> Unit,
    bottomPadding: androidx.compose.ui.unit.Dp,
) {
    val time = LocalSessionUi.current.time
    val groups = remember(state.reminders) { groupReminders(state.reminders, time) }
    PullToRefreshBox(state.refreshing, onRefresh, Modifier.fillMaxSize()) {
        when {
            state.loading -> SkeletonList()
            state.error != null && state.reminders.isEmpty() -> ErrorState(state.error.orEmpty(), onRetry)
            groups.keys.none { it != ReminderGroup.Done } -> EmptyState(
                icon = Icons.Rounded.NotificationsNone,
                title = "没有待办的提醒",
                body = "在底部说“明天 9 点提醒我…”，或者点右上角的 + 新建",
                action = { HearthButton("新提醒", onClick = onNew) },
            )
            else -> LazyColumn(
                contentPadding = PaddingValues(bottom = bottomPadding),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs),
            ) {
                groups.forEach { (group, list) ->
                    item(key = "h-${group.name}") {
                        SectionHeader(group.title, count = list.size, modifier = Modifier.padding(top = Spacing.md).animateItem())
                    }
                    items(list, key = { it.id }) { r ->
                        ReminderRow(
                            reminder = r,
                            onComplete = { onComplete(r) },
                            showDate = group == ReminderGroup.ThisWeek || group == ReminderGroup.Later || group == ReminderGroup.Overdue || group == ReminderGroup.Done,
                            modifier = Modifier.padding(horizontal = Spacing.page).animateItem(),
                        )
                    }
                }
            }
        }
    }
}
