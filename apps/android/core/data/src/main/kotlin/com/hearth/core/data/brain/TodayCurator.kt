package com.hearth.core.data.brain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Today 卡片的「编辑」（V3 3.9 + 3.10）：每天早上一次，让大脑
 * ① 在白名单里改写每张卡的标题和一句话（数字、日期一个都不许改）；
 * ② 决定今天先看哪几张、什么顺序。
 * 结果缓存在本机（[CACHE_ID]）；打开页面时 [CardFactory] 读缓存，不现场调模型。
 *
 * 模型之外的硬规则（[apply]，不管模型怎么说都成立）：
 * - 已逾期或 24 小时内要办的（priority ≥ 0.9）必须入选并排最前；
 * - 同一类最多 2 张；总数不超过上限；
 * - 改写过的措辞只在「卡的规则原文没变」时才用（当天数据变了就退回规则版，免得数字对不上）。
 * 模型失败、超时、校验不过，一律用规则排序和规则原文，页面照常。
 */
@Singleton
class TodayCurator @Inject constructor(
    private val records: LocalRecords,
    private val cards: CardFactory,
    private val brain: BrainClient,
    private val prompts: SkillStore,
) {
    /** 生成今天的编辑结果并缓存。返回一句人话（任务日志用）。 */
    suspend fun curate(zone: ZoneId = ZoneId.systemDefault()): String {
        val cands = cards.candidates(zone)
        val day = LocalDate.now(zone).toString()
        if (cands.isEmpty()) {
            save(day, emptyList(), emptyMap(), "rule")
            return "今日卡片：今天没有值得看的卡"
        }
        val polish = LinkedHashMap<String, JsonObject>()
        var order: List<String> = emptyList()
        var mode = "rule"
        if (brain.available() && brain.backgroundOk()) {
            for (c in cands) {
                val id = c.str("id") ?: continue
                if (!WRITABLE.contains(c.str("topic"))) continue // 那年今日（日记原文）、洞察不发给大脑改写
                val input = writerInput(c)
                val out = runCatching {
                    brain.completeJson(prompts.prompt("card_write"), input.toString(), maxTokens = 220, background = true)
                }.getOrNull() ?: continue
                checkRewrite(input, out)?.let { (h, d) ->
                    polish[id] = buildJsonObject { put("src", c.str("headline").orEmpty()); put("headline", h); d?.let { put("detail", it) } }
                }
            }
            order = runCatching {
                val j = brain.completeJson(prompts.prompt("card_curate"), curateInput(cands, feedbackSummary()).toString(), maxTokens = 260, background = true)
                (j?.get("order") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            }.getOrDefault(emptyList())
            mode = if (polish.isNotEmpty() || order.isNotEmpty()) "brain" else "rule"
        }
        save(day, order, polish, mode, cands.mapNotNull { it.str("id") })
        return "今日卡片：${cands.size} 张候选，改写 ${polish.size} 张，${if (order.isEmpty()) "按规则排序" else "大脑排序"}"
    }

    private suspend fun save(day: String, order: List<String>, polish: Map<String, JsonObject>, mode: String, seen: List<String> = emptyList()) {
        records.upsert(Rec(CACHE_ID, "setting", "active", "今日卡片编辑 $day", source = "agent", data = buildJsonObject {
            put("day", day); put("mode", mode)
            putJsonArray("seen") { seen.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("order") { order.forEach { add(JsonPrimitive(it)) } }
            putJsonObject("polish") { polish.forEach { (k, v) -> put(k, v) } }
        }))
    }

    /** 最近 30 条反馈按类数「有用 / 没用」，交给大脑参考（它只能调顺序，不能让被屏蔽的类回来）。 */
    private suspend fun feedbackSummary(): Map<String, Pair<Int, Int>> =
        records.list("feedback", null, 30).groupBy { it.s("category").orEmpty() }
            .mapValues { (_, v) -> v.count { it.s("verdict") == "useful" || it.s("verdict") == "acted" } to v.count { it.s("verdict") == "useless" } }

    companion object {
        const val CACHE_ID = "today-cards"

        /** Today 每天最多几张卡（D4）：同时最多 5 张，今天收起的也算在里面。 */
        const val DAILY_MAX = 5
        fun dailyBudget(dismissedToday: Int): Int = (DAILY_MAX - dismissedToday).coerceIn(0, DAILY_MAX)

        /**
         * 要不要再编辑一次：今天还没编辑过；或者出现了上次没见过的卡（新记了档案、来了快递）且距上次超过 30 分钟。
         * 打开页面时判断，满足就在后台补一次，这次页面先用规则版。
         */
        fun needsCurate(cache: Rec?, day: String, currentIds: List<String>, nowMillis: Long): Boolean {
            if (cache == null || cache.s("day") != day) return true
            val seen = cache.arr("seen").mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
            return currentIds.any { it !in seen } && nowMillis - cache.updatedAt > 30 * 60_000L
        }
        /** 允许大脑改写措辞的卡（数据是汇总数字或事务标题；日记原文、洞察不发）。 */
        val WRITABLE = setOf("matters", "parcel", "doc-countdown", "spend-trend", "goal-progress", "week-review")
        private val BANNED = Regex("建议您|您|亲|哦|呢～|根据|以下是|要不要我|需要的话|温馨提示|！！|[A-Za-z]{4,}")
        private val NUM = Regex("\\d+(?:\\.\\d+)?")

        /** 交给改写模型的输入：卡的类型、规则标题与说明、块里的数字文字（作为「允许出现的数字」）。 */
        fun writerInput(card: JsonObject): JsonObject = buildJsonObject {
            put("type", card.str("topic").orEmpty())
            put("headline", card.str("headline").orEmpty())
            card.str("detail")?.let { put("detail", it) }
            put("facts", blockFacts(card))
        }

        /** 块里给人看的文字拍平成一段（数字、日期、名称都在里面），也是校验时「允许的数字」来源。 */
        fun blockFacts(card: JsonObject): String = buildString {
            (card["blocks"] as? JsonArray)?.forEach { b ->
                val o = b as? JsonObject ?: return@forEach
                fun add(v: String?) { if (!v.isNullOrBlank()) append(v).append("；") }
                add(o.str("caption")); add(o.str("title")); add(o.str("sub")); add(o.str("text")); add(o.str("highlight")); add(o.str("delta"))
                o.num("days")?.let { add("${it.toInt()} 天") }
                if (o.str("type") == "progress") add("${o.num("value")?.toInt()}/${o.num("target")?.toInt()}")
                (o["left"] as? JsonObject)?.let { add("${it.str("label")} ${it.str("value")}") }
                (o["right"] as? JsonObject)?.let { add("${it.str("label")} ${it.str("value")}") }
                (o["rows"] as? JsonArray)?.forEach { r -> (r as? JsonObject)?.let { add("${it.str("label")} ${it.str("text")} ${(it["chip"] as? JsonObject)?.str("text").orEmpty()}") } }
                (o["items"] as? JsonArray)?.forEach { r -> (r as? JsonObject)?.let { add("${it.str("time").orEmpty()} ${it.str("title") ?: it.str("text").orEmpty()}") } }
            }
        }.take(600)

        /**
         * 改写结果的校验（3.9）：不过就返回 null，退回规则原文。
         * - headline 必填、≤ 40 字；detail ≤ 120 字；
         * - 输出里出现的每个数字都必须在输入里出现过（不许编数字、不许改日期）；
         * - 不许客套、不许夹英文、不许反问。
         */
        fun checkRewrite(input: JsonObject, out: JsonObject?): Pair<String, String?>? {
            val h = out?.str("headline")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val d = out.str("detail")?.trim()?.takeIf { it.isNotEmpty() }
            if (h.length > 40 || (d?.length ?: 0) > 120) return null
            val allowed = NUM.findAll(input.toString()).map { norm(it.value) }.toSet()
            val used = NUM.findAll(h + " " + d.orEmpty()).map { norm(it.value) }
            if (used.any { it !in allowed }) return null
            if (BANNED.containsMatchIn(h) || (d != null && BANNED.containsMatchIn(d))) return null
            if (h.endsWith("？") || h.endsWith("?")) return null
            return h to d
        }

        private fun norm(n: String): String = n.toDoubleOrNull()?.let { if (it == Math.floor(it)) it.toLong().toString() else it.toString() } ?: n

        fun curateInput(cands: List<JsonObject>, feedback: Map<String, Pair<Int, Int>>): JsonObject = buildJsonObject {
            putJsonArray("cards") {
                cands.forEach { c ->
                    add(buildJsonObject {
                        put("id", c.str("id").orEmpty()); put("type", c.str("topic").orEmpty()); put("headline", c.str("headline").orEmpty())
                        put("priority", c.num("priority") ?: 0.5)
                    })
                }
            }
            putJsonObject("feedback") { feedback.forEach { (k, v) -> if (k.isNotBlank()) putJsonObject(k) { put("useful", v.first); put("useless", v.second) } } }
        }

        /**
         * 套用缓存（纯函数，可单测）：改写只在规则原文没变时用；顺序 = 必选的急事 → 大脑的顺序 → 其余按 priority；
         * 同类最多 2 张，总数 ≤ limit。
         */
        fun apply(cands: List<JsonObject>, cache: JsonObject?, limit: Int): List<JsonObject> {
            val polish = cache?.get("polish") as? JsonObject
            val order = (cache?.get("order") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            val withText = cands.map { c ->
                val p = polish?.get(c.str("id").orEmpty()) as? JsonObject
                if (p == null || p.str("src") != c.str("headline")) c
                else JsonObject(c + buildMap {
                    put("headline", JsonPrimitive(p.str("headline").orEmpty()))
                    p.str("detail")?.let { put("detail", JsonPrimitive(it)) }
                })
            }
            val byPriority = withText.sortedByDescending { it.num("priority") ?: 0.5 }
            val must = byPriority.filter { (it.num("priority") ?: 0.0) >= 0.9 }
            val ranked = (must + order.mapNotNull { id -> withText.firstOrNull { it.str("id") == id } } + byPriority).distinctBy { it.str("id") }
            val perType = HashMap<String, Int>()
            val out = ArrayList<JsonObject>()
            for (c in ranked) {
                val t = c.str("topic").orEmpty()
                if ((perType[t] ?: 0) >= 2) continue
                perType[t] = (perType[t] ?: 0) + 1
                out += c
                if (out.size >= limit) break
            }
            return out
        }

        private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
        private fun JsonObject.num(k: String): Double? = (this[k] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.intOrNull?.toDouble() }
    }
}
