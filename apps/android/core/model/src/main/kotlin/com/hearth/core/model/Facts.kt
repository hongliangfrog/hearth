package com.hearth.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/*
 * 事实账本 DTO（EVOLUTION_DESIGN §4.4 / E3-15）：与服务端
 * packages/gateway/src/routes/evolution.ts 的 facts 路由逐字段对齐。
 * attrs 保留 JsonObject：服务端是 Record<string, unknown>，展示层按键挑。
 */

/** 一条事实。GET /api/v1/facts 与 /api/v1/facts/{kind}/{id} 共用；详情端点额外摊平 matters。 */
@Serializable
data class Fact(
    val id: String,
    val kind: String,
    val title: String,
    val attrs: JsonObject = JsonObject(emptyMap()),
    val confidence: Double = 0.0,
    val verifiedAt: String? = null,
    val status: String = "active",
    val dueAt: String? = null,
    val amountCents: Long? = null,
    val occurredAt: String? = null,
    val createdAt: String = "",
    val updatedAt: String = "",
    val sources: List<FactSource> = emptyList(),
    val needsConfirm: Boolean = false,
    /** 只有详情端点返回；列表里没有时为空表 */
    val matters: List<FactMatter> = emptyList(),
)

/** 事实的出处：label 是人话（"短信"/"截图 · 护照"），field 是命中的字段名。 */
@Serializable
data class FactSource(
    val id: String = "",
    val lifeEventId: String? = null,
    val field: String? = null,
    val label: String? = null,
    val createdAt: String = "",
)

/** 挂在事实上的关联事务（详情端点）：status open / done / ... */
@Serializable
data class FactMatter(
    val id: String,
    val title: String,
    val status: String,
    val dueAt: String? = null,
)

/** 一个域的完整度（GET /api/v1/facts/completeness）：total 条里 complete 条，ratio 可为 null。 */
@Serializable
data class FactDomain(
    val domain: String,
    val title: String,
    val total: Int = 0,
    val complete: Int = 0,
    val ratio: Double? = null,
    val next: FactNext? = null,
    /** 域卡片上的补充一行（目前只有「钱」：近 30 天的流水摘要）；可缺省。 */
    val summary: String? = null,
)

/** 域内最近要到期的事实摘要（"证件与资产 · 护照 到期 2027-05-01"）。 */
@Serializable
data class FactNext(
    val title: String,
    val dueAt: String,
)
