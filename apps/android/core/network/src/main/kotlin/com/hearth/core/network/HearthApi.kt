package com.hearth.core.network

import com.hearth.core.model.AuditEntry
import com.hearth.core.model.Briefing
import com.hearth.core.model.ButlerTask
import com.hearth.core.model.Capability
import com.hearth.core.model.CaptureResult
import com.hearth.core.model.JournalEntry
import com.hearth.core.model.ConfirmationResult
import com.hearth.core.model.FeedbackVerdict
import com.hearth.core.model.FinanceSummary
import com.hearth.core.model.Goal
import com.hearth.core.model.GoalsOverview
import com.hearth.core.model.IngestResult
import com.hearth.core.model.Matter
import com.hearth.core.model.MatterStatus
import com.hearth.core.model.Onboarding
import com.hearth.core.model.ProfileFact
import com.hearth.core.model.RawSignal
import com.hearth.core.model.Conversation
import com.hearth.core.model.Fact
import com.hearth.core.model.FactDomain
import com.hearth.core.model.EngineInfo
import com.hearth.core.model.Me
import com.hearth.core.model.Memory
import com.hearth.core.model.Message
import com.hearth.core.model.PendingAction
import com.hearth.core.model.ProviderStatus
import com.hearth.core.model.Reminder
import com.hearth.core.model.Settings
import kotlinx.serialization.Serializable
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query

/** /api/v1 的 Retrofit 定义。与 contracts/openapi/hearth-v1.yaml 保持一致。 */
interface HearthApi {
    @GET("api/v1/me")
    suspend fun me(@Header("Authorization") authorization: String? = null): Me

    @GET("api/v1/engines")
    suspend fun engines(): EnginesResponse

    @GET("api/v1/models")
    suspend fun models(): ModelsResponse

    @GET("api/v1/settings")
    suspend fun settings(): Settings

    @PUT("api/v1/settings")
    suspend fun updateSettings(@Body body: SettingsPatch): Settings

    @GET("api/v1/conversations")
    suspend fun conversations(): ConversationsResponse

    @POST("api/v1/conversations")
    suspend fun createConversation(@Body body: CreateConversationBody): Conversation

    @GET("api/v1/conversations/{id}/messages")
    suspend fun messages(@Path("id") id: String): MessagesResponse

    @GET("api/v1/inbox")
    suspend fun inbox(): InboxResponse

    @POST("api/v1/confirmations/{id}")
    suspend fun confirm(@Path("id") id: String, @Body body: ConfirmBody): ConfirmationResult

    @GET("api/v1/reminders")
    suspend fun reminders(@Query("range") range: String): RemindersResponse

    @POST("api/v1/reminders")
    suspend fun createReminder(@Body body: CreateReminderBody): Reminder

    @PATCH("api/v1/reminders/{id}")
    suspend fun updateReminder(@Path("id") id: String, @Body body: UpdateReminderBody): Reminder

    @GET("api/v1/memories")
    suspend fun memories(@Query("q") q: String, @Query("limit") limit: Int = 100): MemoriesResponse

    @DELETE("api/v1/memories/{id}")
    suspend fun deleteMemory(@Path("id") id: String)

    /** 删除会话（服务端：进行中的轮次 / 后台任务 / 绑定了专家建议时 409） */
    @DELETE("api/v1/conversations/{id}")
    suspend fun deleteConversation(@Path("id") id: String)

    @POST("api/v1/memories")
    suspend fun createMemory(@Body body: MemoryBody): Memory

    @PATCH("api/v1/memories/{id}")
    suspend fun updateMemory(@Path("id") id: String, @Body body: MemoryBody): Memory

    // ---------------- 事实账本（EVOLUTION_DESIGN §4.4 / E3-15） ----------------
    @GET("api/v1/facts")
    suspend fun facts(
        @Query("kind") kind: String? = null,
        @Query("q") q: String? = null,
        @Query("limit") limit: Int = 100,
    ): FactsResponse

    @GET("api/v1/facts/completeness")
    suspend fun factCompleteness(): FactDomainsResponse

    @GET("api/v1/facts/{kind}/{id}")
    suspend fun fact(@Path("kind") kind: String, @Path("id") id: String): Fact

    @PATCH("api/v1/facts/{kind}/{id}")
    suspend fun patchFact(@Path("kind") kind: String, @Path("id") id: String, @Body body: PatchFactBody): Fact

