package com.hearth.feature.reminders

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.ReminderRepository
import com.hearth.core.model.Reminder
import com.hearth.core.model.ReminderStatus
import com.hearth.core.model.Repeat
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class RemindersUiState(
    val reminders: List<Reminder> = emptyList(),
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val error: String? = null,
    val saving: Boolean = false,
)

sealed interface RemindersEvent {
    data class Completed(val reminder: Reminder) : RemindersEvent
    data object Created : RemindersEvent
    data class Failed(val message: String) : RemindersEvent
}

/** 提醒页：以本机缓存为数据源（离线可看），进入页面和下拉时与服务端同步。 */
@HiltViewModel
class RemindersViewModel @Inject constructor(
    private val repo: ReminderRepository,
) : ViewModel() {
    private val status = MutableStateFlow(RemindersUiState())
    private val events = Channel<RemindersEvent>(Channel.BUFFERED)
    val eventFlow = events.receiveAsFlow()

    val state: StateFlow<RemindersUiState> = combine(repo.cached, status) { cached, s ->
        s.copy(reminders = cached, loading = s.loading && cached.isEmpty())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RemindersUiState())

    init {
        sync()
    }

    fun sync(pull: Boolean = false) {
        status.update { it.copy(refreshing = pull, error = null) }
        viewModelScope.launch {
            repo.sync()
                .onSuccess { status.update { it.copy(loading = false, refreshing = false) } }
                .onFailure { e -> status.update { it.copy(loading = false, refreshing = false, error = e.message) } }
        }
    }

    fun complete(reminder: Reminder) = setStatus(reminder, ReminderStatus.Done, notify = true)

    fun undoComplete(reminder: Reminder) = setStatus(reminder, ReminderStatus.Active, notify = false)

    private fun setStatus(reminder: Reminder, target: ReminderStatus, notify: Boolean) {
        viewModelScope.launch {
            repo.setStatus(reminder.id, target)
                .onSuccess { if (notify) events.send(RemindersEvent.Completed(reminder)) }
                .onFailure { e -> events.send(RemindersEvent.Failed(e.message ?: "操作失败")) }
        }
    }

    fun create(title: String, localDue: String, repeat: Repeat, note: String?) {
        status.update { it.copy(saving = true) }
        viewModelScope.launch {
            repo.create(title, localDue, repeat, note)
                .onSuccess { events.send(RemindersEvent.Created) }
                .onFailure { e -> events.send(RemindersEvent.Failed(e.message ?: "保存失败")) }
            status.update { it.copy(saving = false) }
        }
    }
}
