package com.hearth.core.data.repository

import com.hearth.core.data.local.SignalDao
import com.hearth.core.data.local.toEntity
import com.hearth.core.data.local.toModel
import com.hearth.core.data.signals.PrivacyGuard
import com.hearth.core.data.signals.SignalFilter
import com.hearth.core.model.Briefing
import com.hearth.core.model.CardDto
import com.hearth.core.model.CardParser
import com.hearth.core.model.Capability
import com.hearth.core.model.FeedbackVerdict
import com.hearth.core.model.FinanceSummary
import com.hearth.core.model.Goal
import com.hearth.core.model.GoalTier
import com.hearth.core.model.GoalsOverview
import com.hearth.core.model.HearthException
import com.hearth.core.model.Matter
import com.hearth.core.model.MatterStatus
import com.hearth.core.model.Onboarding
import com.hearth.core.model.OnboardingStep
import com.hearth.core.model.ProfileFact
import com.hearth.core.model.RawSignal
import com.hearth.core.model.CaptureResult
import com.hearth.core.model.JournalEntry
import com.hearth.core.model.SnoozeOption
import com.hearth.core.network.CaptureBody
import com.hearth.core.network.CardActionResult
import com.hearth.core.network.DismissBody
import com.hearth.core.network.FeedbackBody
import com.hearth.core.network.SnoozeBody
import com.hearth.core.network.HearthApi
import com.hearth.core.network.MatterPatch
import com.hearth.core.network.OnboardingBody
import com.hearth.core.network.PresenceBody
import com.hearth.core.network.ProfileResponse
import com.hearth.core.network.SignalsBody
import com.hearth.core.network.TierBody
import com.hearth.core.network.apiCall
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 信号：采集 → 本机队列 → 批量上传。
 * 采集端（通知监听、短信接收）只调用 [capture]，不关心网络；上传由后台任务调用 [flush]。
 */
@Singleton
class SignalRepository @Inject constructor(
    private val api: HearthApi,
    private val dao: SignalDao,
    private val json: Json,
) {
    private val flushLock = Mutex()

    /** 上传手机日历（整窗替换）。内容没变时不重复上传。 */
    suspend fun syncCalendar(window: com.hearth.core.model.CalendarWindow): Result<Unit> {
        val digest = window.events.hashCode()
        if (digest == lastCalendarDigest) return Result.success(Unit)
        return apiCall(json) { api.putCalendar(window) }.onSuccess { lastCalendarDigest = digest }
    }

    @Volatile private var lastCalendarDigest: Int? = null

    /** 入队（验证码在这里再兜底过滤一次）。 */
    suspend fun capture(signals: List<RawSignal>) {
        // 端侧隐私网关（docs/LEAP.md L5.10）：身份证、银行卡、密码等在入队前就打码，原文不落本机队列
        val clean = signals
            // 像诈骗的（「提供验证码解冻」）要留着给诈骗识别，验证码数字已在 SignalFilter.smsToCapture 打码
            .filterNot { SignalFilter.isOtp(it.text) && !com.hearth.core.data.brain.FraudRules.assess(it.text, it.sender).isFraud }
            .map {
                it.copy(
                    title = it.title?.let(PrivacyGuard::scrubText),
                    text = SignalFilter.clip(PrivacyGuard.scrubText(it.text)),
                )
            }
        if (clean.isNotEmpty()) dao.enqueue(clean.map { it.toEntity() })
    }

    suspend fun pending(): Int = dao.count()

    /**
     * 上传队列中的信号，返回本次上传条数。
     * 4xx（除 401/429）视为内容问题：计入失败次数，3 次后丢弃；网络错误原样返回给调用方重试。
     */
    suspend fun flush(): Result<Int> = flushLock.withLock {
        var total = 0
        while (true) {
            val batch = dao.batch(BATCH)
            if (batch.isEmpty()) break
            val ids = batch.map { it.sourceId }
            val r = apiCall(json) { api.uploadSignals(SignalsBody(batch.map { it.toModel() })) }
            val e = r.exceptionOrNull() as? HearthException
            when {
                r.isSuccess -> {
                    dao.delete(ids)
                    total += batch.size
                }
                e != null && e.status in 400..499 && e.status != 401 && e.status != 429 -> {
                    dao.bumpAttempts(ids)
                    dao.dropPoisoned(MAX_ATTEMPTS)
                    return@withLock Result.failure(e)
                }
                else -> return@withLock Result.failure(e ?: IllegalStateException("upload failed"))
            }
            if (batch.size < BATCH) break
        }
        Result.success(total)
    }

    suspend fun clear() = dao.clear()

    private companion object {
        const val BATCH = 100
        const val MAX_ATTEMPTS = 3
    }
}

