package com.hearth.core.model

/*
 * 卡片协议 Kotlin 版（R06 B-6，对齐 packages/core/src/card.ts + contracts/cards/card.schema.json）。
 *
 * blocks（按 type 分十三种：原五种 + V3 3.7 新增八种）与 action.do（按 kind 分六种）都是联合类型，无法用 @Serializable 自动套，
 * 这里用 kotlinx JsonObject 手动按字段分派解析（写法参照 core/network/ChatStream.kt）。
 *
 * 铁律：任何字段缺失 / 类型不认识都不许崩——未知块类型 / 未知动作 kind 返回 null 并跳过，
 * 校验与拒绝是服务端的事，App 只负责「能解就画、解不了就跳过」。
 */

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

// ---------------- 内容块 ----------------

/** 时间胶囊：overdue 红、soon 橙、normal 灰（urgency 用字符串接，服务端加一档不崩）。 */
data class TimeChipDto(val text: String, val at: String?, val urgency: String)

/** 内容块的形态，按 type 分派；未知类型、缺关键字段的解析成 null 被跳过（旧 App 遇到新类型同样跳过）。 */
sealed interface CardBlockDto {
    /** 左标签 + 右正文 + 可选时间胶囊的对照行。 */
    data class Row(val label: String, val text: String, val chip: TimeChipDto?)
    data class Rows(val rows: List<Row>) : CardBlockDto
    data class Status(val caption: String, val title: String, val sub: String?) : CardBlockDto
    data class Focus(val caption: String, val title: String, val sub: String?) : CardBlockDto
    data class Note(val text: String) : CardBlockDto
    data class MetricItem(val label: String, val value: String, val trend: String?)
    data class Metrics(val items: List<MetricItem>) : CardBlockDto

    // ---- V3 3.7：Today 卡片的展示形态扩展（只是「怎么画」，不带任何新操作） ----

    /** 进度：目标 / 预算 / 计划。value、target 由代码算好；target ≤ 0 的不画。 */
    data class Progress(val caption: String, val value: Double, val target: Double, val unit: String, val text: String?) : CardBlockDto
    /** 趋势小图：≤ 30 个点；labels 可空（只标首尾）；highlight 是最后一点旁的一句话。 */
    data class Trend(val caption: String, val points: List<Double>, val labels: List<String>, val unit: String, val highlight: String?, val style: String) : CardBlockDto
    /** 倒计时：days 由代码算好（负数 = 已过期 N 天）。 */
    data class Countdown(val title: String, val days: Int, val at: String?, val sub: String?) : CardBlockDto
    data class CheckItem(val text: String, val done: Boolean)
    data class Checklist(val items: List<CheckItem>) : CardBlockDto
    /** 时间轴的一格：state = past / now / next。 */
    data class TimelineItem(val time: String, val title: String, val state: String, val sub: String?)
    data class Timeline(val items: List<TimelineItem>) : CardBlockDto
    /** 回忆：那年今日的一段原文 + 日期 + 出处。 */
    data class Memory(val date: String, val text: String, val source: String?) : CardBlockDto
    /** 缩略图：本机图片 uri（content:// 或 file://）+ 说明；图丢了只显示说明。 */
    data class Thumb(val uri: String, val caption: String?) : CardBlockDto
    /** 两数对比：本月 vs 上月。delta 文字与 direction（up / down / flat）由代码算。 */
    data class Compare(val caption: String, val leftLabel: String, val leftValue: String, val rightLabel: String, val rightValue: String, val delta: String?, val direction: String?) : CardBlockDto
}

// ---------------- 按钮动作 ----------------

/** 按钮要做的事，按 kind 分派；App 用 kind 决定点下去后的行为。 */
sealed interface CardActionDoDto {
    /** 白名单写工具：App 只发 POST /cards/:id/actions/:index，参数不落到 App。 */
    data class Tool(val name: String) : CardActionDoDto
    data class Batch(val count: Int) : CardActionDoDto
    data class Deep(val goal: String) : CardActionDoDto
    data class Ask(val prompt: String) : CardActionDoDto
    data class Dismiss(val mute: String) : CardActionDoDto
    data class Open(val target: String, val id: String?) : CardActionDoDto
}

data class CardActionDto(val label: String, val style: String, val doIt: CardActionDoDto)

// ---------------- 卡片 ----------------

data class CardTagDto(val period: String, val label: String, val icon: String)

