package com.hearth.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.prefs.AppPreferences
import com.hearth.core.data.repository.ButlerRepository
import com.hearth.core.data.repository.InboxRepository
import com.hearth.core.data.repository.ReminderRepository
import com.hearth.core.data.repository.TaskRepository
import com.hearth.core.model.CaptureResult
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalTime
import javax.inject.Inject

data class DockUiState(
    val input: String = "",
    val busy: Boolean = false,
    val overdue: Int = 0,
    val pending: Int = 0,
    val unreadPushes: Int = 0,
) {
    val placeholder: String get() = dockPlaceholder(overdue, pending, LocalTime.now().hour)
    val newMessage: String? get() = newMessageLabel(pending, unreadPushes)
    val unread: Boolean get() = hasUnread(pending, unreadPushes)
}

/** 全局输入胶囊给出的事件：界面据此跳转或提示。 */
sealed interface DockEvent {
    data class Message(val text: String) : DockEvent
    data class Captured(val result: CaptureResult) : DockEvent
    /** 要进入对话，带着预填内容 */
    data class OpenChat(val prefill: String) : DockEvent
    /** 已作为后台任务交给管家 */
    data object Delegated : DockEvent
}

/**
 * 所有一级页面共用的底部输入胶囊（docs/UI_REDESIGN.md B3/B4）：
 * 判断意图（问题 → 对话；复杂 → 后台任务；其余 → 交代）、提供占位提示和“新消息”徽标数据。
 */
@HiltViewModel
class DockViewModel @Inject constructor(
    private val butler: ButlerRepository,
    private val inbox: InboxRepository,
    private val reminders: ReminderRepository,
    private val tasks: TaskRepository,
    private val prefs: AppPreferences,
) : ViewModel() {
    private val _state = MutableStateFlow(DockUiState())
    val state: StateFlow<DockUiState> = _state.asStateFlow()
    private val events = Channel<DockEvent>(Channel.BUFFERED)
    val eventFlow = events.receiveAsFlow()

    fun onInput(v: String) = _state.update { it.copy(input = v.take(4000)) }

    /** 回到前台或切换页面时刷新计数（待确认、逾期、未读推送）。 */
    fun refresh() {
        viewModelScope.launch {
            val p = async { inbox.pending() }
            val r = async { reminders.upcoming() }
            val o = async { butler.outbox(prefs.seenOutboxCursor()) }
            val pending = p.await().getOrNull()?.size
            val overdue = r.await().getOrNull()?.count { rem ->
                // 只数最近一周过期的：过期很久的事每页都提醒「推到今晚」只是噪音（真机 20261031）
                runCatching { Instant.parse(rem.dueAt).let { it.isBefore(Instant.now()) && it.isAfter(Instant.now().minusSeconds(7 * 86_400L)) } }.getOrDefault(false)
            }
            val unread = o.await().getOrNull()?.items?.count { it.ref.reminderId == null }
            _state.update {
                it.copy(
                    pending = pending ?: it.pending,
                    overdue = overdue ?: it.overdue,
                    unreadPushes = unread ?: it.unreadPushes,
                )
            }
        }
    }

    /** 点开“新消息”后，把已看到的推送标记为已读。 */
    fun markPushesSeen() {
        viewModelScope.launch {
            butler.outbox(prefs.seenOutboxCursor()).getOrNull()?.cursor?.let { prefs.setSeenOutboxCursor(it) }
            _state.update { it.copy(unreadPushes = 0) }
        }
    }

    /** 提交输入（回车或点 ✓）。 */
    fun submit(text: String = _state.value.input) {
        val t = text.trim()
        if (t.isEmpty() || _state.value.busy) return
        when (dockIntent(t)) {
            DockIntent.Ask -> {
                _state.update { it.copy(input = "") }
                viewModelScope.launch { events.send(DockEvent.OpenChat(t)) }
            }
            DockIntent.Delegate -> {
                _state.update { it.copy(busy = true) }
                viewModelScope.launch {
                    tasks.create(t)
                        .onSuccess {
                            _state.update { s -> s.copy(busy = false, input = "") }
                            events.send(DockEvent.Delegated)
                        }
                        .onFailure { e ->
                            _state.update { s -> s.copy(busy = false) }
                            events.send(DockEvent.Message(e.message ?: "没交出去，稍后再试"))
                        }
                }
            }
            DockIntent.Capture -> {
                _state.update { it.copy(busy = true) }
                viewModelScope.launch {
                    butler.capture(t, source = "manual")
                        .onSuccess { r ->
                            _state.update { s -> s.copy(busy = false, input = "") }
                            events.send(DockEvent.Captured(r))
                            refresh()
                        }
                        .onFailure { e ->
                            _state.update { s -> s.copy(busy = false) }
                            events.send(DockEvent.Message(e.message ?: "没交代成功，请重试"))
                        }
                }
            }
        }
    }

    /** 语音：说完即提交。 */
    fun onVoice(spoken: String) = submit(spoken)
}
