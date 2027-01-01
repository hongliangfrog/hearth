package com.hearth.feature.advice

import com.hearth.core.model.AdviceViewDto

/*
 * 建议页的纯逻辑（R06 M7 B-14）：把「什么时候还在等生成、什么时候该停」从协程里剥出来，
 * 单测不起 ViewModel、不连网络，直接对拍这几条判定。
 */

/** 建议页的加载阶段。 */
enum class AdvicePhase {
    /** 正在 POST /advice 打开（还没结果） */
    Opening,

    /** 生成中：骨架屏 + 每 3 秒轮询 GET */
    Skeleton,

    /** 有可展示的一版建议 */
    Ready,

    /** 打开失败 / 建议被判失败 */
    Failed,
}

/** 轮询节奏与上限（SPEC §13.10：每 3 秒一次，最多 3 分钟）。 */
const val ADVICE_POLL_INTERVAL_MS = 3_000L
const val ADVICE_POLL_TIMEOUT_MS = 180_000L

/** 服务端 status 是否已到终态（不再需要轮询）。generating 之外都算终态。 */
internal fun isTerminalStatus(status: String): Boolean = status != "generating"

/** 从生成开始已等待 elapsedMs，是否已超过轮询上限（超时后停止轮询，文案改「好了会通知你」）。 */
internal fun pollTimedOut(elapsedMs: Long): Boolean = elapsedMs >= ADVICE_POLL_TIMEOUT_MS

/** 是否还应继续下一次轮询：状态仍是 generating 且没超时。 */
internal fun shouldKeepPolling(view: AdviceViewDto?, elapsedMs: Long): Boolean {
    if (pollTimedOut(elapsedMs)) return false
    return view?.status == "generating" || view == null
}

/**
 * 拿到一版 view 后该进入哪个阶段：
 * failed → Failed；有 current（ready）→ Ready；generating 且没超时 → Skeleton；generating 且超时 → Failed（停在超时提示）。
 */
internal fun phaseForView(view: AdviceViewDto?, timedOut: Boolean): AdvicePhase = when {
    view == null -> AdvicePhase.Failed
    view.status == "ready" && view.current != null -> AdvicePhase.Ready
    view.status == "generating" && !timedOut -> AdvicePhase.Skeleton
    view.status == "generating" && timedOut -> AdvicePhase.Failed
    view.status == "failed" -> AdvicePhase.Failed
    else -> AdvicePhase.Failed
}

/** 一键排好时挑出可执行的计划步下标（tool/batch），跳过没有 do 或 do 不可执行的一步。 */
internal fun actionableStepIndexes(view: AdviceViewDto?): List<Int> =
    view?.current?.plan?.mapIndexedNotNull { i, s -> if (s.actionable) i else null }.orEmpty()

/** 七类对象的中文标签（SPEC §13.10 顶部「事务 · …」，与服务端 SUBJECT_LABELS 对齐）。 */
internal fun subjectKindLabel(kind: String): String = when (kind) {
    "matter" -> "事务"
    "plan" -> "计划"
    "reminder" -> "提醒"
    "goal" -> "目标"
    "calendar" -> "日程"
    "card" -> "卡片"
    "topic" -> "话题"
    else -> "这件事"
}

/** 「谁做」胶囊文案（服务端 WHO_CN：me/butler/family）。 */
internal fun whoLabel(who: String): String = when (who) {
    "butler" -> "管家"
    "family" -> "家人"
    else -> "你"
}
