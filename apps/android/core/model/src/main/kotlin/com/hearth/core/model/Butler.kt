package com.hearth.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * 管家相关模型（docs/BUTLER_VISION.md、docs/NEXT_ITERATION.md），与服务端 /api/v1 的管家接口对应。
 * 金额单位为元（Double）；时间为 UTC ISO 8601，闹钟动作的 at 为家庭时区本地时间 "YYYY-MM-DD HH:mm"。
 */

// ---------------- 动作 ----------------

/**
 * 服务端描述的“可以一键执行的动作”。按 type 区分，字段按需出现；未知 type 由界面忽略。
 * 新增类型：服务端 packages/butler/src/actions.ts 加构造函数，这里加字段，core:ui 的 ActionExecutor 加分支。
 */
@Serializable
data class NudgeAction(
    val type: String,
    val label: String,
    /** copy */
    val text: String? = null,
    /** navigate */
    val query: String? = null,
    /** calendar */
    val title: String? = null,
    val start: String? = null,
    val end: String? = null,
    val location: String? = null,
    val notes: String? = null,
    /** alarm（本地时间） */
    val at: String? = null,
    val message: String? = null,
    /** open_app */
    val packageName: String? = null,
    val fallbackQuery: String? = null,
    /** dial */
    val number: String? = null,
    /** matter_done */
    val matterId: String? = null,
    /** ask */
    val prompt: String? = null,
    /** grant：管家申请开启的能力 ID */
    val capability: String? = null,
) {
    companion object {
        const val COPY = "copy"
        const val NAVIGATE = "navigate"
        const val CALENDAR = "calendar"
        const val ALARM = "alarm"
        const val OPEN_APP = "open_app"
        const val DIAL = "dial"
        const val MATTER_DONE = "matter_done"
        const val ASK = "ask"
        const val GRANT = "grant"
    }
}

// ---------------- 简报 ----------------

@Serializable
data class BriefingItem(
    val id: String,
    val kind: String,
    val title: String,
    val detail: String? = null,
    /** 为什么此刻提到它，例如“今天 10:00”“待取件” */
    val why: String? = null,
    val dueAt: String? = null,
    val urgent: Boolean = false,
    val actions: List<NudgeAction> = emptyList(),
    val nudgeId: String? = null,
    val category: String? = null,
    /** 步骤清单（docs/ITERATIONS.md V6） */
    val steps: List<MatterStep> = emptyList(),
)

@Serializable
data class MatterStep(val title: String, val done: Boolean = false)

@Serializable
data class Spending(
    val weekOut: Double = 0.0,
    /** 与过去 4 周平均相比的变化比例（-0.2 表示少 20%） */
    val weekVsAvg: Double? = null,
    val topCategory: String? = null,
    val monthOut: Double = 0.0,
)

/** 不属于任何事务的提醒（例如大额支出）。 */
@Serializable
data class ButlerAlert(
    val id: String,
    val category: String,
    val tier: String = "digest",
    val title: String,
    val body: String? = null,
    val actions: List<NudgeAction> = emptyList(),
    val createdAt: String = "",
)

@Serializable
data class Briefing(
    val generatedAt: String = "",
    val headline: String = "",
    val items: List<BriefingItem> = emptyList(),
    val spending: Spending? = null,
    val alerts: List<ButlerAlert> = emptyList(),
    val focusGoals: List<Goal> = emptyList(),
    /** 昨天管家做了什么 */
    val yesterday: Yesterday? = null,
)

@Serializable
data class Yesterday(val count: Int = 0, val summary: String = "")

// ---------------- 管家日志 ----------------

/** 管家做过的一件事（docs/BUTLER_UPGRADE.md 3.3）。kind 未知时界面用通用图标。 */
@Serializable
data class JournalEntry(
    val id: String,
    /** butler / engine:xxx / member:xxx */
    val actor: String = "butler",
    val kind: String,
    val summary: String,
    val matterId: String? = null,
    val goalId: String? = null,
    val createdAt: String,
    /** 中文来源：自动识别 / 管家 / 管家后台 / 你自己 / 定时任务（docs/ENTERPRISE_ROUNDS.md R2.3） */
    val source: String? = null,
    /** 主人给过的反馈：useful / useless / never（docs/LEAP.md L4.1） */
    val verdict: String? = null,
)

@Serializable
data class KindFeedback(
    val kind: String,
    val useful: Int = 0,
    val useless: Int = 0,
    val never: Int = 0,
    val opened: Int = 0,
    val ignored: Int = 0,
    val undone: Int = 0,
)

