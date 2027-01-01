package com.hearth.core.ui

import com.hearth.core.model.CardActionDoDto
import com.hearth.core.model.CardDto

/*
 * 卡片在界面上的状态 + 按钮行为的纯归约（R06 B-8/B-10）。
 *
 * 聊天页与 Today 页都要「点按钮 → 3 秒内反馈 → 回写 / 撤销 / 收起 / 打开聊天 / 跳转」，
 * 两套 ViewModel 不能互相依赖，故把状态与行为归约放到 core/ui（两边都能用 api 引到 core:model）。
 * 归约只吃原始值（ok/result/undoId/kind），不碰 core:network 的响应类型，方便单测。
 */

/**
 * 一张呈现卡在界面上的状态。card 是不可变的 DTO；result / busy / dismissed / undo 都是本地态。
 * result 来自服务端回写（可能带内部编号），渲染前由 CardView 再过 TextSanitizer。
 */
data class PresentedCard(
    val card: CardDto,
    /** null 未处理；否则为按钮执行结果文案（成功回写 / 「正在算，好了告诉你」）。 */
    val result: String? = null,
    /** 请求已发出、结果还没回来（显示「处理中…」）。 */
    val busy: Boolean = false,
    /** 收起后不再占位。 */
    val dismissed: Boolean = false,
    /** 可撤销时服务端返回的管家日志 ID；null 表示这步没有撤销项。 */
    val undoJournalId: String? = null,
)

/** 动作种别（与 CardActionDoDto 一一对应），供归约与调用方分派导航。 */
fun CardActionDoDto.kindName(): String = when (this) {
    is CardActionDoDto.Tool -> "tool"
    is CardActionDoDto.Batch -> "batch"
    is CardActionDoDto.Deep -> "deep"
    is CardActionDoDto.Ask -> "ask"
    is CardActionDoDto.Dismiss -> "dismiss"
    is CardActionDoDto.Open -> "open"
}

/** 点下按钮、请求发出前：转圈防重复点。 */
fun PresentedCard.onStart(): PresentedCard = copy(busy = true, result = null)

/**
 * 按钮执行结果归约（3 秒内给反馈的核心）。ask / open 只清 busy，导航由调用方处理；
 * dismiss 收起；失败如实回写错误文字；tool / batch / deep 写结果并带上可撤销项（deep 的结果即「正在算，好了告诉你」）。
 */
fun PresentedCard.afterAction(ok: Boolean, result: String, undoJournalId: String?, kind: String): PresentedCard = when {
    kind == "ask" || kind == "open" -> copy(busy = false)
    kind == "dismiss" -> copy(busy = false, dismissed = true, result = result.ifBlank { "卡片已收起" })
    !ok -> copy(busy = false, result = result.ifBlank { "没办成，请重试" })
    else -> copy(
        busy = false,
        result = if (kind == "deep") result.ifBlank { "正在算，好了告诉你" } else result.ifBlank { "已办" },
        undoJournalId = undoJournalId ?: this.undoJournalId,
    )
}

/** 撤销完成后：写明「已撤销」并去掉撤销入口（一条时间线只能撤一次）。 */
fun PresentedCard.afterUndo(text: String): PresentedCard = copy(busy = false, result = text.ifBlank { "已撤销" }, undoJournalId = null)
