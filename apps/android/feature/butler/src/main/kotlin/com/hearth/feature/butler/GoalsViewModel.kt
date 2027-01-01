package com.hearth.feature.butler

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.GoalRepository
import com.hearth.core.model.Goal
import com.hearth.core.model.GoalTier
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class GoalsUiState(
    val loading: Boolean = true,
    val error: String? = null,
    val goals: List<Goal> = emptyList(),
    val domains: Map<String, String> = emptyMap(),
    val maxFocus: Int = 5,
    /** 能力已达标、可以唤醒的休眠目标 */
    val wakeable: List<Goal> = emptyList(),
    val busy: Set<String> = emptySet(),
) {
    val focusCount: Int get() = goals.count { it.effectiveTier == GoalTier.Focus }
    fun byTier(t: GoalTier) = goals.filter { it.effectiveTier == t }
}

@HiltViewModel
class GoalsViewModel @Inject constructor(private val repo: GoalRepository) : ViewModel() {
    private val _state = MutableStateFlow(GoalsUiState())
    val state: StateFlow<GoalsUiState> = _state.asStateFlow()
    private val messages = Channel<String>(Channel.BUFFERED)
    val messageFlow = messages.receiveAsFlow()

    init {
        load()
    }

    fun load() {
        _state.update { it.copy(error = null) }
        viewModelScope.launch {
            val o = async { repo.overview() }
            val c = async { repo.capabilities() }
            o.await()
                .onSuccess { ov ->
                    _state.update {
                        it.copy(
                            loading = false,
                            goals = ov.goals,
                            domains = ov.domains,
                            maxFocus = ov.maxFocus,
                            wakeable = c.await().getOrNull()?.second ?: emptyList(),
                        )
                    }
                }
                .onFailure { e -> _state.update { it.copy(loading = false, error = e.message) } }
        }
    }

    /** 调整层级；服务端会校验能力与重点上限，失败时把原因原样告诉用户。 */
    fun setTier(goal: Goal, tier: GoalTier?) {
        _state.update { it.copy(busy = it.busy + goal.id) }
        viewModelScope.launch {
            repo.setTier(goal.id, tier)
                .onSuccess { updated ->
                    _state.update { s ->
                        s.copy(
                            goals = s.goals.map { if (it.id == updated.id) updated.copy(activity = it.activity) else it },
                            wakeable = s.wakeable.filterNot { it.id == updated.id && updated.effectiveTier != GoalTier.Dormant },
                            busy = s.busy - goal.id,
                        )
                    }
                    messages.send(
                        when (tier) {
                            null -> "已恢复默认：${updated.effectiveTier.label}"
                            GoalTier.Focus -> "「${goal.title}」设为重点，管家会主动推进"
                            GoalTier.Watch -> "「${goal.title}」改为守望，只在有异常时提醒"
                            GoalTier.Dormant -> "「${goal.title}」已休眠"
                        },
                    )
                }
                .onFailure { e ->
                    _state.update { it.copy(busy = it.busy - goal.id) }
                    messages.send(e.message ?: "操作失败")
                }
        }
    }
}
