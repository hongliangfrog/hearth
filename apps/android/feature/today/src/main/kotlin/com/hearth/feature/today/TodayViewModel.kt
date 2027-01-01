package com.hearth.feature.today

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.ChatRepository
import com.hearth.core.data.repository.InboxRepository
import com.hearth.core.data.repository.ReminderRepository
import com.hearth.core.model.Conversation
import com.hearth.core.model.HearthException
import com.hearth.core.model.PendingAction
import com.hearth.core.model.Reminder
import com.hearth.core.model.ReminderStatus
import com.hearth.core.model.CardDto
import com.hearth.core.ui.PresentedCard
import com.hearth.core.ui.afterAction
import com.hearth.core.ui.afterUndo
import com.hearth.core.ui.kindName
import com.hearth.core.ui.onStart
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

data class TodayUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val pending: List<PendingAction> = emptyList(),
    val busyIds: Set<String> = emptySet(),
    val reminders: List<Reminder> = emptyList(),
    val conversations: List<Conversation> = emptyList(),
    val error: String? = null,
    /** 下拉刷新次数，传给扩展区块 */
    val refreshKey: Int = 0,
    /** 今天剩下的日程（本机日历，已授权时） */
    val events: List<com.hearth.core.model.CalendarEvent> = emptyList(),
    /** 开着哪几段简报（morning / noon / evening），本机偏好 */
    val briefPeriods: Set<String> = setOf("morning", "noon", "evening"),
    /** 管家今天的判断（R06 B-8）：GET /cards?surface=today 的呈现卡；第一张作主卡 */
    val cards: List<PresentedCard> = emptyList(),
    /** R06 M7 B-11：本页对象的建议版本徽标，键为 "kind:id"（批量查 /advice/summary，未生成的不在表里） */
    val adviceBadges: Map<String, com.hearth.core.model.AdviceBadgeDto> = emptyMap(),
)

/** 交代结果的一句话（与服务端 capture 的 kind 对应）。 */
internal fun captureMessage(r: com.hearth.core.model.CaptureResult, time: com.hearth.core.ui.TimeFormat? = null): String = when (r.kind) {
    "reminder" -> {
        val whenText = r.dueAt?.let { iso -> time?.dueLabel(iso) }?.let { "$it " }.orEmpty()
        val repeatText = when (r.repeat) {
            "daily" -> "（每天）"
            "weekly" -> "（每周）"
            "monthly" -> "（每月）"
            "yearly" -> "（每年）"
            else -> ""
        }
        "好的，${whenText}提醒你：${r.matter?.title.orEmpty()}$repeatText"
    }
    "parcel" -> "记下了快递：${r.matter?.title.orEmpty()}"
    "bill" -> "记下了账单，到期前提醒你"
    "trip" -> "记下了行程：${r.matter?.title.orEmpty()}"
    "appointment" -> "记下了预约，会提前提醒你"
    "payment" -> "记了一笔账"
    "dropped" -> "这是验证码，没有保存"
    "queued" -> "现在连不上家里的管家，已记下；联网后自动交给它"
    else -> "收到，管家在整理：${r.matter?.title.orEmpty()}".trimEnd('：')
}

/** 像问题的输入交给对话，其余交给管家记下。 */
internal fun looksLikeQuestion(text: String): Boolean {
    val t = text.trim()
    return t.endsWith("?") || t.endsWith("？") ||
        Regex("^(怎么|为什么|什么|哪|几|多少|是不是|能不能|有没有|帮我查|查一下|看看|我.*(吗|呢)$)").containsMatchIn(t) ||
        Regex("(吗|呢|么)$").containsMatchIn(t)
}

sealed interface TodayEvent {
    data class Message(val text: String) : TodayEvent
    data class Completed(val reminder: Reminder) : TodayEvent
    /** 随手交代的结果：界面按家庭时区格式化文案 */
    data class Captured(val result: com.hearth.core.model.CaptureResult) : TodayEvent
    /** 卡片 ask 按钮：打开新对话并预填这句话（R06 B-10） */
    data class Ask(val prompt: String) : TodayEvent
    /** 卡片 open 按钮：手机内跳转到某类对象（R06 B-10） */
    data class Open(val target: String, val id: String?) : TodayEvent
}

