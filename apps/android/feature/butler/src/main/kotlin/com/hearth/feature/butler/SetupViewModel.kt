package com.hearth.feature.butler

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.GoalRepository
import com.hearth.core.data.repository.SignalRepository
import com.hearth.core.model.Goal
import com.hearth.core.model.GoalTier
import com.hearth.core.model.OnboardingStep
import com.hearth.core.model.ProfileFact
import com.hearth.core.model.SourceNeed
import com.hearth.core.signals.PresenceMonitor
import com.hearth.core.signals.SignalSettings
import com.hearth.core.signals.SignalUpload
import com.hearth.core.signals.SmsBackfill
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * 家庭档案的固定问题（docs/BUTLER_VISION.md 第 10 章“入职”）。
 * 只问管家做事真正需要的；其余在日常对话中逐步补充。
 */
data class ProfileQuestion(val category: String, val key: String, val hint: String)

val PROFILE_QUESTIONS = listOf(
    ProfileQuestion("家庭", "成员", "例如：我、老婆、儿子（10 岁）、我妈"),
    ProfileQuestion("家庭", "城市", "例如：杭州 西湖区"),
    ProfileQuestion("孩子", "年级与学校", "例如：五年级，文三路小学"),
    ProfileQuestion("孩子", "课外班", "例如：周三晚数学、周六上午游泳"),
    ProfileQuestion("财务", "常用银行卡", "例如：招行信用卡尾号 1234、工行储蓄卡"),
    ProfileQuestion("财务", "固定支出", "例如：房贷每月 15 日、物业费每季度"),
    ProfileQuestion("健康", "需要注意的", "例如：老婆芒果过敏、我妈高血压每天吃药"),
    ProfileQuestion("作息", "上下班", "例如：工作日 8:30 出门、19:00 到家"),
)

data class SetupUiState(
    val loading: Boolean = true,
    val step: OnboardingStep = OnboardingStep.Profile,
    val answers: Map<String, String> = emptyMap(),
    val goals: List<Goal> = emptyList(),
    val maxFocus: Int = 5,
    val sources: List<SourceNeed> = emptyList(),
    val homeWifi: String? = null,
    val saving: Boolean = false,
    val backfilled: Int? = null,
    val error: String? = null,
)

sealed interface SetupEvent {
    data class Message(val text: String) : SetupEvent
    data object Finished : SetupEvent
}

@HiltViewModel
class SetupViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repo: GoalRepository,
    private val signals: SignalRepository,
    private val signalSettings: SignalSettings,
    private val presence: PresenceMonitor,
) : ViewModel() {
    private val _state = MutableStateFlow(SetupUiState())
    val state: StateFlow<SetupUiState> = _state.asStateFlow()
    private val events = Channel<SetupEvent>(Channel.BUFFERED)
    val eventFlow = events.receiveAsFlow()

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            val o = async { repo.onboarding() }
            val p = async { repo.profile() }
            val g = async { repo.overview() }
            val onboarding = o.await()
            val profile = p.await().getOrDefault(emptyList())
            val goals = g.await().getOrNull()
            _state.update {
                it.copy(
                    loading = false,
                    // 已完成入职时从第一步重新走一遍（允许修改）
                    step = onboarding.getOrNull()?.step?.takeIf { s -> s != OnboardingStep.Done } ?: OnboardingStep.Profile,
                    answers = profile.associate { f -> "${f.category}/${f.key}" to f.value },
                    goals = goals?.goals.orEmpty(),
                    maxFocus = goals?.maxFocus ?: 5,
                    sources = onboarding.getOrNull()?.sources.orEmpty(),
                    homeWifi = signalSettings.current().homeWifi,
                    error = onboarding.exceptionOrNull()?.message,
                )
            }
        }
    }

    fun answer(q: ProfileQuestion, value: String) =
        _state.update { it.copy(answers = it.answers + ("${q.category}/${q.key}" to value)) }

    fun saveProfile() = advance(OnboardingStep.Goals) {
        val facts = PROFILE_QUESTIONS.mapNotNull { q ->
            _state.value.answers["${q.category}/${q.key}"]?.trim()?.takeIf { it.isNotEmpty() }?.let { ProfileFact(q.category, q.key, it) }
        }
        // 保留不在固定问题里的档案（来自对话或其他设备）
        val existing = repo.profile().getOrDefault(emptyList()).filterNot { f -> PROFILE_QUESTIONS.any { it.category == f.category && it.key == f.key } }
        repo.saveProfile(existing + facts).map { }
    }

    fun toggleFocus(goal: Goal) {
        val target = if (goal.effectiveTier == GoalTier.Focus) GoalTier.Watch else GoalTier.Focus
        viewModelScope.launch {
            repo.setTier(goal.id, target)
                .onSuccess { g -> _state.update { s -> s.copy(goals = s.goals.map { if (it.id == g.id) g.copy(activity = it.activity) else it }) } }
                .onFailure { e -> events.send(SetupEvent.Message(e.message ?: "操作失败")) }
        }
    }

    fun confirmGoals() = advance(OnboardingStep.Permissions) {
        // 目标调整后需要的信息来源会变，重新拉一次
        repo.onboarding().onSuccess { o -> _state.update { it.copy(sources = o.sources) } }.map { }
    }

    /** 把当前连接的 Wi-Fi 设为家里的（需要定位权限）。 */
    fun useCurrentWifiAsHome() {
        viewModelScope.launch {
            val ssid = presence.currentSsid(context)
            if (ssid == null) {
                events.send(SetupEvent.Message("读不到 Wi-Fi 名称：请先连上家里的 Wi-Fi，并允许位置权限"))
                return@launch
            }
            signalSettings.setHomeWifi(ssid)
            presence.start(context)
            _state.update { it.copy(homeWifi = ssid) }
        }
    }

    /** 日历授权后立即同步一次（之后由后台同步每 15 分钟一次）。 */
    fun syncCalendarNow() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            com.hearth.core.signals.CalendarReader.read(context)?.let { signals.syncCalendar(it) }
        }
    }

    /** 导入近 30 天的服务类短信，让管家马上有东西可做（账单、快递、行程）。 */
    fun backfillSms() {
        viewModelScope.launch {
            _state.update { it.copy(saving = true) }
            val list = withContext(Dispatchers.IO) { runCatching { SmsBackfill.read(context) }.getOrDefault(emptyList()) }
            signals.capture(list)
            SignalUpload.soon(context)
            _state.update { it.copy(saving = false, backfilled = list.size) }
        }
    }

    fun finish() = advance(OnboardingStep.Done) {
        presence.start(context)
        SignalUpload.soon(context)
        Result.success(Unit)
    }

    fun back() = _state.update {
        it.copy(step = when (it.step) {
            OnboardingStep.Goals -> OnboardingStep.Profile
            OnboardingStep.Permissions -> OnboardingStep.Goals
            else -> it.step
        })
    }

    private fun advance(next: OnboardingStep, work: suspend () -> Result<Unit>) {
        _state.update { it.copy(saving = true) }
        viewModelScope.launch {
            val r = work().mapCatching { repo.setOnboarding(next).getOrThrow() }
            _state.update { it.copy(saving = false, step = if (r.isSuccess) next else it.step) }
            r.onFailure { e -> events.send(SetupEvent.Message(e.message ?: "保存失败")) }
            if (r.isSuccess && next == OnboardingStep.Done) events.send(SetupEvent.Finished)
        }
    }
}
