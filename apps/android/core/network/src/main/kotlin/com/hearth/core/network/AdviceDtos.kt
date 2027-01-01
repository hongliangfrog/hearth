package com.hearth.core.network

import kotlinx.serialization.Serializable

/*
 * 专家建议接口的网络 DTO（R06 M7 B-12）。与 packages/gateway/src/routes/advice.ts 四个端点对齐：
 *   POST /advice            → AdviceOpenResult（扁平、稳定，直接 @Serializable）
 *   GET  /advice/:id        → AdviceView（深嵌套 + plan.do 联合类型）用 JsonElement 原样接住，交给 AdviceParser
 *   GET  /advice/summary    → AdviceSummaryResponse（列表徽标）
 *   POST /advice/:id/plan/:i→ AdvicePlanResult（一键执行一步，形状同卡片 DispatchResult）
 * 请求体 subjectRefSchema 是 strict：kind 必填，id/title 各自可选。显式空值由 Json.explicitNulls=false 省略。
 */

/** POST /api/v1/advice 请求体里的对象引用（非 topic 用 id，topic 用 title）。 */
@Serializable
data class AdviceSubjectBody(val kind: String, val id: String? = null, val title: String? = null)

@Serializable
data class AdviceOpenBody(val subject: AdviceSubjectBody, val refresh: Boolean? = null)

/** OpenResult（gateway/advice/service.ts）。refresh=true 或首次会拉起后台生成任务，返回 status=generating。 */
@Serializable
data class AdviceOpenResult(
    val adviceId: String = "",
    val conversationId: String = "",
    val status: String = "generating",
    val version: Int = 0,
    val stale: Boolean = false,
    val taskId: String? = null,
)

/** GET /api/v1/advice/summary 的一条徽标。 */
@Serializable
data class AdviceSummaryItem(
    val kind: String = "",
    val id: String = "",
    val adviceId: String = "",
    val status: String = "",
    val version: Int = 0,
    val stale: Boolean = false,
)

@Serializable
data class AdviceSummaryResponse(val items: List<AdviceSummaryItem> = emptyList())

/** GET /api/v1/advice/:id 的响应体是整个 AdviceView（不是包裹对象），接口直接声明返回 JsonElement，
 * 交给 core:model 的 AdviceParser.parseView 手动解析，缺字段不崩。 */

/** POST /api/v1/advice/:id/plan/:index 的回包（routes/advice.ts 返回 { ok, result, undo? }）。 */
@Serializable
data class AdvicePlanResult(
    val ok: Boolean = false,
    val result: String = "",
    val undo: List<String>? = null,
)