/** 管家：简报、事务、推送反馈、情境、记账。 */
@Singleton
class ButlerRepository @Inject constructor(
    private val api: HearthApi,
    private val json: Json,
    private val offlineOps: com.hearth.core.data.sync.OfflineOps,
    private val quick: com.hearth.core.data.offline.OfflineQuickRecord,
) {
    suspend fun briefing(): Result<Briefing> = apiCall(json) { api.briefing() }

    /** 拉某版面（today/chat）仍有效的卡；逐张手动解析，解不了的跳过。 */
    suspend fun cards(surface: String = "today", limit: Int = 10): Result<List<CardDto>> =
        apiCall(json) { api.cards(surface, limit).cards.mapNotNull { CardParser.parseCard(it as? JsonObject) } }

    /** 点卡片按钮（无请求体），返回确定性执行结果。 */
    suspend fun cardAction(id: String, index: Int): Result<CardActionResult> =
        apiCall(json) { api.cardAction(id, index) }

    /** 收起卡片；mute 非空时顺带按 topic/24h/until_change 静默。 */
    suspend fun cardDismiss(id: String, mute: String? = null): Result<Unit> =
        apiCall(json) { api.cardDismiss(id, DismissBody(mute)) }.map { }

    suspend fun matters(status: String = "open"): Result<List<Matter>> = apiCall(json) { api.matters(status).matters }

    suspend fun setMatterStatus(id: String, status: MatterStatus): Result<Matter> =
        apiCall(json) { api.updateMatter(id, MatterPatch(status)) }

    /** 接下来 days 天的日程（手机日历同步到家里的镜像）。 */
    suspend fun calendar(days: Int = 1): Result<List<com.hearth.core.model.CalendarEvent>> =
        apiCall(json) { api.calendar(days).events }

    /** 勾选事务的一步；返回的事务状态为 done 时表示全部完成。 */
    suspend fun setStep(matterId: String, index: Int, done: Boolean): Result<Matter> =
        apiCall(json) { api.setMatterStep(matterId, com.hearth.core.network.StepBody(index, done)) }

    /** 决定题拍板（POST /api/v1/matters/:id/decide）：选项必须是事务里给出的那几个。 */
    suspend fun decideMatter(matterId: String, option: String): Result<Matter> =
        apiCall(json) { api.decideMatter(matterId, com.hearth.core.network.DecideBody(option)) }

    /** 撤销管家做的一件事（对话卡片、管家日志共用）。返回一句说明。 */
    suspend fun undo(journalId: String): Result<String> =
        apiCall(json) { api.undoJournal(journalId).summary ?: "已撤销" }

    /** 拉取 since 之后要弹出的通知。 */
    suspend fun outbox(since: String?): Result<com.hearth.core.model.OutboxResponse> =
        apiCall(json) { api.outbox(since) }

    suspend fun feedback(nudgeId: String, verdict: FeedbackVerdict): Result<Unit> =
        apiCall(json) { api.nudgeFeedback(nudgeId, FeedbackBody(verdict)) }

    suspend fun unmute(category: String): Result<Unit> = apiCall(json) { api.unmute(category) }

    suspend fun snooze(nudgeId: String, option: SnoozeOption): Result<Unit> =
        apiCall(json) { api.snooze(nudgeId, SnoozeBody(option.wire)) }

    /** 随手交给管家：分享或快速记录的一段文字。家里连不上时排进离线队列，联网后补交。 */
    suspend fun capture(text: String, source: String = "share"): Result<CaptureResult> {
        val trimmed = text.take(5000)
        val direct = apiCall(json) { api.capture(CaptureBody(trimmed, source)) }
        if (direct.isSuccess) return direct
        val e = direct.exceptionOrNull()
        if (e is HearthException && e.isNetwork) {
            // 离线时先自己认一遍这句话（docs/R05_PLAN.md W11.3）：
            // 认得出一句「明早 8 点提醒我…」就直接排成提醒，不等家里的管家解析；
            // 认不出、或参数不合规，仍按原文入队，联网后交给管家（不丢字）
            when (quick.capture(trimmed)) {
                is com.hearth.core.data.offline.OfflineCapture.Queued -> return Result.success(CaptureResult(kind = "queued"))
                is com.hearth.core.data.offline.OfflineCapture.NotACommand -> Unit
                is com.hearth.core.data.offline.OfflineCapture.Refused -> Unit
            }
            offlineOps.enqueue(
                kind = "capture",
                payload = kotlinx.serialization.json.buildJsonObject {
                    put("text", JsonPrimitive(trimmed))
                    put("source", JsonPrimitive(source))
                    put("at", JsonPrimitive(java.time.Instant.now().toString()))
                },
                clientOpId = java.util.UUID.randomUUID().toString(),
                occurredAt = java.time.Instant.now().toString(),
            )
            // kind=queued：UI 显示「已记下，联网后交给管家」
            return Result.success(CaptureResult(kind = "queued"))
        }
        return direct
    }

    suspend fun journal(days: Int = 7): Result<List<JournalEntry>> = apiCall(json) { api.journal(days).entries }

    /** 对管家做的一件事给反馈（docs/LEAP.md L4.1）：useful / useless / never，never 可附原因。 */
    suspend fun rateJournal(id: String, signal: String, note: String? = null): Result<String> =
        apiCall(json) { api.feedback(com.hearth.core.network.ActionFeedbackBody("journal", id, signal, note?.takeIf { it.isNotBlank() })).signal }

    /** 隐式反馈（L4.2）：通知被点开 / 被划掉。 */
    suspend fun reportSignals(signals: List<com.hearth.core.network.FeedbackSignal>): Result<Unit> =
        if (signals.isEmpty()) Result.success(Unit)
        else apiCall(json) { api.feedbackSignals(com.hearth.core.network.FeedbackSignalsBody(signals)); Unit }

    suspend fun feedbackSummary(days: Int = 7): Result<com.hearth.core.model.FeedbackSummary> =
        apiCall(json) { api.feedbackSummary(days) }

    /** 图片交给管家：base64 编码后的 JPEG / PNG / WebP（调用方负责压缩到合适大小）。 */
    suspend fun captureImage(base64: String, mimeType: String, note: String?): Result<CaptureResult> =
        apiCall(json) { api.captureImage(com.hearth.core.network.CaptureImageBody(base64, mimeType, note?.takeIf { it.isNotBlank() })) }

    suspend fun presence(atHome: Boolean): Result<Int> = apiCall(json) { api.presence(PresenceBody(atHome)).advanced }

    suspend fun finance(days: Int = 30): Result<FinanceSummary> = apiCall(json) { api.financeSummary(days) }

    // ---------------- 家庭成员（docs/PRODUCT_BACKLOG.md 3F.1） ----------------

    suspend fun members(): Result<List<com.hearth.core.model.FamilyMember>> =
        apiCall(json) { api.members().members.map { it.toModel() } }

    suspend fun addMember(name: String, role: String): Result<com.hearth.core.model.FamilyMember> =
        apiCall(json) { api.addMember(com.hearth.core.network.NewMemberBody(name, role)).toModel() }

    /** 一次性邀请码（24 小时有效）。 */
    suspend fun invite(memberId: String): Result<String> = apiCall(json) { api.inviteMember(memberId).code }

    /** 导入支付宝 / 微信 / 银行导出的账单（已解码为文本）。与短信记账自动去重。 */
    suspend fun importStatement(content: String): Result<com.hearth.core.network.ImportResult> =
        apiCall(json) { api.importStatement(com.hearth.core.network.ImportBody(content = content)) }
}