@HiltViewModel
class TodayViewModel @Inject constructor(
    private val inbox: InboxRepository,
    private val reminders: ReminderRepository,
    private val chat: ChatRepository,
    private val butler: com.hearth.core.data.repository.ButlerRepository,
    private val advice: com.hearth.core.data.repository.AdviceRepository,
    private val prefs: com.hearth.core.data.prefs.AppPreferences,
    /** 智能体团队：Today 的时间骨架卡由大总管来说，空的一天由事务秘书来说（2026-11-01 精装修） */
    private val roster: com.hearth.core.data.team.AgentRoster,
    /**
     * 提醒双保险（需求 15.2）：真正的执行体在 app 模块（它要碰 AlarmManager），
     * 本页只认 core:data 里的接口；没接上时本页其余功能不受影响。
     */
    private val mirror: com.hearth.core.data.mirror.MirrorSyncRunner? = null,
) : ViewModel() {
    private val _state = MutableStateFlow(TodayUiState())
    val state: StateFlow<TodayUiState> = _state.asStateFlow()

    /** 时间骨架卡上「谁在说」 */
    val chief: com.hearth.core.data.team.AgentDef get() = roster.chief

    /** 「今天没有安排」那张卡上的人（事务秘书管日程和要办的事；没上岗就不放头像） */
    val calmHost: com.hearth.core.data.team.AgentDef? get() = roster.get(com.hearth.core.data.team.AgentRoster.AFFAIRS)?.takeIf { it.onDuty }
    private val events = Channel<TodayEvent>(Channel.BUFFERED)
    val eventFlow = events.receiveAsFlow()

    init {
        // 简报开关是本机偏好，改了立刻反映到顶部标题
        viewModelScope.launch {
            prefs.briefPeriodsEnabled.collect { set -> _state.update { it.copy(briefPeriods = set) } }
        }
    }

    /** 开 / 关一段简报（需求 11.6）。先改界面，再写偏好，写失败下次进来还是旧的（不谎报）。 */
    fun setBriefPeriod(period: BriefPeriod, on: Boolean) {
        _state.update { s ->
            s.copy(briefPeriods = if (on) s.briefPeriods + period.keyName else s.briefPeriods - period.keyName)
        }
        viewModelScope.launch {
            runCatching { prefs.setBriefPeriodEnabled(period.keyName, on) }
                .onFailure { events.send(TodayEvent.Message("简报开关没存住，下次进来可能要再设一次")) }
        }
    }

    fun refresh(pull: Boolean = false) {
        _state.update { it.copy(refreshing = pull, error = null, refreshKey = if (pull) it.refreshKey + 1 else it.refreshKey) }
        // 下拉刷新顺带与服务端的提醒镜像对一次账（不阻塞本页加载）
        viewModelScope.launch { mirror?.sync("today") }
        viewModelScope.launch {
            // 三个区块并行加载，互不阻塞；任一失败只影响自己的区块
            val p = async { inbox.pending() }
            val r = async { reminders.upcoming() }
            val c = async { chat.conversations() }
            val e = async { butler.calendar(1) }
            // 每天最多 5 张（D4）：配对家里、走 hearthd 的 /cards 时也在这里兜住
            val cd = async { butler.cards("today", limit = TODAY_CARD_MAX) }
            val pending = p.await()
            val upcoming = r.await()
            val convs = c.await()
            val cardsRes = cd.await()
            val nowMs = System.currentTimeMillis()
            e.await().onSuccess { list ->
                _state.update { s ->
                    // 只留还没结束的
                    s.copy(events = list.filter { ev -> runCatching { java.time.Instant.parse(ev.endAt).toEpochMilli() > nowMs }.getOrDefault(true) })
                }
            }
            val error = listOf(pending, upcoming, convs).firstNotNullOfOrNull { it.exceptionOrNull()?.message }
            _state.update { s ->
                s.copy(
                    loading = false,
                    refreshing = false,
                    pending = pending.getOrDefault(s.pending),
                    reminders = upcoming.getOrDefault(s.reminders),
                    conversations = convs.getOrDefault(s.conversations).take(3),
                    cards = cardsRes.getOrDefault(emptyList()).take(TODAY_CARD_MAX).map { toPresented(it) },
                    error = if (pending.isFailure && upcoming.isFailure && convs.isFailure) error else null,
                )
            }
            // R06 M7 B-11：卡片与提醒都有服务端 id，批量查它们的建议版本徽标（失败不阻塞本页，静默留空）
            val badgeRefs = cardsRes.getOrDefault(emptyList()).map { com.hearth.core.data.repository.AdviceSubjectRef("card", it.id, it.headline) } +
                upcoming.getOrDefault(emptyList()).map { com.hearth.core.data.repository.AdviceSubjectRef("reminder", it.id, it.title) }
            if (badgeRefs.isNotEmpty()) {
                advice.badges(badgeRefs).onSuccess { map -> _state.update { it.copy(adviceBadges = it.adviceBadges + map) } }
            }
        }
    }

    fun decide(action: PendingAction, approve: Boolean) {
        _state.update { it.copy(busyIds = it.busyIds + action.id) }
        viewModelScope.launch {
            inbox.decide(action.id, approve)
                .onSuccess { result ->
                    _state.update { s -> s.copy(pending = s.pending.filterNot { it.id == action.id }, busyIds = s.busyIds - action.id) }
                    val text = when {
                        !approve -> "已取消这项操作"
                        result.status == "approved" -> "已完成：${action.preview}"
                        else -> result.result ?: "执行失败"
                    }
                    events.send(TodayEvent.Message(text))
                    if (approve) refreshReminders()
                }
                .onFailure { e ->
                    _state.update { s -> s.copy(busyIds = s.busyIds - action.id) }
                    // 409：已被处理或过期，直接从列表移除
                    if ((e as? HearthException)?.status == 409) {
                        _state.update { s -> s.copy(pending = s.pending.filterNot { it.id == action.id }) }
                    }
                    events.send(TodayEvent.Message(e.message ?: "操作失败"))
                }
        }
    }

    fun complete(reminder: Reminder) = setStatus(reminder, ReminderStatus.Done, notify = true)

    fun undoComplete(reminder: Reminder) = setStatus(reminder, ReminderStatus.Active, notify = false)

    /** 推迟（R001 今日脉搏）：乐观移除，服务端推迟后刷新列表。 */
    fun snooze(reminder: Reminder, minutes: Int = 60) {
        _state.update { s -> s.copy(reminders = s.reminders.filterNot { it.id == reminder.id }) }
        viewModelScope.launch {
            reminders.snooze(reminder.id, minutes)
                .onSuccess { events.send(TodayEvent.Message("已推迟 ${snoozeText(minutes)}：${reminder.title}")) }
                .onFailure { e -> events.send(TodayEvent.Message(e.message ?: "推迟失败")) }
            refreshReminders()
        }
    }

    /** 智能推迟：今晚 / 明早 / 周末，按家庭时区算出分钟数。 */
    fun snoozeTo(reminder: Reminder, preset: SnoozePreset, zone: java.time.ZoneId) =
        snooze(reminder, snoozeMinutes(preset, java.time.Instant.now(), zone))

    /** 一键把所有已逾期的事推到某个时刻（乐观移除，逐条提交，失败的下次刷新会回来）。 */
    fun snoozeOverdue(preset: SnoozePreset, zone: java.time.ZoneId) {
        val now = java.time.Instant.now()
        val overdue = _state.value.reminders.filter { r -> runCatching { java.time.Instant.parse(r.dueAt).isBefore(now) }.getOrDefault(false) }
        if (overdue.isEmpty()) return
        val minutes = snoozeMinutes(preset, now, zone)
        val ids = overdue.map { it.id }.toSet()
        _state.update { s -> s.copy(reminders = s.reminders.filterNot { it.id in ids }) }
        viewModelScope.launch {
            var ok = 0
            for (r in overdue) if (reminders.snooze(r.id, minutes).isSuccess) ok++
            events.send(TodayEvent.Message(if (ok > 0) bulkSnoozeMessage(ok, preset) else "推迟失败，稍后再试"))
            refreshReminders()
        }
    }

    private fun snoozeText(minutes: Int): String = when {
        minutes >= 24 * 60 && minutes % (24 * 60) == 0 -> "${minutes / (24 * 60)} 天"
        minutes >= 120 -> "${minutes / 60} 小时"
        minutes % 60 == 0 -> "${minutes / 60} 小时"
        else -> "$minutes 分钟"
    }

    private fun setStatus(reminder: Reminder, status: ReminderStatus, notify: Boolean) {
        // 乐观更新：完成后先从列表移除
        if (status == ReminderStatus.Done) _state.update { s -> s.copy(reminders = s.reminders.filterNot { it.id == reminder.id }) }
        viewModelScope.launch {
            reminders.setStatus(reminder.id, status)
                .onSuccess {
                    if (notify) events.send(TodayEvent.Completed(reminder))
                    if (status == ReminderStatus.Active) refreshReminders()
                }
                .onFailure { e ->
                    refreshReminders()
                    events.send(TodayEvent.Message(e.message ?: "操作失败"))
                }
        }
    }

    private suspend fun refreshReminders() {
        reminders.upcoming().onSuccess { list -> _state.update { it.copy(reminders = list) } }
    }

    /** 服务端回拉的卡用它的落库 result 初始化（done 卡能显上次结果）。 */
    private fun toPresented(c: CardDto): PresentedCard = PresentedCard(c, result = c.result)

    /**
     * 卡片按钮（R06 B-10）：先转圈，3 秒内回写。ask 发事请界面开新对话并预填；
     * open 发事请界面内跳转；tool/batch/deep 成功后刷新提醒列表（建了提醒会马上多出来）。
     */
    fun cardAction(cardId: String, actionIndex: Int) {
        val pc = _state.value.cards.firstOrNull { it.card.id == cardId } ?: return
        val action = pc.card.actions.getOrNull(actionIndex) ?: return
        if (pc.busy || pc.dismissed) return
        val kind = action.doIt.kindName()
        updateCard(cardId) { it.onStart() }
        viewModelScope.launch {
            butler.cardAction(cardId, actionIndex).fold(
                onSuccess = { res ->
                    val prompt = res.prompt
                    val open = res.open
                    if (kind == "ask" && !prompt.isNullOrBlank()) events.send(TodayEvent.Ask(prompt))
                    if (kind == "open" && open != null) events.send(TodayEvent.Open(open.target, open.id))
                    updateCard(cardId) { it.afterAction(res.ok, res.result, res.undo.firstOrNull(), kind) }
                    if (res.ok && kind != "ask" && kind != "open") refreshReminders()
                },
                onFailure = { e -> updateCard(cardId) { it.copy(busy = false, result = e.message ?: "没办成，请重试") } },
            )
        }
    }

    /** 收起一张卡（走 dismiss 接口，不静默）。 */
    fun cardDismiss(cardId: String) {
        val pc = _state.value.cards.firstOrNull { it.card.id == cardId } ?: return
        if (pc.dismissed) return
        updateCard(cardId) { it.copy(busy = true) }
        viewModelScope.launch {
            butler.cardDismiss(cardId)
            updateCard(cardId) { it.copy(busy = false, dismissed = true) }
        }
    }

    /** 撤销一张卡刚做成的事（有 undo 项时）；撤完刷新提醒。 */
    fun cardUndo(cardId: String) {
        val pc = _state.value.cards.firstOrNull { it.card.id == cardId } ?: return
        val journalId = pc.undoJournalId ?: return
        updateCard(cardId) { it.copy(busy = true) }
        viewModelScope.launch {
            butler.undo(journalId)
                .onSuccess { text -> updateCard(cardId) { it.afterUndo(text) }; refreshReminders() }
                .onFailure { e -> updateCard(cardId) { it.copy(busy = false, result = e.message ?: "撤销失败") } }
        }
    }

    private fun updateCard(cardId: String, f: (PresentedCard) -> PresentedCard) =
        _state.update { s -> s.copy(cards = s.cards.map { if (it.card.id == cardId) f(it) else it }) }
}

/** Today 卡片上限（与手机端 TodayCurator.DAILY_MAX 一致；feature 不依赖 core/data 的大脑包，这里单列）。 */
internal const val TODAY_CARD_MAX = 5
