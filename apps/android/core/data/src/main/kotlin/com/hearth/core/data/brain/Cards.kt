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
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** 一个建议按钮。kind = tool（调工具）/ ask（带着这句话去问管家）/ open（跳到页面）。 */
data class InsightBtn(
    val label: String,
    val kind: String = "tool",
    val tool: String? = null,
    val args: JsonObject = JsonObject(emptyMap()),
    val prompt: String? = null,
    val target: String? = null,
    val targetId: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("label", label); put("kind", kind)
        tool?.let { put("tool", it) }
        put("args", args)
        prompt?.let { put("prompt", it) }
        target?.let { put("target", it) }
        targetId?.let { put("targetId", it) }
    }

    companion object {
        fun from(o: JsonObject) = InsightBtn(
            (o["label"] as? JsonPrimitive)?.contentOrNull.orEmpty(), (o["kind"] as? JsonPrimitive)?.contentOrNull ?: "tool",
            (o["tool"] as? JsonPrimitive)?.contentOrNull, o["args"] as? JsonObject ?: JsonObject(emptyMap()),
            (o["prompt"] as? JsonPrimitive)?.contentOrNull, (o["target"] as? JsonPrimitive)?.contentOrNull, (o["targetId"] as? JsonPrimitive)?.contentOrNull,
        )
    }
}

/**
 * 洞察与建议（insight）：管家主动发现的、值得你看一眼的事。
 * 每条都有出处（evidence）、有归类（category，用于"有用 / 没用"学习）、有按钮（actions）。
 * 同一类同一天只出一条（dedupe）。
 */
@Singleton
class Insights @Inject constructor(private val records: LocalRecords, private val gate: ValueGate) {
    suspend fun add(
        detector: String,
        category: String,
        title: String,
        body: String,
        evidence: List<Pair<String, String?>>,
        actions: List<InsightBtn>,
        impact: Double = 0.5,
        urgency: Double = 0.5,
        confidence: Double = 0.7,
        dayKey: String = java.time.LocalDate.now().toString(),
        dedupeExtra: String = "",
    ): Rec? {
        if (evidence.isEmpty()) return null // 没有出处的不出
        if (gate.muted(category)) return null
        val rec = Rec(
            UUID.randomUUID().toString(), "insight", "open", ValueRules.headline(title, 40), body.take(300), source = "agent",
            sourceRef = evidence.first().first, dedupe = "$detector:$dayKey:$dedupeExtra",
            data = JsonObject(
                mapOf(
                    "detector" to JsonPrimitive(detector), "category" to JsonPrimitive(category),
                    "impact" to JsonPrimitive(impact), "urgency" to JsonPrimitive(urgency), "confidence" to JsonPrimitive(confidence),
                    "evidence" to JsonArray(evidence.map { buildJsonObject { put("ref", it.first); it.second?.let { t -> put("text", t) } } }),
                    "actions" to JsonArray(actions.map { it.toJson() }),
                ),
            ),
        )
        if (!records.put(rec)) return null
        // 同一件事（同一个发现类型 + 同一个对象）只留最新一条：以前按天去重，计划卡住了 11 天就攒下好几条，
        // Today 上同时出现「超期 11 天」「超期 9 天」（真机 20261031）
        if (dedupeExtra.isNotBlank()) {
            records.list("insight", "open", 200).filter { it.id != rec.id && it.s("detector") == detector && it.dedupe?.endsWith(":$dedupeExtra") == true }
                .forEach { old -> records.update(old.id) { it.copy(status = "expired") } }
        }
        return rec
    }