    @GET("api/v1/audit")
    suspend fun audit(@Query("zone") zone: String?, @Query("action") action: String?, @Query("limit") limit: Int = 100): AuditResponse

    // ---------------- 管家（docs/BUTLER_VISION.md） ----------------

    @POST("api/v1/signals")
    suspend fun uploadSignals(@Body body: SignalsBody): IngestResult

    @PUT("api/v1/presence")
    suspend fun presence(@Body body: PresenceBody): PresenceResponse

    @GET("api/v1/briefing")
    suspend fun briefing(): Briefing

    @GET("api/v1/matters")
    suspend fun matters(@Query("status") status: String = "open"): MattersResponse

    @PATCH("api/v1/matters/{id}")
    suspend fun updateMatter(@Path("id") id: String, @Body body: MatterPatch): Matter

    @POST("api/v1/matters/{id}/steps")
    suspend fun setMatterStep(@Path("id") id: String, @Body body: StepBody): Matter

    @POST("api/v1/nudges/{id}/feedback")
    suspend fun nudgeFeedback(@Path("id") id: String, @Body body: FeedbackBody)

    @POST("api/v1/nudges/{id}/snooze")
    suspend fun snooze(@Path("id") id: String, @Body body: SnoozeBody)

    @POST("api/v1/capture")
    suspend fun capture(@Body body: CaptureBody): CaptureResult

    @POST("api/v1/capture/image")
    suspend fun captureImage(@Body body: CaptureImageBody): CaptureResult

    @GET("api/v1/journal")
    suspend fun journal(@Query("days") days: Int = 7): JournalResponse

    @PUT("api/v1/calendar")
    suspend fun putCalendar(@Body body: com.hearth.core.model.CalendarWindow)

    @GET("api/v1/calendar")
    suspend fun calendar(@Query("days") days: Int = 1): CalendarResponse

    @GET("api/v1/outbox")
    suspend fun outbox(@Query("since") since: String?): com.hearth.core.model.OutboxResponse

    @POST("api/v1/journal/{id}/undo")
    suspend fun undoJournal(@Path("id") id: String): UndoResponse

    // ---------------- 呈现卡（R06 B-10） ----------------

    @GET("api/v1/cards")
    suspend fun cards(@Query("surface") surface: String, @Query("limit") limit: Int = 10): CardsResponse

    /** 点按钮：无请求体（Fastify 对带 Content-Type 的空体会 400，故这里不 @Body）。 */
    @POST("api/v1/cards/{id}/actions/{index}")
    suspend fun cardAction(@Path("id") id: String, @Path("index") index: Int): CardActionResult

    @POST("api/v1/cards/{id}/dismiss")
    suspend fun cardDismiss(@Path("id") id: String, @Body body: DismissBody): SimpleOk

    // ---------------- 专家顾问（R06 M7 B-12）----------------

    /** 打开某对象的建议：没有或要重来就拉起后台生成任务，返回 adviceId / conversationId / status。 */
    @POST("api/v1/advice")
    suspend fun openAdvice(@Body body: AdviceOpenBody): AdviceOpenResult

    /** 读某一版建议（version 省略取最新）；整个响应体是 AdviceView，交给 AdviceParser 手动解析。 */
    @GET("api/v1/advice/{id}")
    suspend fun adviceView(@Path("id") id: String, @Query("version") version: Int? = null): kotlinx.serialization.json.JsonElement

    /** 列表页徽标：subjects 形如 "matter:xxx,reminder:yyy"，≤50 条；命中的对象各回一条。 */
    @GET("api/v1/advice/summary")
    suspend fun adviceSummary(@Query("subjects") subjects: String): AdviceSummaryResponse

    /** 一键执行行动计划第 index 步（复用服务端 ActionDispatcher.runDo）。 */
    @POST("api/v1/advice/{id}/plan/{index}")
    suspend fun runAdvicePlan(@Path("id") id: String, @Path("index") index: Int): AdvicePlanResult

    // ---------------- 感官与双手（docs/STEWARD.md） ----------------

    @PUT("api/v1/device/manifest")
    suspend fun putManifest(@Body body: com.hearth.core.model.DeviceManifest): com.hearth.core.model.CapabilitiesResponse

    @GET("api/v1/capabilities")
    suspend fun capabilities(): com.hearth.core.model.CapabilitiesResponse