/** 目标宪章、能力、家庭档案与入职。 */
@Singleton
class GoalRepository @Inject constructor(
    private val api: HearthApi,
    private val json: Json,
) {
    suspend fun overview(): Result<GoalsOverview> = apiCall(json) { api.goals() }

    /** tier 为 null：恢复宪章默认值。 */
    suspend fun setTier(id: String, tier: GoalTier?): Result<Goal> = apiCall(json) {
        api.setGoalTier(id, TierBody(tier?.let { JsonPrimitive(it.wire) } ?: JsonNull))
    }

    suspend fun capabilities(): Result<Pair<List<Capability>, List<Goal>>> =
        apiCall(json) { api.goalCapabilities().let { it.capabilities to it.wakeable } }

    suspend fun profile(): Result<List<ProfileFact>> = apiCall(json) { api.profile().facts }

    suspend fun saveProfile(facts: List<ProfileFact>): Result<List<ProfileFact>> =
        apiCall(json) { api.updateProfile(ProfileResponse(facts)).facts }

    suspend fun onboarding(): Result<Onboarding> = apiCall(json) { api.onboarding() }

    suspend fun setOnboarding(step: OnboardingStep): Result<Onboarding> =
        apiCall(json) { api.setOnboarding(OnboardingBody(step.wire)) }
}

