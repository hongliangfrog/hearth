package com.hearth.core.model

/*
 * 专家建议协议 Kotlin 版（R06 M7 B-12，对齐 packages/core/src/advice.ts + gateway/advice/service.ts 的 AdviceView）。
 *
 * current（一版建议）里 perspectives / tradeoffs / plan / evidence 都是数组套对象，plan[].do 与卡片按钮
 * 同一套联合类型；这里跟 CardParser 一样用 kotlinx JsonObject 手动按字段分派，字段缺失走默认值。
 *
 * 铁律：任何字段缺失 / 类型不认识都不许崩——校验与拒绝是服务端的事，App 只负责「能解就画、解不了就跳过」。
 * 给主人看的文字（summary / points / step …）渲染前一律过 TextSanitizer，这里只负责结构化落地。
 */

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/** 建议绑定的对象：kind 是七类之一，topic 时 id 为空、title 是话题原文。 */
data class AdviceSubjectDto(val kind: String, val id: String, val title: String)

/** Hearth 补全的专业元信息（label 供头部展示，regulated 决定是否显示免责声明）。 */
data class DisciplineMetaDto(val id: String, val label: String, val regulated: Boolean)

/** 一个专业视角：headline + 2–4 条要点，可选风险提示。 */
data class PerspectiveDto(val discipline: String, val headline: String, val points: List<String>, val risk: String?)

/** 专业之间的取舍：between 是两个 discipline id。 */
data class TradeoffDto(val between: List<String>, val text: String)

/** 行动计划的一步。doKind 来自 plan[].do.kind（tool/batch/deep/ask/open），只有 tool/batch 能一键执行。 */
data class AdvicePlanStepDto(val step: String, val who: String, val due: String?, val doKind: String?) {
    val actionable: Boolean get() = doKind == "tool" || doKind == "batch"
}

data class AdviceEvidenceDto(val label: String, val at: String?, val url: String?)

/** 一版建议的完整内容（version + Hearth 补的 disciplines / disclaimer / createdAt）。 */
data class AdviceVersionDto(
    val version: Int,
    val summary: String,
    val because: List<String>,
    val perspectives: List<PerspectiveDto>,
    val tradeoffs: List<TradeoffDto>,
    val plan: List<AdvicePlanStepDto>,
    val questions: List<String>,
    val evidence: List<AdviceEvidenceDto>,
    val disciplines: List<DisciplineMetaDto>,
    val disclaimer: String?,
    val changeNote: String?,
    val createdAt: String,
)

/** 版本切换下拉里的一行。 */
data class AdviceVersionInfoDto(val version: Int, val createdAt: String, val changeNote: String?)

/** GET /api/v1/advice/:id 的响应（AdviceView）。current 缺省时代表还在生成或失败。 */
data class AdviceViewDto(
    val id: String,
    val subject: AdviceSubjectDto,
    /** generating / ready / failed */
    val status: String,
    val version: Int,
    val stale: Boolean,
    val versions: List<AdviceVersionInfoDto>,
    val current: AdviceVersionDto?,
    val conversationId: String,
    val error: String?,
)

/** POST /api/v1/advice 的响应（OpenResult）：拿到 adviceId 后再 GET view 或直接进骨架轮询。 */
data class AdviceOpenDto(
    val adviceId: String,
    val conversationId: String,
    val status: String,
    val version: Int,
    val stale: Boolean,
    val taskId: String?,
)

/** GET /api/v1/advice/summary 列表徽标的一条。 */
data class AdviceBadgeDto(
    val kind: String,
    val id: String,
    val adviceId: String,
    val status: String,
    val version: Int,
    val stale: Boolean,
)

object AdviceParser {

