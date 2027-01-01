package com.hearth.core.data.brain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 目标 → 计划 → 里程碑，以及重大决定的决策备忘（ODA M5）。
 * 拆解先问大脑（要求输出 JSON）；大脑不可用或输出不合格，用模板兜底——保证"交代一个目标"永远有结果。
 */
@Singleton
class Planner @Inject constructor(
    private val records: LocalRecords,
    private val brain: BrainClient,
    private val matters: Matters,
) {
    private val zone: ZoneId get() = ZoneId.systemDefault()

    // ---------------- 目标 ----------------
    suspend fun createGoal(title: String, why: String?, tier: String = "watch", domain: String = "", targetMillis: Long? = null): Rec {
        val t = if (tier in setOf("focus", "watch", "dormant")) tier else "watch"
        val rec = Rec(
            UUID.randomUUID().toString(), "goal", "active", title.take(80), why.orEmpty(), targetMillis, null, "owner",
            data = JsonObject(mapOf("tier" to JsonPrimitive(t), "domain" to JsonPrimitive(domain))),
        )
        records.upsert(rec)
        return rec
    }

    suspend fun setTier(id: String, tier: String): Rec? {
        if (tier == "focus" && records.list("goal", "active", 50).count { it.s("tier") == "focus" && it.id != id } >= MAX_FOCUS) return null
        return records.update(id) { it.withData("tier" to JsonPrimitive(tier)) }
    }

    // ---------------- 计划 ----------------
    data class Milestone(val title: String, val dueMillis: Long?, val done: Boolean = false)

    suspend fun createPlan(goalId: String?, title: String, targetMillis: Long?, why: String? = null, background: Boolean = false): Rec {
        val goal = goalId?.let { records.get(it) }
        val miles = decompose(title, goal?.body ?: why.orEmpty(), targetMillis, background)
        val plan = Rec(
            UUID.randomUUID().toString(), "plan", "active", title.take(80), why ?: goal?.body.orEmpty(), nextDue(miles), null, "agent",
            data = JsonObject(
                mapOf(
                    "goalId" to jstr(goalId),
                    "milestones" to milestonesJson(miles),
                    "progress" to JsonArray(emptyList()),
                ),
            ),
        )
        records.upsert(plan)
        // 第一个里程碑变成一件有截止的事，进入每天的催办
        miles.firstOrNull()?.let { m -> matters.add("计划：${m.title}", m.dueMillis, "plan", "来自计划「${title.take(30)}」", "agent", plan.id, goalId) }
        return plan
    }

    /** 大脑拆解 → 校验 → 模板兜底。 */
    suspend fun decompose(title: String, why: String, targetMillis: Long?, background: Boolean = false): List<Milestone> {
        val today = LocalDate.now(zone)
        val end = targetMillis?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() } ?: today.plusDays(28)
        val span = java.time.temporal.ChronoUnit.DAYS.between(today, end).coerceAtLeast(3)
        val fromModel = runCatching {
            if (!brain.available()) null
            else brain.completeJson(
                "你是家庭管家。把目标拆成 3 到 5 个可执行的里程碑，每个一句话（动词开头，能验收），按时间顺序。" +
                    "输出格式：{\"milestones\":[{\"title\":\"...\",\"offsetDays\":数字}]}，offsetDays 是从今天起第几天完成，不得超过 $span。",
                "目标：$title\n原因：${why.ifBlank { "无" }}\n总期限：$span 天",
                maxTokens = 400, background = background,
            )
        }.getOrNull()
        val parsed = (fromModel?.get("milestones") as? JsonArray)?.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val t = (o["title"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.length in 2..60 } ?: return@mapNotNull null
            val off = (o["offsetDays"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.toLong()?.coerceIn(1, span) ?: return@mapNotNull null
            t to off
        }?.take(5)
        val pairs = if (parsed != null && parsed.size >= 2) parsed.sortedBy { it.second } else template(title, span)
        return pairs.map { (t, off) -> Milestone(t, today.plusDays(off).atTime(18, 0).atZone(zone).toInstant().toEpochMilli()) }
    }

    private fun template(title: String, span: Long): List<Pair<String, Long>> = listOf(
        "明确「$title」要做到什么程度，写下验收标准" to maxOf(1L, span / 8),
        "完成第一步：列出所需的人、物、钱，开始动手" to maxOf(2L, span / 3),
        "完成一半，检查进度，调整做法" to maxOf(3L, span * 2 / 3),
        "收尾并确认达成" to span,
    )

    suspend fun completeMilestone(planId: String, index: Int, done: Boolean = true, note: String? = null): Rec? {
        val updated = records.update(planId) { p ->
            val ms = parseMilestones(p).mapIndexed { i, m -> if (i == index) m.copy(done = done) else m }
            val prog = p.arr("progress") + buildJsonObject {
                put("at", Instant.now().toString()); put("note", note ?: (if (done) "完成：" else "重开：") + (ms.getOrNull(index)?.title ?: ""))
            }
            p.copy(
                status = if (ms.all { it.done }) "done" else "active", dueMillis = nextDue(ms),
            ).withData("milestones" to milestonesJson(ms), "progress" to JsonArray(prog.toList()))
        }
        return updated
    }

    fun parseMilestones(p: Rec): List<Milestone> = p.arr("milestones").mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        Milestone(
            (o["title"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null,
            (o["due"] as? JsonPrimitive)?.contentOrNull?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() },
            (o["done"] as? JsonPrimitive)?.contentOrNull == "true",
        )
    }

    private fun milestonesJson(ms: List<Milestone>): JsonArray = JsonArray(
        ms.map { m ->
            buildJsonObject {
                put("title", m.title)
                put("due", m.dueMillis?.let { Instant.ofEpochMilli(it).toString() }?.let(::JsonPrimitive) ?: JsonNull)
                put("done", m.done)
            }
        },
    )

    private fun nextDue(ms: List<Milestone>): Long? = ms.firstOrNull { !it.done }?.dueMillis

    // ---------------- 决策备忘 ----------------
    /**
     * 重大决定（买房、择校、大额开支）：给出目标、约束、2~3 个选项（利弊）、推荐和理由、假设与风险。
     * facts 是已查到的资料，备忘里的"事实"只能来自它（带来源），其余写成"假设"。
     */
    suspend fun decisionMemo(question: String, facts: List<Pair<String, String>>, traits: List<String>, background: Boolean = false): Rec {
        val ctx = buildString {
            append("决定：").append(question)
            if (facts.isNotEmpty()) append("\n已知资料：\n").append(facts.joinToString("\n") { "- ${it.first}（${it.second}）" })
            if (traits.isNotEmpty()) append("\n主人的偏好：").append(traits.joinToString("；"))
        }
        val raw = runCatching {
            if (!brain.available()) null
            else brain.completeJson(
                "你是家庭管家，帮主人做重大决定。只依据给出的资料，不要编数字；资料里没有的写进 assumptions（假设）。" +
                    "输出 JSON：{\"goal\":\"\",\"constraints\":[],\"options\":[{\"id\":\"A\",\"title\":\"\",\"pros\":[],\"cons\":[],\"cost\":\"\",\"time\":\"\",\"risk\":\"\"}]," +
                    "\"recommend\":\"选项id\",\"why\":\"\",\"assumptions\":[],\"risks\":[],\"next\":[\"第一步\"]}。options 2 到 3 个。",
                ctx, maxTokens = 700, background = background, privateData = facts.isNotEmpty(),
            )
        }.getOrNull()
        val memo = normalizeMemo(raw, question, facts, traits)
        val rec = Rec(UUID.randomUUID().toString(), "decision", "open", question.take(80), source = "agent", data = memo)
        records.upsert(rec)
        return rec
    }

    private fun normalizeMemo(raw: JsonObject?, question: String, facts: List<Pair<String, String>>, traits: List<String>): JsonObject {
        val options = (raw?.get("options") as? JsonArray)?.mapNotNull { it as? JsonObject }?.filter { it["title"] != null }?.take(3).orEmpty()
        val ok = options.size >= 2
        val opts: List<JsonElement> = if (ok) options.mapIndexed { i, o -> JsonObject(o + ("id" to JsonPrimitive(('A' + i).toString()))) } else listOf(
            buildJsonObject { put("id", "A"); put("title", "现在就做"); put("pros", jarr("省心，不拖")); put("cons", jarr("信息可能还不够")) },
            buildJsonObject { put("id", "B"); put("title", "再收集信息后决定"); put("pros", jarr("更稳妥")); put("cons", jarr("时间成本")) },
        )
        val recommend = (raw?.get("recommend") as? JsonPrimitive)?.contentOrNull?.takeIf { r -> opts.any { (it as JsonObject)["id"]?.jsonPrimitiveContent() == r } } ?: "B"
        return JsonObject(
            mapOf(
                "goal" to JsonPrimitive((raw?.get("goal") as? JsonPrimitive)?.contentOrNull ?: question),
                "constraints" to (raw?.get("constraints") as? JsonArray ?: JsonArray(emptyList())),
                "options" to JsonArray(opts),
                "recommend" to JsonPrimitive(recommend),
                "why" to JsonPrimitive((raw?.get("why") as? JsonPrimitive)?.contentOrNull ?: if (ok) "" else "资料不足，先补信息再定。"),
                "usedTraits" to JsonArray(traits.map(::JsonPrimitive)),
                "facts" to JsonArray(facts.map { buildJsonObject { put("text", it.first); put("source", it.second) } }),
                "assumptions" to (raw?.get("assumptions") as? JsonArray ?: JsonArray(emptyList())),
                "risks" to (raw?.get("risks") as? JsonArray ?: JsonArray(emptyList())),
                "next" to (raw?.get("next") as? JsonArray ?: JsonArray(listOf(JsonPrimitive("先补齐关键信息")))),
            ),
        )
    }

    private fun jarr(vararg s: String) = JsonArray(s.map(::JsonPrimitive))
    private fun JsonElement.jsonPrimitiveContent(): String? = (this as? JsonPrimitive)?.contentOrNull

    /** 主人选定：记下选择，并把推荐的第一步变成一件有截止的事。 */
    suspend fun choose(id: String, optionId: String, note: String?): Rec? {
        val d = records.get(id) ?: return null
        val memo = d.data
        val next = (memo["next"] as? JsonArray)?.firstOrNull()?.jsonPrimitiveContent()
        val matter = next?.let { matters.add("决定后第一步：$it", System.currentTimeMillis() + 3 * 86_400_000L, "decision", d.title, "agent", d.id) }
        return records.update(id) {
            it.copy(status = "chosen").withData(
                "chosenOption" to JsonPrimitive(optionId), "chosenNote" to jstr(note),
                "chosenAt" to JsonPrimitive(Instant.now().toString()), "matterId" to jstr(matter?.id),
            )
        }
    }

    companion object {
        const val MAX_FOCUS = 5
    }
}