    @PUT("api/v1/capabilities/{id}")
    suspend fun setCapability(@Path("id") id: String, @Body body: GrantBody): com.hearth.core.model.CapabilityView

    @POST("api/v1/observations")
    suspend fun observe(@Body body: com.hearth.core.model.ObservationsBody): ObserveResult

    @POST("api/v1/observations/image")
    suspend fun observeImage(@Body body: ObserveImageBody): ObserveResult

    @GET("api/v1/device/commands")
    suspend fun deviceCommands(): com.hearth.core.model.DeviceCommandsResponse

    @POST("api/v1/device/commands/{id}")
    suspend fun deviceCommandResult(@Path("id") id: String, @Body body: CommandResultBody)

    @GET("api/v1/steward")
    suspend fun steward(): com.hearth.core.model.StewardState

    // ---------------- 对标顶级智能体（docs/BENCHMARK.md） ----------------

    @GET("api/v1/conversations/search")
    suspend fun searchConversations(@Query("q") q: String): SearchResponse

    @GET("api/v1/portrait")
    suspend fun portrait(): PortraitBody

    @PUT("api/v1/portrait")
    suspend fun updatePortrait(@Body body: PortraitBody): PortraitBody

    @DELETE("api/v1/steward/notes/{id}")
    suspend fun deleteStewardNote(@Path("id") id: String)

    @POST("api/v1/steward/wake")
    suspend fun wakeSteward()

    // ---------------- 计划与预算（docs/BENCHMARK_MUSE.md） ----------------

    @GET("api/v1/plans")
    suspend fun plans(@Query("status") status: String = "active"): com.hearth.core.model.PlansResponse

    @PATCH("api/v1/plans/{id}")
    suspend fun updatePlan(@Path("id") id: String, @Body body: PlanPatch): com.hearth.core.model.Plan

    @GET("api/v1/budgets")
    suspend fun budgets(): com.hearth.core.model.BudgetsResponse

    // ---------------- 手机端智能体与管家任务（docs/AGENT_RUNTIMES.md、docs/GAP_ANALYSIS.md） ----------------

    @GET("api/v1/agent/context")
    suspend fun agentContext(@Query("q") q: String): AgentContextResponse

    @GET("api/v1/agent/tools")
    suspend fun agentTools(): AgentToolsResponse

    @POST("api/v1/agent/tools/{name}")
    suspend fun runAgentTool(@Path("name") name: String, @Body args: kotlinx.serialization.json.JsonObject): AgentToolResult

