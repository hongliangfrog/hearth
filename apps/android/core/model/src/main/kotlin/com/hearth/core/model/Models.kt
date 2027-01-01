package com.hearth.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * 领域模型，与 contracts/openapi/hearth-v1.yaml 一一对应。
 * 时间字段保持服务端的 UTC ISO 8601 字符串，由界面层按家庭时区格式化。
 * 所有字段都给出默认值或可空，服务端新增字段不会导致解析失败。
 */

@Serializable
data class Household(
    val id: String,
    val name: String,
    val timezone: String = "Asia/Shanghai",
)

@Serializable
enum class MemberRole {
    @SerialName("admin") Admin,
    @SerialName("adult") Adult,
    @SerialName("teen") Teen,
    @SerialName("child") Child,
    @SerialName("elder") Elder,
}

@Serializable
data class Member(
    val id: String,
    val householdId: String = "",
    val name: String,
    val role: MemberRole = MemberRole.Adult,
) {
    val isAdmin: Boolean get() = role == MemberRole.Admin
}

@Serializable
data class Me(val member: Member, val household: Household)

// ---------------- 对话 ----------------

@Serializable
data class Conversation(
    val id: String,
    val memberId: String = "",
    val engineId: String,
    val title: String? = null,
    val createdAt: String,
    val updatedAt: String,
)

@Serializable
enum class MessageRole {
    @SerialName("user") User,
    @SerialName("assistant") Assistant,
}

@Serializable
enum class MessageStatus {
    @SerialName("complete") Complete,
    @SerialName("error") Error,
    @SerialName("cancelled") Cancelled,
}

@Serializable
data class Message(
    val id: String,
    val conversationId: String = "",
    val role: MessageRole,
    val content: String,
    val status: MessageStatus = MessageStatus.Complete,
    val createdAt: String,
)

/**
 * 动作卡片：管家做成的一件事（建提醒、记住、接下事务），或需要主人确认的操作。
 * undo 为管家日志 ID（POST /api/v1/journal/{id}/undo），pendingId 为确认编号。
 */
@Serializable
data class ActionCard(
    /** reminder / memory / matter / pending / goal */
    val kind: String,
    val title: String,
    val subtitle: String? = null,
    val undo: String? = null,
    val pendingId: String? = null,
)

/**
 * 本轮结果卡（需求 11.3）：已办 / 等你决定 / 下一步。
 * 服务端已把「已办」逐条与审计核对过，界面上不会出现“声称已办但没办”的项。
 * 所有字段带默认值：服务端少给字段也能解析（契约只增不改）。
 */
@Serializable
data class ResultCardDto(
    val v: Int = 1,
    val done: List<DoneItem> = emptyList(),
    val decide: List<DecideItem> = emptyList(),
    val next: List<NextItem> = emptyList(),
    val issues: List<String> = emptyList(),
) {
    @Serializable
    data class DoneItem(
        /** reminder / memory / matter / goal / … */
        val kind: String = "",
        val title: String = "",
        val subtitle: String? = null,
        /** 管家日志 ID；有则可撤销 */
        val undo: String? = null,
    )

    @Serializable
    data class DecideItem(
        val title: String = "",
        val subtitle: String? = null,
        /** 待确认操作：确认 / 不用 */
        val pendingId: String? = null,
        /** 决定题的选项（最多 5 个） */
        val options: List<String> = emptyList(),
        val matterId: String? = null,
    )

    @Serializable
    data class NextItem(val text: String = "", val at: String? = null)

    /** 空卡不渲染。 */
    val isEmpty: Boolean get() = done.isEmpty() && decide.isEmpty() && next.isEmpty() && issues.isEmpty()
}

/** 对话流式事件（contracts/events/engine-event.schema.json）。 */
sealed interface EngineEvent {
    data class Text(val delta: String) : EngineEvent
    data class ToolCall(val id: String, val name: String) : EngineEvent
    data class ToolResult(val id: String, val ok: Boolean, val summary: String?, val card: ActionCard? = null) : EngineEvent
    /** 回答完成后“接着问”的建议（docs/ITERATIONS.md V2） */
    data class Suggestions(val items: List<String>) : EngineEvent
    /** 本轮结果卡（需求 11.3）：在 done 之前发出，旧版服务端不会发 */
    data class ResultCard(val card: ResultCardDto) : EngineEvent
    /** 呈现卡（R06 R1/M3）：引擎 card_present 入库后随 SSE 下发；一条消息可挂多张，旧客户端忽略 */
    data class Card(val card: CardDto) : EngineEvent
    /** 撤回本条消息已显示的文字（端侧管家发现回答「说办好了其实没办」时，清掉重答）。只在本机产生 */
    data object TextReset : EngineEvent
    data class Done(val inputTokens: Int?, val outputTokens: Int?) : EngineEvent
    data class Error(val code: String, val message: String, val retryable: Boolean) : EngineEvent
}

// ---------------- 确认 ----------------

@Serializable
enum class PendingStatus {
    @SerialName("pending") Pending,
    @SerialName("approved") Approved,
    @SerialName("rejected") Rejected,
    @SerialName("expired") Expired,
    @SerialName("failed") Failed,
}

@Serializable
data class PendingAction(
    val id: String,
    val tool: String,
    val preview: String,
    val reason: String,
    val status: PendingStatus = PendingStatus.Pending,
    val createdAt: String,
    val expiresAt: String,
)