    fun score(r: Rec): Double =
        ((r.data["impact"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 0.5) * 0.4 +
            ((r.data["urgency"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 0.5) * 0.4 +
            ((r.data["confidence"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 0.5) * 0.2

    fun actionsOf(r: Rec): List<InsightBtn> = r.arr("actions").mapNotNull { (it as? JsonObject)?.let(InsightBtn::from) }

    suspend fun open(limit: Int = 20): List<Rec> = records.list("insight", "open", 60).sortedByDescending(::score).take(limit)
}

/**
 * 今日卡片：把本机数据渲染成 App 现成的卡片格式（CardParser），所以"今天"页不用改。
 *
 * V3 3.8：除了「快到期的事」和「洞察」，再加快递、证件倒计时、花销趋势、计划进度、周复盘、那年今日
 * （规则见 [TodayCards]，数字全由代码算）。V3 3.10：[TodayCurator] 每天早上让大脑挑顺序、改措辞，
 * 结果缓存在本机；这里每次打开页面都按最新数据重算规则卡，再套上缓存的顺序和措辞——
 * 当天办完了事、记了账，卡片马上跟着变，不用等明天，打开页面也不现场等模型。
 */
@Singleton
class CardFactory @Inject constructor(
    private val records: LocalRecords,
    private val insights: Insights,
    private val matters: Matters,
    private val gate: ValueGate,
    private val planner: Planner,
    private val knowledge: com.hearth.core.data.knowledge.LocalKnowledge,
    private val tools: javax.inject.Provider<ToolRegistry>,
) {
    private val hm = DateTimeFormatter.ofPattern("M月d日 HH:mm")

    /**
     * 今天页的卡片：候选 → 去掉今天收起过的、被屏蔽的类 → 套缓存的顺序与措辞 → 最多 [limit] 张。
     * 每天的注意力预算是 [TodayCurator.DAILY_MAX] 张：今天收起的也占预算，不回填（收一张冒一张等于没收）。
     */
    suspend fun today(zone: ZoneId = ZoneId.systemDefault(), limit: Int = TodayCurator.DAILY_MAX): List<JsonObject> {
        val now = System.currentTimeMillis()
        val day = java.time.LocalDate.now(zone)
        val cands = candidates(zone, now)
        val cache = records.get(TodayCurator.CACHE_ID)?.takeIf { it.s("day") == day.toString() }
        val dismissedToday = records.list(DISMISS_KIND, null, 100, sinceCreated = day.atStartOfDay(zone).toInstant().toEpochMilli()).size
        return TodayCurator.apply(cands, cache?.data, minOf(limit, TodayCurator.dailyBudget(dismissedToday)))
    }

    /** 上个月的回顾数据（本机现算）；数字没变时带上后台写好的那一句。 */
    suspend fun lastMonthReview(zone: ZoneId, now: Long = System.currentTimeMillis()): MonthlyReviewData {
        val ym = MonthlyReview.lastMonth(now, zone)
        val (from, to) = MonthlyReview.window(ym, zone)
        val prevFrom = MonthlyReview.window(ym.minusMonths(1), zone).first
        val stats = MonthlyReview.compute(
            ym.toString(), from, to, prevFrom, tools.get().txnRows(), records.list("matter", "done", 500), knowledge.reminders().map { it.createdAt },
        )
        val rec = records.get("review-month-${ym}")
        val sentence = rec?.takeIf { it.s("statsKey") == stats.key() }?.s("sentence")?.let { MonthlyReview.checkSentence(it, stats) }
        return MonthlyReviewData(stats, sentence, if (sentence != null) rec?.s("sentenceOrigin") ?: "brain" else "rule")
    }

    /** 全部候选（未排序、未截断）。卡片按钮点下去时也从这里找回那张卡。 */
    suspend fun candidates(zone: ZoneId = ZoneId.systemDefault(), now: Long = System.currentTimeMillis()): List<JsonObject> {
        val day = java.time.LocalDate.now(zone)
        val out = ArrayList<JsonObject>()
        val open = matters.open(80)
        // 1. 快到期 / 已逾期的事（3 天内，快递另起一张）合成一张卡
        val soon = open.filter { m -> m.dueMillis != null && m.dueMillis!! < now + 3 * 86_400_000L && !ValueRules.expired(m.dueMillis, now) && m.s("mkind") != "parcel" && m.s("mkind") != "diary" }.take(5)
        if (soon.isNotEmpty()) out += matterCard(soon, now, zone)
        // 2. 规则卡（各自数据不够就不出）
        runCatching { TodayCards.parcels(open, now, zone) }.getOrNull()?.let(out::add)
        runCatching { TodayCards.docCountdown(records.list("fact", "active", 300), now, zone) }.getOrNull()?.let(out::add)
        runCatching { TodayCards.spendTrend(tools.get().txnRows(), now, zone) }.getOrNull()?.let(out::add)
        runCatching { TodayCards.goalProgress(records.list("plan", "active", 20), planner::parseMilestones, now, zone) }.getOrNull()?.let(out::add)
        runCatching {
            val done = records.list("matter", "done", 500).filter { it.s("mkind") != "diary" }
            val wk = 7 * 86_400_000L
            val review = records.list("review", null, 10, order = "created_at DESC").firstOrNull { it.s("rkind") == "weekly" }
            TodayCards.weekReview(review, done.count { it.updatedAt >= now - wk }, done.count { it.updatedAt in (now - 2 * wk) until (now - wk) }, now, zone)
        }.getOrNull()?.let(out::add)
        runCatching { TodayCards.monthReview(lastMonthReview(zone, now), now, zone) }.getOrNull()?.let(out::add)
        runCatching { TodayCards.memoryLane(knowledge.bySource("journal"), now, zone) }.getOrNull()?.let(out::add)
        // 3. 洞察
        for (r in insights.open(6)) out += insightCard(r)
        // 今天收起过的、同类连续说没用被屏蔽的，不再出现
        val dismissed = records.list(DISMISS_KIND, null, 100, sinceCreated = day.atStartOfDay(zone).toInstant().toEpochMilli()).map { it.title }.toSet() +
            // 月度回顾按期收起：这个月里收起过，这一期就不再出现
            records.list(DISMISS_KIND, null, 100, sinceCreated = day.withDayOfMonth(1).atStartOfDay(zone).toInstant().toEpochMilli()).map { it.title }.filter { it.startsWith("month-review-") }
        return out.filter { c ->
            val id = (c["id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val topic = (c["topic"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            id !in dismissed && !gate.muted(topic)
        }
    }

    suspend fun find(id: String, zone: ZoneId = ZoneId.systemDefault()): JsonObject? =
        candidates(zone).firstOrNull { (it["id"] as? JsonPrimitive)?.contentOrNull == id }

    /** 收起一张规则卡：今天不再出现，并给这一类记一次"没用"（连续 3 次就自动屏蔽这一类）。 */
    suspend fun dismiss(id: String) {
        val topic = TodayCards.typeOf(id).let { if (id == "matters-today") "matters" else it }
        records.put(Rec(UUID.randomUUID().toString(), DISMISS_KIND, "done", id, source = "owner", dedupe = "dismiss:$id:${java.time.LocalDate.now()}"))
        gate.recordFeedback(topic, "useless", id)
    }

    private fun matterCard(list: List<Rec>, now: Long, zone: ZoneId): JsonObject {
        val overdue = list.count { it.dueMillis!! < now }
        return buildJsonObject {
            put("id", "matters-today"); put("topic", "matters"); putTag("今天", "待办", "clock")
            put("tone", if (overdue > 0) "red" else "amber")
            put("headline", if (overdue > 0) "${list.size} 件事要处理，其中 $overdue 件已逾期" else "${list.size} 件事快到期了")
            putJsonArray("blocks") {
                add(buildJsonObject {
                    put("type", "rows")
                    putJsonArray("rows") {
                        list.forEach { m ->
                            val due = m.dueMillis!!
                            add(buildJsonObject {
                                put("label", mkindLabel(m.s("mkind")))
                                put("text", m.title)
                                putJsonObject("chip") {
                                    put("text", Instant.ofEpochMilli(due).atZone(zone).format(hm))
                                    put("urgency", if (due < now) "overdue" else if (due < now + 86_400_000L) "soon" else "normal")
                                }
                            })
                        }
                    }
                })
            }
            putJsonArray("actions") { add(act("去办理", "primary", buildJsonObject { put("kind", "open"); put("target", "matter") })) }
            putJsonArray("evidence") { add(buildJsonObject { put("label", "待办 · ${list.size} 件") }) }; put("priority", 0.95); put("status", "active"); put("createdAt", Instant.ofEpochMilli(now).toString())
        }
    }

    fun insightCard(r: Rec): JsonObject = buildJsonObject {
        val urgent = ((r.data["urgency"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 0.0) > 0.75
        put("id", r.id); put("topic", r.s("category") ?: "insight"); putTag("发现", categoryLabel(r.s("category")), "spark")
        put("tone", if (urgent) "amber" else "blue")
        put("headline", r.title)
        if (r.body.isNotBlank()) put("detail", r.body)
        put("blocks", JsonArray(emptyList()))
        putJsonArray("actions") {
            insights.actionsOf(r).take(3).forEachIndexed { i, a ->
                add(act(a.label, if (i == 0) "primary" else "secondary", doOf(a)))
            }
            add(act("没用", "ghost", buildJsonObject { put("kind", "dismiss"); put("mute", "topic") }))
        }
        putJsonArray("evidence") {
            r.arr("evidence").forEach { e ->
                val o = e as? JsonObject ?: return@forEach
                add(buildJsonObject { put("label", (o["text"] as? JsonPrimitive)?.contentOrNull ?: (o["ref"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(40)) })
            }
        }
        put("priority", insights.score(r)); put("status", "active"); put("createdAt", Instant.ofEpochMilli(r.createdAt).toString())
    }

    private fun doOf(a: InsightBtn): JsonObject = buildJsonObject {
        when (a.kind) {
            "ask" -> { put("kind", "ask"); put("prompt", a.prompt.orEmpty()) }
            "open" -> { put("kind", "open"); put("target", a.target ?: "matter"); a.targetId?.let { put("id", it) } }
            else -> { put("kind", "tool"); put("name", a.tool.orEmpty()) }
        }
    }

    private fun act(label: String, style: String, d: JsonObject) = buildJsonObject { put("label", label); put("style", style); put("do", d) }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putTag(period: String, label: String, icon: String) {
        put("tag", buildJsonObject { put("period", period); put("label", label); put("icon", icon) })
    }

    companion object {
        fun mkindLabel(k: String?) = when (k) {
            "parcel" -> "快递"; "bill" -> "缴费"; "appointment" -> "预约"; "school" -> "学校"; "plan" -> "计划"; "decision" -> "决定"; else -> "事项"
        }

        fun categoryLabel(c: String?) = when {
            c == null -> "发现"
            c.startsWith("spending") -> "花销"
            c.startsWith("goal") || c.startsWith("plan") -> "目标"
            c.startsWith("diary") -> "日记"
            c.startsWith("bill") -> "账单"
            c.startsWith("appointment") -> "预约"
            else -> "发现"
        }
    }

    @Suppress("unused")
    private val keep: JsonElement = JsonNull
    @Suppress("unused")
    private fun unused() = buildJsonArray { }
}

private const val DISMISS_KIND = "carddismiss"