    @POST("api/v1/agent/engine-token")
    suspend fun issuePhoneEngineToken(@Body body: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap())): PhoneEngineToken

    @POST("api/v1/agent/conversations")
    suspend fun createDeviceConversation(@Body body: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap())): Conversation

    @POST("api/v1/conversations/{id}/turns")
    suspend fun recordTurn(@Path("id") id: String, @Body body: TurnBody): Message

    @POST("api/v1/tasks")
    suspend fun createTask(@Body body: CreateTaskBody): ButlerTask

    @GET("api/v1/tasks")
    suspend fun tasks(): TasksResponse

    @POST("api/v1/tasks/{id}/cancel")
    suspend fun cancelTask(@Path("id") id: String): ButlerTask

    @DELETE("api/v1/mutes/{category}")
    suspend fun unmute(@Path("category") category: String)

    @GET("api/v1/finance/summary")
    suspend fun financeSummary(@Query("days") days: Int = 30): FinanceSummary

    @POST("api/v1/finance/import")
    suspend fun importStatement(@Body body: ImportBody): ImportResult

    // ---------------- 家庭成员（docs/PRODUCT_BACKLOG.md 3F.1） ----------------

    @POST("api/v1/pair/redeem")
    suspend fun redeemInvite(@Body body: RedeemBody): RedeemResponse

    @GET("api/v1/members")
    suspend fun members(): MembersResponse

    @POST("api/v1/members")
    suspend fun addMember(@Body body: NewMemberBody): HouseholdMember

    @POST("api/v1/members/{id}/invite")
    suspend fun inviteMember(@Path("id") id: String): InviteResponse

    @GET("api/v1/goals")
    suspend fun goals(): GoalsOverview

    @PUT("api/v1/goals/{id}/tier")
    suspend fun setGoalTier(@Path("id") id: String, @Body body: TierBody): Goal

    @GET("api/v1/goals/capabilities")
    suspend fun goalCapabilities(): CapabilitiesResponse

    @GET("api/v1/profile")
    suspend fun profile(): ProfileResponse

    @PUT("api/v1/profile")
    suspend fun updateProfile(@Body body: ProfileResponse): ProfileResponse

    // ---------------- 账户与数据（docs/ENTERPRISE_ROUNDS.md） ----------------

    @GET("api/v1/usage")
    suspend fun usage(): com.hearth.core.model.Usage

    @GET("api/v1/devices")
    suspend fun devices(): com.hearth.core.model.DevicesResponse

    @DELETE("api/v1/devices/{id}")
    suspend fun removeDevice(@Path("id") id: String)

    // ---------------- 离线缓存与直连用量（docs/shengji/UPGRADE_REQUIREMENTS.md D-6、C-5） ----------------

    @GET("api/v1/sync")
    suspend fun sync(@Query("since") since: String? = null, @Query("days") days: Int = 14): SyncResponse

    @POST("api/v1/sync/queue")
    suspend fun replayQueue(@Body body: SyncQueueBody): SyncQueueResponse

    @POST("api/v1/usage/device")
    suspend fun reportDeviceUsage(@Body body: DeviceUsageBody): DeviceUsageResponse

    @POST("api/v1/matters/{id}/decide")
    suspend fun decideMatter(@Path("id") id: String, @Body body: DecideBody): com.hearth.core.model.Matter

    // ---------------- 越用越准（docs/LEAP.md 第 4 节） ----------------

    @POST("api/v1/feedback")
    suspend fun feedback(@Body body: ActionFeedbackBody): ActionFeedbackResponse

    @POST("api/v1/feedback/signals")
    suspend fun feedbackSignals(@Body body: FeedbackSignalsBody): ObserveResult

    @GET("api/v1/feedback/summary")
    suspend fun feedbackSummary(@Query("days") days: Int = 7): com.hearth.core.model.FeedbackSummary

    @retrofit2.http.Streaming
    @GET("api/v1/export")
    suspend fun export(): okhttp3.ResponseBody

    @POST("api/v1/steward/reset")
    suspend fun resetSteward(@Body body: StewardResetBody = StewardResetBody()): com.hearth.core.model.StewardResetResult

    @GET("api/v1/onboarding")
    suspend fun onboarding(): Onboarding

    @PUT("api/v1/onboarding")
    suspend fun setOnboarding(@Body body: OnboardingBody): Onboarding

    // ---------------- 懂我的管家（.kiro/specs/standalone-mobile-runtime 需求 23、24、26–29） ----------------

    @GET("api/v1/insights")
    suspend fun insights(): InsightsResponse

    @POST("api/v1/insights/{id}/feedback")
    suspend fun insightFeedback(@Path("id") id: String, @Body body: InsightFeedbackBody)

    @POST("api/v1/insights/{id}/act")
    suspend fun insightAct(@Path("id") id: String, @Body body: InsightActBody): TaskRef

    @POST("api/v1/insights/scan")
    suspend fun scanInsights(@Body body: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap())): InsightScanResponse

    @GET("api/v1/decisions")
    suspend fun decisions(): DecisionsResponse

    @POST("api/v1/decisions/{id}/choose")
    suspend fun chooseDecision(@Path("id") id: String, @Body body: ChooseBody): ChooseResponse

    @GET("api/v1/reviews")
    suspend fun reviews(@Query("kind") kind: String? = null, @Query("q") q: String? = null): ReviewsResponse

    @POST("api/v1/reviews/run")
    suspend fun runReview(@Body body: RunReviewBody): RunReviewResponse

    @GET("api/v1/traits")
    suspend fun traits(): TraitsResponse

    @PATCH("api/v1/traits/{id}")
    suspend fun patchTrait(@Path("id") id: String, @Body body: TraitPatch): UserTrait

    @POST("api/v1/media/batch")
    suspend fun submitMedia(@Body body: MediaBatchBody): MediaBatchView

    @GET("api/v1/media/batch/{id}")
    suspend fun mediaBatch(@Path("id") id: String): MediaBatchView

    @POST("api/v1/device/usage")
    suspend fun reportCapabilityUsage(@Body body: DeviceUsageItemsBody)

    @GET("api/v1/device/usage")
    suspend fun capabilityUsage(): DeviceUsageItemsResponse

    // ---------------- 提醒双保险（.kiro 需求 15、docs/R05_PLAN.md W10） ----------------

    /** 服务端合并好的镜像清单：本机闹钟照着排，服务端推送照常发，谁先到谁响。 */
    @GET("api/v1/mirror")
    suspend fun mirror(): MirrorResponse

    /** 回报「这些键在本机已经响过」，服务端据此去重与统计漏发。 */
    @POST("api/v1/mirror/fired")
    suspend fun reportMirrorFired(@Body body: MirrorFiredBody): MirrorFiredResponse

    @GET("api/v1/mirror/misses")
    suspend fun mirrorMisses(): MirrorMissesResponse

    /** 让服务端自查一次漏发（诊断页的「重新检查」）。 */
    @POST("api/v1/mirror/scan")
    suspend fun mirrorScan(@Body body: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap())): MirrorScanResponse

    // ---------------- 诊断与放手档位（docs/R05_PLAN.md W11.4 / W11.5） ----------------

    /** 一次拿全诊断页需要的八块内容（需求 20.2）。 */
    @GET("api/v1/diagnostics")
    suspend fun diagnostics(): DiagnosticsResponse

    /** 月度模型费用，month 形如 2026-10；不传取当月。 */
    @GET("api/v1/usage/cost")
    suspend fun usageCost(@Query("month") month: String? = null): UsageCostResponse

    /** 放手档位：默认档 + 六类，每档 0–5。 */
    @GET("api/v1/autonomy")
    suspend fun autonomy(): AutonomyResponse

    @PUT("api/v1/autonomy")
    suspend fun setAutonomyLevel(@Body body: AutonomyLevelBody): AutonomyResponse

    /** 主人对升档提议点了「好」：这一类升一档。 */
    @POST("api/v1/autonomy/upgrade")
    suspend fun acceptAutonomyUpgrade(@Body body: AutonomyUpgradeBody): AutonomyUpgradeResponse
}

