package com.hearth.feature.butler

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.ButlerRepository
import com.hearth.core.data.repository.GoalRepository
import com.hearth.core.model.Briefing
import com.hearth.core.model.FeedbackVerdict
import com.hearth.core.model.MatterStatus
import com.hearth.core.model.OnboardingStep
import com.hearth.core.model.SnoozeOption
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class BriefingUiState(
    val briefing: Briefing? = null,
    /** 管家还没入职：显示引导卡片 */
    val needsSetup: Boolean = false,
    /** 轻提示（例如“已复制取件码”），几秒后消失 */
    val message: String? = null,
)

@HiltViewModel
class BriefingViewModel @Inject constructor(
    private val butler: ButlerRepository,
    private val goals: GoalRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(BriefingUiState())
    val state: StateFlow<BriefingUiState> = _state.asStateFlow()
    private var toastJob: Job? = null

    /** 加载失败时保留上一次的简报（区块失败不影响整页）。 */
    fun load() {
        viewModelScope.launch {
            val b = async { butler.briefing() }
            val o = async { goals.onboarding() }
            val onboarding = o.await().getOrNull()
            _state.update {
                it.copy(
                    briefing = b.await().getOrNull() ?: it.briefing,
                    needsSetup = onboarding != null && onboarding.step != OnboardingStep.Done,
                )
            }
        }
    }

    fun completeMatter(id: String) {
        // 乐观更新：立即从简报中移除
        _state.update { s -> s.copy(briefing = s.briefing?.let { b -> b.copy(items = b.items.filterNot { it.id == id }) }) }
        viewModelScope.launch {
            butler.setMatterStatus(id, MatterStatus.Done)
                .onSuccess { toast("已完成") }
                .onFailure { e ->
                    toast(e.message ?: "操作失败")
                    load()
                }
        }
    }

    /** 勾选一步（乐观更新）；全部完成时事务从简报收起。 */
    fun toggleStep(matterId: String, index: Int, done: Boolean) {
        _state.update { s ->
            s.copy(
                briefing = s.briefing?.let { b ->
                    b.copy(
                        items = b.items.map { item ->
                            if (item.id != matterId) item
                            else item.copy(steps = item.steps.mapIndexed { i, st -> if (i == index) st.copy(done = done) else st })
                        },
                    )
                },
            )
        }
        viewModelScope.launch {
            butler.setStep(matterId, index, done)
                .onSuccess { m ->
                    if (m.status == MatterStatus.Done) {
                        _state.update { s -> s.copy(briefing = s.briefing?.let { b -> b.copy(items = b.items.filterNot { it.id == matterId }) }) }
                        toast("全部完成：${m.title}")
                    }
                }
                .onFailure { e ->
                    toast(e.message ?: "操作失败")
                    load()
                }
        }
    }

    fun feedback(nudgeId: String, verdict: FeedbackVerdict) {
        if (verdict != FeedbackVerdict.Useful) removeNudge(nudgeId)
        viewModelScope.launch {
            butler.feedback(nudgeId, verdict).onSuccess {
                toast(
                    when (verdict) {
                        FeedbackVerdict.Mute -> "以后不再提醒这类事"
                        FeedbackVerdict.Useful -> "收到，会继续这样提醒"
                        else -> "已收起"
                    },
                )
            }
        }
    }

    /** 稍后提醒：先从简报收起，到时间由管家重新提起。 */
    fun snooze(nudgeId: String, option: SnoozeOption) {
        removeNudge(nudgeId)
        viewModelScope.launch {
            butler.snooze(nudgeId, option)
                .onSuccess { toast("好的，${option.label}再提醒你") }
                .onFailure { e ->
                    toast(e.message ?: "操作失败")
                    load()
                }
        }
    }

    private fun removeNudge(nudgeId: String) = _state.update { s ->
        s.copy(
            briefing = s.briefing?.let { b ->
                b.copy(items = b.items.filterNot { it.nudgeId == nudgeId }, alerts = b.alerts.filterNot { it.id == nudgeId })
            },
        )
    }

    /** 用户执行了推送里的动作：告诉管家“这条提醒起作用了”。 */
    fun acted(target: BriefingTarget) {
        val id = target.nudgeId ?: return
        viewModelScope.launch { butler.feedback(id, FeedbackVerdict.Acted) }
    }

    fun toast(text: String) {
        toastJob?.cancel()
        _state.update { it.copy(message = text) }
        toastJob = viewModelScope.launch {
            delay(2500)
            _state.update { it.copy(message = null) }
        }
    }
}