/** 依据：label 必给，ref 可选（内部 id 只作数据，永不渲染给主人）。 */
data class CardEvidenceDto(val label: String, val at: String?, val refKind: String?, val refUrl: String?)

data class CardDto(
    val id: String,
    val topic: String,
    val tag: CardTagDto,
    val tone: String,
    val headline: String,
    val detail: String?,
    val blocks: List<CardBlockDto>,
    val actions: List<CardActionDto>,
    val evidence: List<CardEvidenceDto>,
    val priority: Double,
    /** active / done / dismissed / expired（服务端注入；缺省当 active）。 */
    val status: String,
    /** 按钮执行后的回写文案（服务端注入，可能带内部编号，渲染前过 TextSanitizer）。 */
    val result: String?,
    val createdAt: String,
)

/**
 * 手动 JSON → DTO 解析器。所有入口都吃已解析好的 JsonObject，字段缺失走默认值，
 * 未知 type / kind 跳过不崩。
 */
object CardParser {

    /** GET /api/v1/cards 的 `{ cards: [...] }`；解不了的单张跳过。 */
    fun parseList(root: JsonElement?): List<CardDto> {
        val arr = root as? JsonObject ?: return emptyList()
        return (arr["cards"] as? JsonArray)
            ?.mapNotNull { parseCard(it as? JsonObject) }
            .orEmpty()
    }

    /** 一张卡。缺 id/status 等注入字段时用默认值兜住（旧服务端或 SSE 早于入库的边界）。 */
    fun parseCard(obj: JsonObject?): CardDto? {
        if (obj == null) return null
        val headline = obj.str("headline") ?: return null // 没结论的卡不画
        return CardDto(
            id = obj.str("id").orEmpty(),
            topic = obj.str("topic").orEmpty(),
            tag = parseTag(obj["tag"] as? JsonObject),
            tone = obj.str("tone") ?: "blue",
            headline = headline,
            detail = obj.str("detail"),
            blocks = (obj["blocks"] as? JsonArray)
                ?.mapNotNull { parseBlock(it as? JsonObject) }
                .orEmpty(),
            actions = (obj["actions"] as? JsonArray)
                ?.mapNotNull { parseAction(it as? JsonObject) }
                .orEmpty(),
            evidence = (obj["evidence"] as? JsonArray)
                ?.mapNotNull { parseEvidence(it as? JsonObject) }
                .orEmpty(),
            priority = obj["priority"]?.jsonPrimitive?.doubleOrNull ?: 0.5,
            status = obj.str("status") ?: "active",
            result = obj.str("result"),
            createdAt = obj.str("createdAt").orEmpty(),
        )
    }

    private fun parseTag(obj: JsonObject?): CardTagDto =
        CardTagDto(
            period = obj?.str("period").orEmpty(),
            label = obj?.str("label").orEmpty(),
            icon = obj?.str("icon") ?: "spark",
        )

    private fun parseChip(obj: JsonObject?): TimeChipDto? {
        val text = obj?.str("text") ?: return null
        return TimeChipDto(text, obj.str("at"), obj.str("urgency") ?: "normal")
    }

