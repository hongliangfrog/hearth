package com.hearth.core.network

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/*
 * 卡片接口的网络 DTO（R06 B-10）。GET /cards 的卡片体是联合类型-heavy，交给 core:model 的
 * CardParser 手动解析，所以这里 cards 用 JsonElement 原样接住，Repository 再逐张 parseCard。
 * 字段全部带默认值 + ignoreUnknownKeys/coerceInputValues，服务端加减字段都不崩。
 */

/** GET /api/v1/cards → { cards: [...] }。 */
@Serializable
data class CardsResponse(val cards: List<JsonElement> = emptyList())

/** POST /api/v1/cards/:id/actions/:index → DispatchResult（gateway/cards/dispatcher.ts）。 */
@Serializable
data class CardActionResult(
    val ok: Boolean = false,
    /** 回写给卡片展示的一句话（服务端已生成并落库，仍可能带内部编号，渲染前过 TextSanitizer）。 */
    val result: String = "",
    /** 可撤销项的管家日志 ID 列表（tool/batch 成功时收集）。 */
    val undo: List<String> = emptyList(),
    /** deep：后台任务 ID。 */
    val taskId: String? = null,
    /** ask：要替主人发到聊天的话。 */
    val prompt: String? = null,
    /** open：手机内导航目标。 */
    val open: OpenTarget? = null,
)

@Serializable
data class OpenTarget(val target: String = "", val id: String? = null)

/** POST /api/v1/cards/:id/dismiss 的请求体（mute 可空，空则只收起不静默）。 */
@Serializable
data class DismissBody(val mute: String? = null)

/** 只要 { ok } 的简单回包（dismiss）。 */
@Serializable
data class SimpleOk(val ok: Boolean = true)