@Serializable
data class ConfirmationResult(val id: String, val status: String, val result: String? = null)

// ---------------- 提醒 ----------------

@Serializable
enum class Repeat {
    @SerialName("none") None,
    @SerialName("daily") Daily,
    @SerialName("weekly") Weekly,
    @SerialName("monthly") Monthly,
    @SerialName("yearly") Yearly,
}

@Serializable
enum class ReminderStatus {
    @SerialName("active") Active,
    @SerialName("done") Done,
    @SerialName("cancelled") Cancelled,
}

@Serializable
data class Reminder(
    val id: String,
    val ownerMemberId: String = "",
    val title: String,
    val note: String? = null,
    val dueAt: String,
    val repeat: Repeat = Repeat.None,
    val status: ReminderStatus = ReminderStatus.Active,
    val notifiedAt: String? = null,
    val createdAt: String = "",
    val updatedAt: String = "",
)

// ---------------- 记忆 ----------------

@Serializable
enum class Visibility {
    @SerialName("private") Private,
    @SerialName("household") Household,
}

@Serializable
data class Memory(
    val id: String,
    val ownerMemberId: String = "",
    val visibility: Visibility = Visibility.Private,
    val content: String,
    val tags: List<String> = emptyList(),
    val source: String = "",
    val createdAt: String,
    val updatedAt: String,
)

// ---------------- 系统 ----------------

@Serializable
data class EngineHealth(val ok: Boolean, val detail: String? = null)

@Serializable
data class EngineInfo(
    val id: String,
    val isDefault: Boolean = false,
    val capabilities: Map<String, Boolean> = emptyMap(),
    val health: EngineHealth = EngineHealth(ok = false),
)

@Serializable
enum class Zone {
    @SerialName("home") Home,
    @SerialName("device") Device,
    @SerialName("self_remote") SelfRemote,
    @SerialName("cloud") Cloud,
}

@Serializable
data class QueueStats(val running: Int = 0, val waiting: Int = 0)

@Serializable
data class ProviderStatus(
    val id: String,
    val zone: Zone,
    val effectiveZone: Zone = zone,
    val healthy: Boolean? = null,
    val lastCheckedAt: String? = null,
    val lastError: String? = null,
    val overBudget: Boolean = false,
    val queue: QueueStats = QueueStats(),
)

@Serializable
data class Settings(
    val defaultEngine: String,
    val localOnly: Boolean,
    /** 手机端云端智能体可用的家庭工具范围：off / chat / read / all（docs/AGENT_RUNTIMES.md 4.2） */
    val deviceAgentScope: String = "off",
    /** 管家人设（docs/BENCHMARK_MUSE.md M2） */
    val persona: Persona = Persona(),
    /** 管家偏好（docs/ENTERPRISE_ROUNDS.md R1.1） */
    val butlerPrefs: ButlerPrefs = ButlerPrefs(),
    /** 暂停到何时：ISO 时间，或 "forever"；null 表示未暂停（R1.2） */
    val pausedUntil: String? = null,
)

/** proactivity：quiet / balanced / active */
@Serializable
data class ButlerPrefs(
    val quietStart: String = "22:30",
    val quietEnd: String = "07:30",
    val dailyLimit: Int = 5,
    val proactivity: String = "balanced",
)

// ---------------- 用量、设备（docs/ENTERPRISE_ROUNDS.md R2） ----------------

@Serializable
data class PurposeUsage(val purpose: String, val label: String = purpose, val calls: Int = 0, val tokens: Long = 0)

@Serializable
data class UsagePeriod(
    val calls: Int = 0,
    val tokens: Long = 0,
    val cloudCalls: Int = 0,
    val byPurpose: List<PurposeUsage> = emptyList(),
)

@Serializable
data class ProviderBudget(val provider: String, val budget: Long, val used: Long)

@Serializable
data class Usage(
    val today: UsagePeriod = UsagePeriod(),
    val month: UsagePeriod = UsagePeriod(),
    val budgets: List<ProviderBudget> = emptyList(),
)

@Serializable
data class PairedDevice(
    val id: String,
    val label: String,
    val kind: String = "device",
    val createdAt: String,
    val lastUsedAt: String? = null,
    val current: Boolean = false,
)

@Serializable
data class DevicesResponse(val devices: List<PairedDevice> = emptyList())

@Serializable
data class StewardResetResult(val observations: Int = 0, val notes: Int = 0, val wakes: Int = 0, val portrait: Int = 0)

/** 管家人设（docs/BENCHMARK_MUSE.md M2）。since：开始陪伴的日期（YYYY-MM-DD）。 */
@Serializable
data class Persona(
    val name: String = "Hearth",
    val style: String = "concise",
    val emoji: String? = null,
    val extra: String? = null,
    val since: String? = null,
)

@Serializable
data class AuditEntry(
    val id: String,
    val ts: String,
    val actor: String = "",
    val action: String,
    val decision: String? = null,
    val target: String? = null,
    val sensitivity: String? = null,
    val zone: Zone? = null,
    val provider: String? = null,
    val model: String? = null,
    val tokensIn: Int? = null,
    val tokensOut: Int? = null,
    val durationMs: Int? = null,
)