@Serializable
data class FeedbackNote(val kind: String? = null, val signal: String, val note: String, val at: String)

/** 管家这周学到了什么（GET /api/v1/feedback/summary） */
@Serializable
data class FeedbackSummary(
    val days: Int = 7,
    val byKind: List<KindFeedback> = emptyList(),
    val notes: List<FeedbackNote> = emptyList(),
    val total: Int = 0,
    val ignoreRate: Double? = null,
    val lastReview: String? = null,
)

@Serializable
enum class SnoozeOption(val label: String) {
    @SerialName("1h") OneHour("1 小时后"),
    @SerialName("tonight") Tonight("今晚"),
    @SerialName("tomorrow") Tomorrow("明早"),
    ;

    val wire: String get() = when (this) {
        OneHour -> "1h"
        Tonight -> "tonight"
        Tomorrow -> "tomorrow"
    }
}

/** 随手交给管家的结果：kind 为 parcel / bill / trip / appointment / todo / payment / dropped。 */
@Serializable
data class CaptureResult(
    val kind: String,
    val matter: CapturedMatter? = null,
    /** 图片交给管家时：模型从图片里转写出的文字 */
    val transcript: String? = null,
    /** kind = reminder 时：提醒时间（UTC ISO）与重复规则（R003） */
    val dueAt: String? = null,
    val repeat: String? = null,
)

@Serializable
data class CapturedMatter(val id: String, val title: String)

@Serializable
enum class FeedbackVerdict {
    @SerialName("useful") Useful,
    @SerialName("useless") Useless,
    @SerialName("mute") Mute,
    @SerialName("acted") Acted,
    @SerialName("dismissed") Dismissed,
}

// ---------------- 事务 ----------------

@Serializable
enum class MatterStatus {
    @SerialName("open") Open,
    @SerialName("done") Done,
    @SerialName("dismissed") Dismissed,
}

@Serializable
data class Matter(
    val id: String,
    val kind: String,
    val title: String,
    val detail: String? = null,
    val status: MatterStatus = MatterStatus.Open,
    val dueAt: String? = null,
    val goals: List<String> = emptyList(),
    val createdAt: String = "",
)

// ---------------- 目标 ----------------

@Serializable
enum class GoalTier {
    /** 重点：主动推进，可以打扰 */
    @SerialName("focus") Focus,

    /** 守望：留意异常，进简报 */
    @SerialName("watch") Watch,

    /** 休眠：能力或数据还不够，暂不行动 */
    @SerialName("dormant") Dormant,
    ;

    val label: String get() = when (this) {
        Focus -> "重点"
        Watch -> "守望"
        Dormant -> "休眠"
    }

    /** 与服务端一致的取值，用于请求体 */
    val wire: String get() = name.lowercase()
}

@Serializable
data class CapabilityRef(val id: String, val label: String)

@Serializable
data class MissingCapability(
    val id: String,
    val label: String,
    /** 能力阶梯 1–4（docs/BUTLER_VISION.md 第 4 章） */
    val stage: Int = 1,
    val score: Double? = null,
)

@Serializable
data class GoalActivity(val open: Int = 0, val done: Int = 0)

@Serializable
data class Goal(
    val id: String,
    val title: String,
    val why: String? = null,
    val domain: String = "",
    val owner: String = "household",
    val declaredTier: GoalTier = GoalTier.Watch,
    val effectiveTier: GoalTier = GoalTier.Watch,
    val does: List<String> = emptyList(),
    val sources: List<String> = emptyList(),
    val requires: List<CapabilityRef> = emptyList(),
    val missing: List<MissingCapability> = emptyList(),
    val canWake: Boolean = false,
    val activity: GoalActivity? = null,
)

@Serializable
data class GoalsOverview(
    val maxFocus: Int = 5,
    /** 领域 ID → 中文名 */
    val domains: Map<String, String> = emptyMap(),
    val goals: List<Goal> = emptyList(),
)

@Serializable
data class Capability(
    val id: String,
    val label: String,
    val stage: Int = 1,
    val available: Boolean = false,
    val score: Double? = null,
    val evaluatedWith: String? = null,
    val evaluatedAt: String? = null,
)

// ---------------- 记账 ----------------

@Serializable
data class CategoryAmount(val category: String, val amount: Double, val count: Int = 0)

