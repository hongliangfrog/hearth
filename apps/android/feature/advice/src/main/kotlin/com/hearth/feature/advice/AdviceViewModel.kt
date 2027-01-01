package com.hearth.feature.advice

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.hearth.core.data.repository.AdviceRepository
import com.hearth.core.data.repository.AdviceSubjectRef
import com.hearth.core.model.AdviceViewDto
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AdviceViewModel @Inject constructor(
    private val repo: AdviceRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {
    private val route = savedStateHandle.toRoute<AdviceDestination>()
    private val ref = AdviceSubjectRef(route.kind, route.id, route.title)

    private val _state = MutableStateFlow(AdviceUiState())
    val state: StateFlow<AdviceUiState> = _state.asStateFlow()
    private val events = Channel<AdviceEvent>(Channel.BUFFERED)
    val eventFlow = events.receiveAsFlow()

    private var adviceId: String = ""
    private var pollStartedAt: Long = 0L

    init {
        open(regenerate = false)
    }

    /** POST /advice：拿到 adviceId 后，就绪就直接读、生成中进骨架并轮询。 */
    fun open(regenerate: Boolean) {
        _state.update { it.copy(phase = AdvicePhase.Opening, error = null, timedOut = false) }
        viewModelScope.launch {
            repo.open(ref, refresh = regenerate).fold(
                onSuccess = { o ->
                    adviceId = o.adviceId
                    when {
                        o.status == "generating" -> startSkeleton(o.adviceId)
                        o.status == "failed" -> _state.update { it.copy(phase = AdvicePhase.Failed, error = "这份建议没生成出来，要不再试一次？") }
                        else -> loadView(o.adviceId) // ready：直接读最新一版
                    }
                },
                onFailure = { e -> _state.update { it.copy(phase = AdvicePhase.Failed, error = e.message ?: "这件事现在取不到专家建议") } },
            )
        }
    }

    /** 生成中：骨架屏 + 每 3 秒 GET 一次，最多 3 分钟（B-14）。 */
    private fun startSkeleton(id: String) {
        pollStartedAt = System.currentTimeMillis()
        _state.update { it.copy(phase = AdvicePhase.Skeleton, timedOut = false) }
        viewModelScope.launch {
            while (true) {
                delay(ADVICE_POLL_INTERVAL_MS)
                val elapsed = System.currentTimeMillis() - pollStartedAt
                val view = repo.view(id).getOrNull()
                val timedOut = pollTimedOut(elapsed)
                if (!shouldKeepPolling(view, elapsed)) {
                    _state.update { it.copy(view = view ?: it.view, timedOut = timedOut, phase = phaseForView(view ?: it.view, timedOut)) }
                    break
                }
                _state.update { it.copy(view = view ?: it.view, phase = AdvicePhase.Skeleton) }
            }
        }
    }

    /** GET /advice/:id（可带版本号）；解不了进入失败态。 */
    fun loadView(id: String, version: Int? = null) {
        viewModelScope.launch {
            repo.view(id, version).fold(
                onSuccess = { v ->
                    _state.update {
                        it.copy(
                            view = v,
                            conversationId = v.conversationId.ifBlank { it.conversationId },
                            selectedVersion = version ?: v.version,
                            phase = phaseForView(v, it.timedOut),
                        )
                    }
                },
                onFailure = { e -> _state.update { it.copy(phase = AdvicePhase.Failed, error = e.message ?: "这份建议读不出来") } },
            )
        }
    }

    /** 版本切换（顶部「第 N 版 ▾」）。 */
    fun selectVersion(version: Int) {
        if (version == _state.value.selectedVersion || adviceId.isEmpty()) return
        _state.update { it.copy(phase = AdvicePhase.Opening) }
        loadView(adviceId, version)
    }

    fun togglePerspective(index: Int) =
        _state.update { it.copy(expanded = if (index in it.expanded) it.expanded - index else it.expanded + index) }

    fun toggleEvidence() = _state.update { it.copy(showEvidence = !it.showEvidence) }

    /** 一键执行行动计划第 index 步；成功后回读最新一版（可能新增提醒，也让结果落地）。 */
    fun runPlan(index: Int) {
        if (adviceId.isEmpty() || index in _state.value.busySteps) return
        _state.update { it.copy(busySteps = it.busySteps + index) }
        viewModelScope.launch {
            repo.runPlan(adviceId, index).fold(
                onSuccess = { r ->
                    _state.update { it.copy(busySteps = it.busySteps - index) }
                    events.send(AdviceEvent.Message(if (r.result.isNotBlank()) r.result else if (r.ok) "已排好" else "没办成，请重试"))
                    if (r.ok) loadView(adviceId, _state.value.selectedVersion)
                },
                onFailure = { e ->
                    _state.update { it.copy(busySteps = it.busySteps - index) }
                    events.send(AdviceEvent.Message(e.message ?: "没办成，请重试"))
                },
            )
        }
    }

    /** 底部「一键排好」：顺序执行全部可一键执行的步骤，汇总成功条数。 */
    fun runAll() {
        val indexes = actionableStepIndexes(_state.value.view)
        if (indexes.isEmpty() || _state.value.runningAll || adviceId.isEmpty()) return
        _state.update { it.copy(runningAll = true, busySteps = it.busySteps + indexes.toSet()) }
        viewModelScope.launch {
            var ok = 0
            val fails = mutableListOf<String>()
            for (i in indexes) {
                repo.runPlan(adviceId, i).fold(
                    onSuccess = { r -> if (r.ok) ok++ else fails.add(r.result) },
                    onFailure = { e -> fails.add(e.message ?: "失败") },
                )
            }
            _state.update { it.copy(runningAll = false, busySteps = it.busySteps - indexes.toSet()) }
            val text = if (fails.isEmpty()) "已排好 $ok 条" else "已排好 $ok 条，${fails.size} 条没成：${fails.joinToString("；")}"
            events.send(AdviceEvent.Message(text))
            if (ok > 0) loadView(adviceId, _state.value.selectedVersion)
        }
    }

    /** 重新生成一版（过期横幅 / 失败态里的「重新看一下」）。 */
    fun regenerate() = open(regenerate = true)

    /** 继续讨论：打开绑定会话；question 非空则预填这句话。 */
    fun discussionTarget(question: String?): Pair<String, String?>? {
        val cid = _state.value.conversationId.ifBlank { _state.value.view?.conversationId.orEmpty() }
        if (cid.isBlank()) return null
        return cid to question
    }
}

sealed interface AdviceEvent {
    data class Message(val text: String) : AdviceEvent
}

data class AdviceUiState(
    val phase: AdvicePhase = AdvicePhase.Opening,
    val view: AdviceViewDto? = null,
    val conversationId: String = "",
    val selectedVersion: Int = 0,
    val expanded: Set<Int> = emptySet(),
    val showEvidence: Boolean = false,
    val busySteps: Set<Int> = emptySet(),
    val runningAll: Boolean = false,
    val timedOut: Boolean = false,
    val error: String? = null,
)