@Serializable data class SignalsBody(val signals: List<RawSignal>)
@Serializable data class PresenceBody(val atHome: Boolean)
@Serializable data class PresenceResponse(val atHome: Boolean, val advanced: Int = 0)
@Serializable data class MattersResponse(val matters: List<Matter>)
@Serializable data class MatterPatch(val status: MatterStatus)
@Serializable data class FeedbackBody(val verdict: FeedbackVerdict)
@Serializable data class SnoozeBody(val until: String)
@Serializable data class AgentContextResponse(val text: String = "")
@Serializable data class PhoneEngineToken(val id: String, val token: String, val scope: String = "off")

/** OpenAI function 格式的工具定义：function 原样转交给云端模型。 */
@Serializable
data class AgentToolDef(
    val type: String = "function",
    val function: kotlinx.serialization.json.JsonObject,
    val risk: String = "read",
)

@Serializable data class AgentToolsResponse(val scope: String = "off", val tools: List<AgentToolDef> = emptyList())

/** status：ok / pending_confirmation / denied / handoff / error；text 直接作为工具结果交给模型。 */
@Serializable data class AgentToolResult(val status: String, val text: String, val pendingId: String? = null)

@Serializable
data class TurnBody(
    val input: String,
    val output: String,
    val status: String = "complete",
    val model: String? = null,
    val provider: String? = null,
)

@Serializable data class CreateTaskBody(val prompt: String, val title: String? = null, val engine: String? = null)
@Serializable data class TasksResponse(val tasks: List<ButlerTask> = emptyList())
@Serializable data class CaptureBody(val text: String, val source: String = "share")
@Serializable data class CaptureImageBody(val data: String, val mimeType: String, val note: String? = null)
@Serializable data class JournalResponse(val days: Int = 7, val entries: List<JournalEntry> = emptyList())

// ---------------- 事实账本（E3-15） ----------------
// explicitNulls=false：PatchFactBody 传 null 字段会被省略，"清空到期日"暂不可达（见 R14 偏差）
@Serializable data class FactsResponse(val items: List<Fact> = emptyList())
@Serializable data class FactDomainsResponse(val domains: List<FactDomain> = emptyList())
@Serializable data class PatchFactBody(
    val title: String? = null,
    val dueAt: String? = null,
    val confirmed: Boolean? = null,
    val archived: Boolean? = null,
)

// ---------------- 离线缓存与待同步队列（docs/shengji/UPGRADE_REQUIREMENTS.md D-6） ----------------