/** 管家任务：交代一件事，后台执行，完成后推送（docs/GAP_ANALYSIS.md 3.1）。 */
@Singleton
class TaskRepository @Inject constructor(
    private val api: HearthApi,
    private val json: Json,
) {
    suspend fun create(prompt: String, engine: String? = null): Result<com.hearth.core.model.ButlerTask> =
        apiCall(json) { api.createTask(com.hearth.core.network.CreateTaskBody(prompt = prompt.trim(), engine = engine)) }

    suspend fun list(): Result<List<com.hearth.core.model.ButlerTask>> = apiCall(json) { api.tasks().tasks }

    suspend fun cancel(id: String): Result<com.hearth.core.model.ButlerTask> = apiCall(json) { api.cancelTask(id) }
}

private fun com.hearth.core.network.HouseholdMember.toModel() =
    com.hearth.core.model.FamilyMember(id = id, name = name, role = role, devices = devices, me = me)

/** 感官与双手、管家工作台（docs/STEWARD.md）。 */
@Singleton
class StewardRepository @Inject constructor(
    private val api: HearthApi,
    private val json: Json,
) {
    suspend fun putManifest(capabilities: List<com.hearth.core.model.DeviceCapabilitySpec>): Result<List<com.hearth.core.model.CapabilityView>> =
        apiCall(json) { api.putManifest(com.hearth.core.model.DeviceManifest(capabilities)).capabilities }

    suspend fun capabilities(): Result<List<com.hearth.core.model.CapabilityView>> =
        apiCall(json) { api.capabilities().capabilities }

    suspend fun setCapability(id: String, enabled: Boolean): Result<com.hearth.core.model.CapabilityView> =
        apiCall(json) { api.setCapability(id, com.hearth.core.network.GrantBody(enabled)) }

    suspend fun observe(items: List<com.hearth.core.model.ObservationInput>): Result<Int> =
        if (items.isEmpty()) Result.success(0)
        else apiCall(json) {
            // 端侧隐私网关（L5.10）：笔记、通讯录、使用情况等观察上传前打码
            val clean = items.take(100).map { o -> o.copy(title = o.title?.let(PrivacyGuard::scrubText), body = PrivacyGuard.scrubText(o.body)) }
            api.observe(com.hearth.core.model.ObservationsBody(clean)).accepted
        }

    suspend fun observeImage(source: String, base64: String, mimeType: String, dedupeKey: String?, occurredAt: String?): Result<Int> =
        apiCall(json) { api.observeImage(com.hearth.core.network.ObserveImageBody(source, base64, mimeType, dedupeKey, occurredAt)).accepted }

    suspend fun commands(): Result<List<com.hearth.core.model.DeviceCommand>> = apiCall(json) { api.deviceCommands().commands }

    suspend fun reportCommand(id: String, ok: Boolean, text: String): Result<Unit> =
        apiCall(json) { api.deviceCommandResult(id, com.hearth.core.network.CommandResultBody(ok, text.take(8000))) }

    suspend fun state(): Result<com.hearth.core.model.StewardState> = apiCall(json) { api.steward() }

    suspend fun deleteNote(id: String): Result<Unit> = apiCall(json) { api.deleteStewardNote(id) }

    suspend fun wake(): Result<Unit> = apiCall(json) { api.wakeSteward() }

    /** 管家眼中的我（docs/BENCHMARK.md T2）：固定栏目，内容可能为空。 */
    suspend fun portrait(): Result<List<com.hearth.core.model.PortraitField>> = apiCall(json) { api.portrait().fields }

    suspend fun updatePortrait(fields: List<com.hearth.core.model.PortraitField>): Result<List<com.hearth.core.model.PortraitField>> =
        apiCall(json) { api.updatePortrait(com.hearth.core.network.PortraitBody(fields)).fields }

    suspend fun plans(status: String = "active"): Result<List<com.hearth.core.model.Plan>> = apiCall(json) { api.plans(status).plans }

    suspend fun toggleMilestone(planId: String, index: Int, done: Boolean): Result<com.hearth.core.model.Plan> =
        apiCall(json) {
            api.updatePlan(planId, if (done) com.hearth.core.network.PlanPatch(complete = listOf(index)) else com.hearth.core.network.PlanPatch(reopen = listOf(index)))
        }

    suspend fun setPlanStatus(planId: String, status: String): Result<com.hearth.core.model.Plan> =
        apiCall(json) { api.updatePlan(planId, com.hearth.core.network.PlanPatch(status = status)) }

    suspend fun budgets(): Result<List<com.hearth.core.model.BudgetStatusItem>> = apiCall(json) { api.budgets().status }

    /** 手机敏感能力使用审计（需求 23.7），每批最多 200 条。 */
    suspend fun reportUsage(items: List<com.hearth.core.network.DeviceUsageItem>): Result<Unit> =
        if (items.isEmpty()) Result.success(Unit)
        else apiCall(json) { items.chunked(200).forEach { api.reportCapabilityUsage(com.hearth.core.network.DeviceUsageItemsBody(it)) } }

    suspend fun usageLog(): Result<List<com.hearth.core.network.DeviceUsageItem>> = apiCall(json) { api.capabilityUsage().items }
}

