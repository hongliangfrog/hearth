package com.hearth.core.network

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/*
 * “懂我”的管家接口 DTO（packages/gateway/src/routes/mind.ts、packages/store/src/repos/mind.ts）。
 * 字段名与服务端一致；服务端新增字段由 Json.ignoreUnknownKeys 吸收。
 */

// ---------------- 发现 ----------------

@Serializable data class InsightEvidence(val ref: String, val text: String? = null)

@Serializable data class InsightAction(
    val label: String,
    val tool: String? = null,
    val args: JsonObject? = null,
    val delegate: String? = null,
)

@Serializable data class Insight(
    val id: String,
    val kind: String = "",
    val title: String,
    val body: String = "",
    val evidence: List<InsightEvidence> = emptyList(),
    val impact: Double = 0.0,
    val urgency: Double = 0.0,
    val confidence: Double = 0.0,
    val score: Double = 0.0,
    val actions: List<InsightAction> = emptyList(),
    /** detector / model */
    val source: String = "detector",
    /** open / delivered / acted / dismissed / muted / expired */
    val status: String = "open",
    val createdAt: String = "",
)

@Serializable data class InsightWeight(val kind: String, val weight: Double = 1.0, val useful: Int = 0, val useless: Int = 0)
@Serializable data class InsightsResponse(val items: List<Insight> = emptyList(), val weights: List<InsightWeight> = emptyList())
@Serializable data class InsightScanResponse(val found: Int = 0, val items: List<Insight> = emptyList())

/** verdict：useful / useless / never / acted */
@Serializable data class InsightFeedbackBody(val verdict: String)
@Serializable data class InsightActBody(val action: Int)
@Serializable data class TaskRef(val taskId: String? = null)

// ---------------- 决策说明 ----------------

@Serializable data class MemoOption(
    val id: String,
    val title: String,
    val pros: List<String> = emptyList(),
    val cons: List<String> = emptyList(),
    val cost: String? = null,
    val time: String? = null,
    val risk: String? = null,
)

@Serializable data class MemoFact(val text: String, val source: String = "")

@Serializable data class MemoContent(
    val goal: String = "",
    val constraints: List<String> = emptyList(),
    val options: List<MemoOption> = emptyList(),
    val recommend: String = "",
    val why: String = "",
    val usedTraits: List<String> = emptyList(),
    val facts: List<MemoFact> = emptyList(),
    val assumptions: List<String> = emptyList(),
    val risks: List<String> = emptyList(),
    val next: List<String> = emptyList(),
    val matterId: String? = null,
)

@Serializable data class DecisionMemo(
    val id: String,
    val matterId: String? = null,
    val conversationId: String? = null,
    val memo: MemoContent = MemoContent(),
    val chosenOption: String? = null,
    val chosenNote: String? = null,
    val chosenAt: String? = null,
    val createdAt: String = "",
) {
    val open: Boolean get() = chosenOption == null
}

@Serializable data class DecisionsResponse(val items: List<DecisionMemo> = emptyList())
@Serializable data class ChooseBody(val option: String, val note: String? = null)
@Serializable data class ChooseResponse(val memo: DecisionMemo? = null, val taskId: String? = null)

// ---------------- 复盘 ----------------

@Serializable data class Review(
    val id: String,
    /** matter / daily / weekly / monthly */
    val kind: String,
    val period: String = "",
    val title: String,
    val body: String = "",
    val actions: List<InsightAction> = emptyList(),
    val evidence: List<InsightEvidence> = emptyList(),
    val createdAt: String = "",
)

@Serializable data class ReviewsResponse(val items: List<Review> = emptyList())
@Serializable data class RunReviewBody(val kind: String)
@Serializable data class RunReviewResponse(val review: Review? = null)

// ---------------- 用户模型 ----------------

@Serializable data class TraitEvidence(val type: String, val ref: String? = null, val note: String? = null, val at: String = "")

@Serializable data class UserTrait(
    val id: String,
    /** fact / preference / routine / decision_style / relation / goal */
    val kind: String,
    val key: String,
    /** 服务端是任意 JSON；展示时转成文字 */
    val value: JsonElement? = null,
    val confidence: Double = 0.0,
    /** confirmed / inferred / rejected */
    val status: String = "inferred",
    val evidence: List<TraitEvidence> = emptyList(),
    val updatedAt: String = "",
)

@Serializable data class TraitsResponse(val items: List<UserTrait> = emptyList())
@Serializable data class TraitPatch(val status: String? = null, val value: String? = null)

// ---------------- 多图 ----------------

@Serializable data class MediaImage(val data: String, val mimeType: String, val ocrText: String? = null)

/** source：share / gallery / screenshot / capture / chat */
@Serializable data class MediaBatchBody(val source: String, val note: String? = null, val images: List<MediaImage>)

@Serializable data class MediaItemView(
    val id: String,
    val idx: Int = 0,
    val kind: String? = null,
    val visionText: String? = null,
    val ocrText: String? = null,
    /** pending / done / failed / skipped */
    val status: String = "pending",
    val error: String? = null,
)

@Serializable data class MediaAnalysisTodo(val title: String, val due: String? = null, val amount: Double? = null, val note: String? = null)
@Serializable data class MediaAnalysisInsight(val title: String, val why: String = "")

@Serializable data class MediaAnalysis(
    val summary: String = "",
    val todos: List<MediaAnalysisTodo> = emptyList(),
    val memories: List<String> = emptyList(),
    val insights: List<MediaAnalysisInsight> = emptyList(),
    val questions: List<String> = emptyList(),
)

@Serializable data class MediaBatchView(
    val id: String,
    val source: String = "",
    val note: String? = null,
    val count: Int = 0,
    /** processing / done / partial / failed */
    val status: String = "processing",
    val summary: String? = null,
    val analysis: MediaAnalysis? = null,
    val createdAt: String = "",
    val items: List<MediaItemView> = emptyList(),
) {
    val finished: Boolean get() = status != "processing"
    val processed: Int get() = items.count { it.status != "pending" }
}

// ---------------- 手机敏感能力使用审计 ----------------

@Serializable data class DeviceUsageItem(val capability: String, val reason: String? = null, val actor: String, val at: String)
@Serializable data class DeviceUsageItemsBody(val items: List<DeviceUsageItem>)
@Serializable data class DeviceUsageItemsResponse(val items: List<DeviceUsageItem> = emptyList())