@Serializable data class SyncResponse(val serverTime: String, val mode: String = "full")

/** 离线期间排队的一条操作。clientOpId 由手机生成，服务端按它幂等。 */
@Serializable data class QueuedOp(val clientOpId: String, val kind: String, val payload: kotlinx.serialization.json.JsonObject)
@Serializable data class SyncQueueBody(val ops: List<QueuedOp>)
@Serializable data class SyncQueueResult(val clientOpId: String, val status: String, val replayed: Boolean = false, val error: String? = null)
@Serializable data class SyncQueueResponse(val serverTime: String, val results: List<SyncQueueResult> = emptyList())

/** 手机直连云端的用量上报（docs/shengji/UPGRADE_REQUIREMENTS.md C-5）。 */
@Serializable
data class DeviceUsageBody(
    val provider: String,
    val model: String? = null,
    val tokensIn: Long,
    val tokensOut: Long,
    val calls: Int = 1,
    val redacted: Int = 0,
    val at: String? = null,
)

@Serializable data class DeviceUsageBudget(val tokens: Long? = null, val used: Long = 0, val percent: Int = 0, val exceeded: Boolean = false)
@Serializable data class DeviceUsageResponse(val month: MonthUsage = MonthUsage(), val budget: DeviceUsageBudget = DeviceUsageBudget()) {
    @Serializable data class MonthUsage(val tokens: Long = 0)
}

@Serializable data class DecideBody(val option: String)

/** tier 为 null 表示恢复宪章默认值；必须显式编码 null（Json 配置 explicitNulls=false，这里用 JsonElement 规避）。 */
@Serializable data class TierBody(val tier: kotlinx.serialization.json.JsonElement)
@Serializable data class CapabilitiesResponse(val capabilities: List<Capability>, val wakeable: List<Goal> = emptyList())
@Serializable data class ProfileResponse(val facts: List<ProfileFact>)
@Serializable data class OnboardingBody(val step: String)

@Serializable data class EnginesResponse(val engines: List<EngineInfo>)
@Serializable data class ModelsResponse(val providers: List<ProviderStatus>)
@Serializable data class SettingsPatch(
    val defaultEngine: String? = null,
    val localOnly: Boolean? = null,
    val deviceAgentScope: String? = null,
    val persona: com.hearth.core.model.Persona? = null,
    val butlerPrefs: com.hearth.core.model.ButlerPrefs? = null,
    /** 分钟数 / "today" / "forever" / JsonNull（恢复）。用 JsonElement 以便显式发送 null。 */
    val pause: kotlinx.serialization.json.JsonElement? = null,
)

@Serializable data class StewardResetBody(val confirm: String = "清除")

/** signal：useful / useless / never；targetType：journal / nudge */
@Serializable data class ActionFeedbackBody(val targetType: String, val targetId: String, val signal: String, val note: String? = null)
@Serializable data class ActionFeedbackResponse(val id: String, val signal: String)
/** 隐式反馈：targetType outbox / nudge；signal opened / ignored */
@Serializable data class FeedbackSignal(val targetType: String, val targetId: String, val signal: String)
@Serializable data class FeedbackSignalsBody(val signals: List<FeedbackSignal>)
@Serializable data class ConversationsResponse(val conversations: List<Conversation>)
@Serializable data class CreateConversationBody(val engine: String? = null)
@Serializable data class MessagesResponse(val messages: List<Message>)
@Serializable data class InboxResponse(val confirmations: List<PendingAction>)
@Serializable data class ConfirmBody(val approve: Boolean)
@Serializable data class RemindersResponse(val reminders: List<Reminder>)

@Serializable
data class CreateReminderBody(
    val title: String,
    /** 家庭时区的本地时间 YYYY-MM-DD HH:mm */
    val due: String,
    val repeat: String = "none",
    val note: String? = null,
)

@Serializable data class PlanPatch(
    val complete: List<Int>? = null,
    val reopen: List<Int>? = null,
    val status: String? = null,
)

@Serializable data class SearchResponse(val results: List<com.hearth.core.model.ConversationHit> = emptyList())

@Serializable data class PortraitBody(val fields: List<com.hearth.core.model.PortraitField>)

@Serializable data class GrantBody(val enabled: Boolean)
@Serializable data class ObserveResult(val accepted: Int = 0, val rejected: Int = 0)
@Serializable data class ObserveImageBody(
    val source: String,
    val data: String,
    val mimeType: String,
    val dedupeKey: String? = null,
    val occurredAt: String? = null,
)
@Serializable data class CommandResultBody(val ok: Boolean, val text: String)