    private fun parseBlock(obj: JsonObject?): CardBlockDto? {
        if (obj == null) return null
        return when (obj.str("type")) {
            "rows" -> {
                val rows = (obj["rows"] as? JsonArray)
                    ?.mapNotNull { r ->
                        val ro = r as? JsonObject ?: return@mapNotNull null
                        val text = ro.str("text") ?: return@mapNotNull null
                        CardBlockDto.Row(ro.str("label").orEmpty(), text, parseChip(ro["chip"] as? JsonObject))
                    }
                    .orEmpty()
                if (rows.isEmpty()) null else CardBlockDto.Rows(rows)
            }
            "status" -> CardBlockDto.Status(
                obj.str("caption").orEmpty(), obj.str("title").orEmpty(), obj.str("sub"),
            )
            "focus" -> CardBlockDto.Focus(
                obj.str("caption").orEmpty(), obj.str("title").orEmpty(), obj.str("sub"),
            )
            "note" -> obj.str("text")?.let(CardBlockDto::Note)
            "metrics" -> {
                val items = (obj["items"] as? JsonArray)
                    ?.mapNotNull { it as? JsonObject }
                    ?.map { CardBlockDto.MetricItem(it.str("label").orEmpty(), it.str("value").orEmpty(), it.str("trend")) }
                    .orEmpty()
                if (items.isEmpty()) null else CardBlockDto.Metrics(items)
            }
            "progress" -> {
                val target = obj.num("target") ?: return null
                val value = obj.num("value") ?: return null
                if (target <= 0.0 || !target.isFinite() || !value.isFinite()) null
                else CardBlockDto.Progress(obj.str("caption").orEmpty(), value.coerceAtLeast(0.0), target, obj.str("unit").orEmpty(), obj.str("text"))
            }
            "trend" -> {
                val pts = (obj["points"] as? JsonArray)?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.doubleOrNull?.takeIf { d -> d.isFinite() } }.orEmpty().takeLast(30)
                if (pts.size < 2) null
                else CardBlockDto.Trend(
                    obj.str("caption").orEmpty(), pts,
                    (obj["labels"] as? JsonArray)?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }.orEmpty().takeLast(30),
                    obj.str("unit").orEmpty(), obj.str("highlight"), obj.str("style") ?: "line",
                )
            }
            "countdown" -> {
                val title = obj.str("title") ?: return null
                val days = obj.num("days")?.toInt() ?: return null
                CardBlockDto.Countdown(title, days, obj.str("at"), obj.str("sub"))
            }
            "checklist" -> {
                val items = (obj["items"] as? JsonArray)?.mapNotNull { it as? JsonObject }?.mapNotNull { o ->
                    o.str("text")?.takeIf { it.isNotBlank() }?.let { CardBlockDto.CheckItem(it, (o["done"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull == "true") }
                }.orEmpty()
                if (items.isEmpty()) null else CardBlockDto.Checklist(items.take(8))
            }
            "timeline" -> {
                val items = (obj["items"] as? JsonArray)?.mapNotNull { it as? JsonObject }?.mapNotNull { o ->
                    val title = o.str("title") ?: return@mapNotNull null
                    CardBlockDto.TimelineItem(o.str("time").orEmpty(), title, o.str("state") ?: "next", o.str("sub"))
                }.orEmpty()
                if (items.isEmpty()) null else CardBlockDto.Timeline(items.take(8))
            }
            "memory" -> {
                val text = obj.str("text")?.takeIf { it.isNotBlank() } ?: return null
                CardBlockDto.Memory(obj.str("date").orEmpty(), text, obj.str("source"))
            }
            "thumb" -> obj.str("uri")?.takeIf { it.startsWith("content://") || it.startsWith("file://") }?.let { CardBlockDto.Thumb(it, obj.str("caption")) }
            "compare" -> {
                val l = obj["left"] as? JsonObject ?: return null
                val r = obj["right"] as? JsonObject ?: return null
                val lv = l.str("value") ?: return null
                val rv = r.str("value") ?: return null
                CardBlockDto.Compare(obj.str("caption").orEmpty(), l.str("label").orEmpty(), lv, r.str("label").orEmpty(), rv, obj.str("delta"), obj.str("direction"))
            }
            else -> null // 未知块类型：跳过，不崩
        }
    }

    private fun JsonObject.num(key: String): Double? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }

    private fun parseAction(obj: JsonObject?): CardActionDto? {
        if (obj == null) return null
        val label = obj.str("label") ?: return null
        val doIt = parseDo(obj["do"] as? JsonObject) ?: return null
        return CardActionDto(label, obj.str("style") ?: "primary", doIt)
    }

    private fun parseDo(obj: JsonObject?): CardActionDoDto? {
        if (obj == null) return null
        return when (obj.str("kind")) {
            "tool" -> CardActionDoDto.Tool(obj.str("name").orEmpty())
            "batch" -> CardActionDoDto.Batch(
                (obj["items"] as? JsonArray)?.size ?: 0,
            )
            "deep" -> obj.str("goal")?.let(CardActionDoDto::Deep)
            "ask" -> obj.str("prompt")?.let(CardActionDoDto::Ask)
            "dismiss" -> CardActionDoDto.Dismiss(obj.str("mute") ?: "topic")
            "open" -> CardActionDoDto.Open(obj.str("target").orEmpty(), obj.str("id"))
            else -> null // 未知动作 kind：跳过，按钮不画
        }
    }

    private fun parseEvidence(obj: JsonObject?): CardEvidenceDto? {
        val label = obj?.str("label") ?: return null
        val ref = obj["ref"] as? JsonObject
        return CardEvidenceDto(label, obj.str("at"), ref?.str("kind"), ref?.str("url"))
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
}