/**
 * 懂我的管家（需求 24、26–29）：发现、决策说明、复盘、用户模型、多图识别。
 */
@Singleton
class MindRepository @Inject constructor(
    private val api: HearthApi,
    private val json: Json,
) {
    suspend fun insights(): Result<List<com.hearth.core.network.Insight>> = apiCall(json) { api.insights().items }

    /** verdict：useful / useless / never */
    suspend fun insightFeedback(id: String, verdict: String): Result<Unit> =
        apiCall(json) { api.insightFeedback(id, com.hearth.core.network.InsightFeedbackBody(verdict)) }

    /** 点发现上的建议动作：交给管家后台办，返回任务 ID。 */
    suspend fun actOnInsight(id: String, action: Int): Result<String?> =
        apiCall(json) { api.insightAct(id, com.hearth.core.network.InsightActBody(action)).taskId }

    suspend fun scan(): Result<Int> = apiCall(json) { api.scanInsights().found }

    suspend fun decisions(): Result<List<com.hearth.core.network.DecisionMemo>> = apiCall(json) { api.decisions().items }

    suspend fun choose(id: String, option: String, note: String?): Result<com.hearth.core.network.ChooseResponse> =
        apiCall(json) { api.chooseDecision(id, com.hearth.core.network.ChooseBody(option, note?.takeIf { it.isNotBlank() }?.take(200))) }

    suspend fun reviews(kind: String? = null, q: String? = null): Result<List<com.hearth.core.network.Review>> =
        apiCall(json) { api.reviews(kind, q?.takeIf { it.isNotBlank() }) }.map { it.items }

    suspend fun runReview(kind: String): Result<com.hearth.core.network.Review?> =
        apiCall(json) { api.runReview(com.hearth.core.network.RunReviewBody(kind)).review }

    suspend fun traits(): Result<List<com.hearth.core.network.UserTrait>> = apiCall(json) { api.traits().items }

    /** status：confirmed / rejected；value 为主人改过的说法 */
    suspend fun patchTrait(id: String, status: String?, value: String?): Result<com.hearth.core.network.UserTrait> =
        apiCall(json) { api.patchTrait(id, com.hearth.core.network.TraitPatch(status, value?.take(200))) }

    suspend fun submitMedia(source: String, note: String?, images: List<com.hearth.core.network.MediaImage>): Result<com.hearth.core.network.MediaBatchView> =
        apiCall(json) {
            api.submitMedia(com.hearth.core.network.MediaBatchBody(source, note?.takeIf { it.isNotBlank() }?.take(500), images.take(20)))
        }

    suspend fun mediaBatch(id: String): Result<com.hearth.core.network.MediaBatchView> = apiCall(json) { api.mediaBatch(id) }
}