@Serializable data class StepBody(val index: Int, val done: Boolean)

@Serializable data class CalendarResponse(val events: List<com.hearth.core.model.CalendarEvent> = emptyList())

@Serializable data class MemoryBody(
    val content: String? = null,
    val tags: List<String>? = null,
    val shared: Boolean? = null,
)

@Serializable data class UndoResponse(val ok: Boolean = true, val summary: String? = null)

@Serializable data class RedeemBody(val code: String, val deviceName: String)
@Serializable data class RedeemResponse(val token: String, val tokenId: String)

@Serializable data class HouseholdMember(
    val id: String,
    val name: String,
    val role: String,
    val devices: Int = 0,
    val me: Boolean = false,
)
@Serializable data class MembersResponse(val members: List<HouseholdMember>)
@Serializable data class NewMemberBody(val name: String, val role: String = "adult")
@Serializable data class InviteResponse(val code: String, val expiresAt: String)

@Serializable data class ImportBody(val content: String, val source: String = "auto", val dryRun: Boolean = false)

@Serializable data class ImportResult(
    val source: String,
    val parsed: Int = 0,
    val skipped: Int = 0,
    val added: Int = 0,
    val duplicate: Int = 0,
    val matched: Int = 0,
)

@Serializable data class UpdateReminderBody(
    val status: String? = null,
    val title: String? = null,
    val snoozeMinutes: Int? = null,
)
@Serializable data class MemoriesResponse(val memories: List<Memory>)
@Serializable data class AuditResponse(val entries: List<AuditEntry>)

// ---------------- 提醒镜像（需求 15）----------------
// 所有字段带默认值：契约只增不改，旧 App 遇到新字段照常解析。

/** kind：reminder / deadline。deadline 的 key 形如 mat:<matterId>:<stage>。 */
@Serializable
data class MirrorItemDto(
    val key: String = "",
    val kind: String = "reminder",
    val id: String = "",
    val title: String = "",
    /** 应触发时刻（UTC ISO） */
    val at: String = "",
    val stage: String? = null,
    val repeat: String? = null,
    val body: String? = null,
)

@Serializable data class MirrorResponse(val serverTime: String = "", val items: List<MirrorItemDto> = emptyList())

/** source：mirror（本机闹钟响的）/ backfill（漏发后补弹的）。字段必须严格这四个，服务端入参是 strict。 */
@Serializable
data class MirrorFireDto(
    val key: String,
    val dueAt: String,
    val firedAt: String,
    val source: String = "mirror",
)

@Serializable data class MirrorFiredBody(val fires: List<MirrorFireDto>)
@Serializable data class MirrorFiredResponse(val recorded: Int = 0, val duplicates: Int = 0)
@Serializable data class MirrorMissDto(val key: String = "", val dueAt: String = "", val detectedAt: String = "")
@Serializable data class MirrorRecentFireDto(val key: String = "", val dueAt: String = "", val source: String = "", val firedAt: String = "")
@Serializable data class MirrorMissesResponse(val misses: List<MirrorMissDto> = emptyList(), val recentFires: List<MirrorRecentFireDto> = emptyList())
@Serializable data class MirrorScanResponse(val found: Int = 0)

// ---------------- 诊断页（需求 20.2、20.3）----------------
// 全部字段带默认值：契约只增不改，服务端将来加字段不影响旧 App；
// zone / role / status 一律用字符串接，服务端枚举多一种值时 App 不能崩。

@Serializable
data class DiagnosticsRuntime(
    /** home / phone / hybrid */
    val kind: String = "",
    val nodeId: String? = null,
)

@Serializable
data class DiagnosticsEngine(
    val id: String = "",
    val ok: Boolean? = null,
    val detail: String? = null,
    val isDefault: Boolean = false,
    /** 连续失败次数（监督器记的） */
    val failures: Int = 0,
    /** 熔断到什么时候，null = 没在熔断 */
    val fallbackUntil: String? = null,
    val tripped: Boolean = false,
    val lastError: String? = null,
    /** 熔断期顶上来的引擎 */
    val fallbackEngineId: String? = null,
)