    /** GET /api/v1/advice/:id 的响应；缺 id / conversationId 视为解不了，返回 null。 */
    fun parseView(root: JsonElement?): AdviceViewDto? {
        val obj = root as? JsonObject ?: return null
        val id = obj.str("id") ?: return null
        val conversationId = obj.str("conversationId") ?: return null
        return AdviceViewDto(
            id = id,
            subject = parseSubject(obj["subject"] as? JsonObject),
            status = obj.str("status") ?: "generating",
            version = obj["version"]?.jsonPrimitive?.intOrNull ?: 0,
            stale = obj.bool("stale") == true,
            versions = (obj["versions"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.map { AdviceVersionInfoDto(it["version"]?.jsonPrimitive?.intOrNull ?: 0, it.str("createdAt").orEmpty(), it.str("changeNote")) }
                .orEmpty(),
            current = parseVersion(obj["current"] as? JsonObject),
            conversationId = conversationId,
            error = obj.str("error"),
        )
    }

    /**
     * 一版建议：既能解析服务端 AdviceView.current（带 version / disciplines / disclaimer），
     * 也能解析契约样例里的引擎输入（不带这些补全字段，走默认值）。缺 summary 视为解不了。
     */
    fun parseVersion(obj: JsonObject?): AdviceVersionDto? {
        if (obj == null) return null
        val summary = obj.str("summary") ?: return null
        return AdviceVersionDto(
            version = obj["version"]?.jsonPrimitive?.intOrNull ?: 1,
            summary = summary,
            because = obj.strList("because"),
            perspectives = (obj["perspectives"] as? JsonArray)
                ?.mapNotNull { p ->
                    val po = p as? JsonObject ?: return@mapNotNull null
                    val headline = po.str("headline") ?: return@mapNotNull null
                    PerspectiveDto(
                        discipline = po.str("discipline").orEmpty(),
                        headline = headline,
                        points = po.strList("points"),
                        risk = po.str("risk"),
                    )
                }
                .orEmpty(),
            tradeoffs = (obj["tradeoffs"] as? JsonArray)
                ?.mapNotNull { t ->
                    val to = t as? JsonObject ?: return@mapNotNull null
                    val text = to.str("text") ?: return@mapNotNull null
                    TradeoffDto((to["between"] as? JsonArray)?.mapNotNull { it.strOrNull() }.orEmpty(), text)
                }
                .orEmpty(),
            plan = (obj["plan"] as? JsonArray)
                ?.mapNotNull { s ->
                    val so = s as? JsonObject ?: return@mapNotNull null
                    val step = so.str("step") ?: return@mapNotNull null
                    AdvicePlanStepDto(step, so.str("who") ?: "me", so.str("due"), (so["do"] as? JsonObject)?.str("kind"))
                }
                .orEmpty(),
            questions = obj.strList("questions"),
            evidence = (obj["evidence"] as? JsonArray)
                ?.mapNotNull { e ->
                    val eo = e as? JsonObject ?: return@mapNotNull null
                    val label = eo.str("label") ?: return@mapNotNull null
                    AdviceEvidenceDto(label, eo.str("at"), eo.str("url"))
                }
                .orEmpty(),
            disciplines = (obj["disciplines"] as? JsonArray)
                ?.mapNotNull { d ->
                    val dop = d as? JsonObject ?: return@mapNotNull null
                    DisciplineMetaDto(
                        dop.str("id").orEmpty(),
                        dop.str("label").orEmpty(),
                        dop.bool("regulated") == true,
                    )
                }
                .orEmpty(),
            disclaimer = obj.str("disclaimer"),
            changeNote = obj.str("changeNote"),
            createdAt = obj.str("createdAt").orEmpty(),
        )
    }

    private fun parseSubject(obj: JsonObject?): AdviceSubjectDto =
        AdviceSubjectDto(
            kind = obj?.str("kind") ?: "topic",
            id = obj?.str("id").orEmpty(),
            title = obj?.str("title").orEmpty(),
        )

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonElement.strOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

    private fun JsonObject.strList(key: String): List<String> =
        (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
}