@Serializable
data class Txn(
    val id: String,
    val direction: String,
    val amount: Double,
    val merchant: String? = null,
    val category: String = "其他",
    val cardTail: String? = null,
    val occurredAt: String,
)

@Serializable
data class FinanceSummary(
    val days: Int = 30,
    val totalOut: Double = 0.0,
    val totalIn: Double = 0.0,
    val byCategory: List<CategoryAmount> = emptyList(),
    val recent: List<Txn> = emptyList(),
)

// ---------------- 家庭档案与入职 ----------------

@Serializable
data class ProfileFact(val category: String, val key: String, val value: String)

@Serializable
enum class OnboardingStep {
    @SerialName("profile") Profile,
    @SerialName("goals") Goals,
    @SerialName("permissions") Permissions,
    @SerialName("done") Done,
    ;

    val wire: String get() = name.lowercase()
}

/** 某个信息来源被哪些目标需要（用于逐项申请权限时说明理由）。 */
@Serializable
data class SourceNeed(val id: String, val label: String, val goals: List<String> = emptyList())

@Serializable
data class Onboarding(
    val step: OnboardingStep = OnboardingStep.Profile,
    val completedAt: String? = null,
    val sources: List<SourceNeed> = emptyList(),
)

// ---------------- 信号 ----------------

/** 管家推给这台手机的一条通知（GET /api/v1/outbox）。 */
@Serializable
data class OutboxRef(
    val nudgeId: String? = null,
    val reminderId: String? = null,
    val matterId: String? = null,
    val taskId: String? = null,
    /** 主动发现：通知按钮据此调用 /insights/:id/act 与 /feedback */
    val insightId: String? = null,
    val insightActions: List<String> = emptyList(),
    val decisionId: String? = null,
    /** 等你决定（需求 11.4）：待确认操作编号，通知按钮直接调用 /confirmations/:id */
    val pendingId: String? = null,
    /** 决定题选项（顺序即手机上按钮的顺序，最多 3 个） */
    val options: List<String> = emptyList(),
    /** 放手档位升档提议：值为类别，“好”调用 /autonomy/upgrade（需求 12.3） */
    val autonomyUpgrade: String? = null,
)

@Serializable
data class OutboxItem(
    val id: String,
    val title: String,
    val body: String,
    val priority: Int = 3,
    val ref: OutboxRef = OutboxRef(),
    val createdAt: String,
)

@Serializable
data class OutboxResponse(val items: List<OutboxItem>, val cursor: String? = null)

/** 家庭成员（GET /api/v1/members）。 */
data class FamilyMember(
    val id: String,
    val name: String,
    /** admin / adult / teen / child / elder */
    val role: String,
    val devices: Int,
    val me: Boolean,
)

/** 手机日历中的一次日程（只读同步，PUT /api/v1/calendar）。 */
@Serializable
data class CalendarEvent(
    val eventId: String,
    val title: String,
    val location: String? = null,
    val startAt: String,
    val endAt: String,
    val allDay: Boolean = false,
)

/** 一个时间窗口内的全部日程：服务端用它整体替换该窗口的镜像。 */
@Serializable
data class CalendarWindow(val from: String, val to: String, val events: List<CalendarEvent>)

/** 手机采集到的原始信号（短信、通知、分享）。验证码类内容在手机端就丢弃，不上传。 */
@Serializable
data class RawSignal(
    val sourceId: String,
    /** sms / notification / share / manual */
    val source: String,
    val sender: String? = null,
    val title: String? = null,
    val text: String,
    val receivedAt: String,
)

@Serializable
data class IngestResult(val accepted: Int = 0, val duplicates: Int = 0, val dropped: Int = 0)

// ---------------- 管家任务 ----------------

@Serializable
enum class TaskStatus {
    @SerialName("queued") Queued,
    @SerialName("running") Running,
    @SerialName("done") Done,
    @SerialName("failed") Failed,
    @SerialName("cancelled") Cancelled,
    ;

    val active: Boolean get() = this == Queued || this == Running
}

/** 交代给管家在后台处理的一件事（docs/GAP_ANALYSIS.md 3.1）。 */
@Serializable
data class ButlerTask(
    val id: String,
    val engineId: String = "",
    val conversationId: String,
    val kind: String = "ask",
    val title: String,
    val prompt: String = "",
    val status: TaskStatus = TaskStatus.Queued,
    val result: String? = null,
    val error: String? = null,
    val toolCalls: Int = 0,
    val createdAt: String = "",
    val finishedAt: String? = null,
)