@Serializable
data class DiagnosticsModel(
    val id: String = "",
    val healthy: Boolean? = null,
    /** home / device / self_remote / cloud */
    val zone: String = "",
    /** 实际生效的区（配置允许 home，但没有可用的家里模型时会落到 cloud） */
    val effectiveZone: String = "",
    val lastError: String? = null,
)

@Serializable
data class DiagnosticsReminders(
    val misses: List<MirrorMissDto> = emptyList(),
    val recentFires: List<MirrorRecentFireDto> = emptyList(),
)

@Serializable
data class DiagnosticsReplication(
    val enabled: Boolean = false,
    val nodeId: String = "",
    /** hub / edge */
    val role: String = "",
    val peerReachable: Boolean? = null,
    val lastSyncAt: String? = null,
    val lastError: String? = null,
    val pushed: Int = 0,
    val pulled: Int = 0,
    val conflicts: Int = 0,
)

@Serializable
data class CostTier(val tier: String = "", val costCny: Double = 0.0, val calls: Int = 0)

@Serializable
data class CostModel(val model: String = "", val costCny: Double = 0.0, val calls: Int = 0)

@Serializable
data class DiagnosticsCost(
    /** 当月合计（元） */
    val month: Double = 0.0,
    val budget: Double = 0.0,
    val byTier: List<CostTier> = emptyList(),
)

@Serializable
data class PerfVerdictDto(
    /** first_token / simple_total / cold_start */
    val metric: String = "",
    val label: String = "",
    val target: Double = 0.0,
    /** null = 还没有样本 */
    val actual: Double? = null,
    /** null = 样本不够，不下结论 */
    val ok: Boolean? = null,
)

@Serializable
data class TraceLineDto(
    val id: String = "",
    val at: String = "",
    val engine: String = "",
    val model: String = "",
    val status: String = "",
    val totalMs: Double? = null,
    val firstTokenMs: Double? = null,
    val costCny: Double = 0.0,
    val calls: Int = 0,
    val failedCalls: Int = 0,
    val issues: List<String> = emptyList(),
    val doneCount: Int = 0,
    val decideCount: Int = 0,
)

@Serializable
data class DiagnosticsResponse(
    val serverTime: String = "",
    val runtime: DiagnosticsRuntime = DiagnosticsRuntime(),
    val engines: List<DiagnosticsEngine> = emptyList(),
    val models: List<DiagnosticsModel> = emptyList(),
    val reminders: DiagnosticsReminders = DiagnosticsReminders(),
    val replication: DiagnosticsReplication = DiagnosticsReplication(),
    val cost: DiagnosticsCost = DiagnosticsCost(),
    val performance: List<PerfVerdictDto> = emptyList(),
    val traces: List<TraceLineDto> = emptyList(),
    /** E1-11：送达健康（服务端 diagnostics 新增的可选块；没样本时为 null） */
    val delivery: DeliveryStatsDto? = null,
)

@Serializable
data class DeliveryStatsDto(
    val p50Ms: Long = 0,
    val p95Ms: Long = 0,
    val samples: Int = 0,
)

@Serializable
data class UsageCostResponse(
    val month: String = "",
    val budgetCny: Double = 0.0,
    val totalCny: Double = 0.0,
    val promptTokens: Long = 0,
    val outputTokens: Long = 0,
    val byTier: List<CostTier> = emptyList(),
    val byModel: List<CostModel> = emptyList(),
)

// ---------------- 放手档位（需求 21）----------------

@Serializable
data class AutonomyCategoryRow(
    /** default / reminder / finance / matter / memory / family / device / other */
    val category: String = "",
    val label: String = "",
    val level: Int = 0,
    /** 连续原样批准的次数，够数了服务端会提议升一档 */
    val streak: Int = 0,
    val undos: Int = 0,
)

/** labels 的键是档位号 "0"–"5"，用字符串接住，服务端加一档也不用改 App。 */
@Serializable
data class AutonomyResponse(
    val enabled: Boolean = false,
    val labels: Map<String, String> = emptyMap(),
    val defaultLevel: Int = 0,
    val categories: List<AutonomyCategoryRow> = emptyList(),
)

/** 服务端入参是 strict，只能出现这两个键，多一个就报 400。 */
@Serializable
data class AutonomyLevelBody(val category: String, val level: Int)

@Serializable
data class AutonomyUpgradeBody(val category: String)

@Serializable
data class AutonomyUpgradeResponse(val category: String = "", val level: Int = 0, val label: String = "")
