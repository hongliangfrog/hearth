package com.hearth.core.data.local

import com.hearth.core.data.brain.AnswerPolish
import com.hearth.core.data.brain.Narration

import com.hearth.core.data.brain.Audit
import com.hearth.core.data.brain.BrainJobs
import com.hearth.core.data.brain.BrainTrigger
import com.hearth.core.data.brain.Candidate
import com.hearth.core.data.brain.CardFactory
import com.hearth.core.data.brain.CsvImport
import com.hearth.core.data.brain.Extractors
import com.hearth.core.data.brain.Ingestor
import com.hearth.core.data.brain.Insights
import com.hearth.core.data.brain.LocalRecords
import com.hearth.core.data.brain.MediaProcessor
import com.hearth.core.data.brain.Matters
import com.hearth.core.data.brain.Origin
import com.hearth.core.data.brain.Planner
import com.hearth.core.data.brain.RawItem
import com.hearth.core.data.brain.Rec
import com.hearth.core.data.brain.SpendingMath
import com.hearth.core.data.brain.ToolCtx
import com.hearth.core.data.brain.ToolRegistry
import com.hearth.core.data.brain.ValueGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

class ViewResp(val code: Int, val body: JsonElement)

/**
 * 把本机记录（LocalRecords）渲染成 App 各页面原本从家里拿到的 JSON（ODA M5 / M8）。
 * 页面一行不改：事务、待确认、目标、计划、决策、复盘、洞察、档案、财务、管家日志、了解我、卡片、简报。
 * 不认识的路径返回 null，由 LocalBackend 继续处理。
 */
@Singleton
class LocalViews @Inject constructor(
    private val records: LocalRecords,
    private val matters: Matters,
    private val planner: Planner,
    private val insights: Insights,
    private val gate: ValueGate,
    private val audit: Audit,
    private val tools: ToolRegistry,
    private val cards: CardFactory,
    private val jobs: Provider<BrainJobs>,
    private val ingestor: Ingestor,
    private val media: Provider<MediaProcessor>,
    private val trigger: BrainTrigger,
    private val owner: com.hearth.core.data.brain.OwnerSettings,
    private val egress: EgressLog,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var lastDistillKick = 0L
    private val zone: ZoneId get() = ZoneId.systemDefault()
    private fun iso(m: Long?) = m?.let { Instant.ofEpochMilli(it).toString() }
    private fun JsonObject?.s(k: String): String? = (this?.get(k) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    private fun ok(e: JsonElement = JsonObject(emptyMap())) = ViewResp(200, e)
    private fun notFound(msg: String) = ViewResp(404, buildJsonObject { putJsonObject("error") { put("code", "not_found"); put("message", msg) } })

    suspend fun route(path: String, seg: List<String>, method: String, body: JsonObject?, q: (String) -> String?): ViewResp? {
        val first = seg.firstOrNull()
        return when {
            // ---- 设置：管家名字与风格、免打扰、每日上限、暂停（存在手机上，价值闸实时读取） ----
            path == "settings" && method == "GET" -> ok(com.hearth.core.data.brain.OwnerSettings.settingsJson(owner.current()))
            path == "settings" -> ok(com.hearth.core.data.brain.OwnerSettings.settingsJson(owner.patch(body)))
            // ---- 出网记录、用量：这台手机自己记的模型调用（EgressLog，不含内容） ----
            path == "audit" && method == "GET" -> ok(buildJsonObject {
                put("entries", EgressLog.auditEntries(egress.recent((q("limit")?.toIntOrNull() ?: 200).coerceIn(1, EgressLog.KEEP)), cloudOnly = q("zone") == "cloud"))
            })
            path == "usage" && method == "GET" -> ok(egress.usageJson())
            // ---- 手机能力：授权状态由手机自己记（权限中心「一键授予」、管家的感官开关） ----
            path == "device/manifest" && method == "PUT" -> ok(saveManifest(body?.get("capabilities") as? JsonArray ?: JsonArray(emptyList())))
            path == "capabilities" && method == "GET" -> ok(capabilityState().let { (specs, on) -> LocalJson.capabilities(specs, on) })
            first == "capabilities" && seg.size == 2 && method == "PUT" -> setCapability(seg[1], (body?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true)
            path == "observations/image" -> {
                val data = body.s("data") ?: return ok(buildJsonObject { put("accepted", 0) })
                submitMedia(buildJsonObject { put("source", body.s("source") ?: "screenshot"); putJsonArray("images") { add(buildJsonObject { put("data", data) }) } })
                ok(buildJsonObject { put("accepted", 1) })
            }
            path == "steward" && method == "GET" -> {
              val runs = records.list("audit", null, 30, order = "created_at DESC").filter { it.s("origin") == "autonomous" }.take(10)
              ok(buildJsonObject {
                put("enabled", true)
                putJsonArray("runs") {
                    runs.forEach { a ->
                        add(buildJsonObject { put("id", a.id); put("trigger", a.s("tool") ?: "job"); put("summary", a.title); put("status", if (a.status == "failed") "failed" else "done"); put("startedAt", iso(a.createdAt)!!) })
                    }
                }
                putJsonArray("notes") {}; putJsonArray("wakes") {}
              })
            }
            path == "steward/wake" -> { trigger.soon("insightScan", 3); trigger.soon("deadlineScan", 5); ok(buildJsonObject { put("ok", true) }) }
            // ---- 画像（管家的感官页里「它眼中的你」的几栏），主人可改 ----
            path == "portrait" && method == "GET" -> ok(LocalJson.portrait(records.get(PORTRAIT_ID)?.arr("fields") ?: JsonArray(emptyList())))
            path == "portrait" -> {
                val fields = body?.get("fields") as? JsonArray ?: JsonArray(emptyList())
                records.upsert(Rec(PORTRAIT_ID, "setting", "active", "画像", source = "owner", data = JsonObject(mapOf("fields" to fields))))
                ok(LocalJson.portrait(fields))
            }
            path == "briefing" -> ok(briefing())
            path == "matters" && method == "GET" -> ok(buildJsonObject { put("matters", JsonArray(mattersList(q("status") ?: "open").map(::matterJson))) })
            first == "matters" && seg.size == 2 && method == "PATCH" -> {
                val st = body.s("status") ?: return ok()
                matters.setStatus(seg[1], st) ?: return notFound("事项不存在")
                ok(matterJson(records.get(seg[1])!!))
            }
            first == "matters" && seg.size == 3 && seg[2] == "steps" -> {
                val r = matters.setStep(seg[1], (body?.get("index") as? JsonPrimitive)?.intOrNull ?: 0, (body?.get("done") as? JsonPrimitive)?.booleanOrNull ?: true)
                    ?: return notFound("事项不存在")
                ok(matterJson(r))
            }
            first == "matters" && seg.size == 3 && seg[2] == "decide" -> {
                matters.setStatus(seg[1], "done")
                ok(matterJson(records.get(seg[1]) ?: return notFound("事项不存在")))
            }
            path == "inbox" -> {
                // 已过期的待确认不再给主人看（点了也执行不了）；夜间 cleanup 会把它们标成 expired
                val now = System.currentTimeMillis()
                ok(buildJsonObject { put("confirmations", JsonArray(records.list("pending", "pending", 50).filter { (it.dueMillis ?: Long.MAX_VALUE) >= now }.map(::pendingJson))) })
            }
            first == "confirmations" && seg.size == 2 && method == "POST" -> {
                val (st, res) = tools.resolvePending(seg[1], (body?.get("approve") as? JsonPrimitive)?.booleanOrNull ?: false)
                ok(buildJsonObject { put("id", seg[1]); put("status", st); put("result", res) })
            }
            path == "goals" -> ok(goals())
            first == "goals" && seg.size == 3 && seg[2] == "tier" -> {
                val tier = (body?.get("tier") as? JsonPrimitive)?.contentOrNull ?: "watch"
                val g = planner.setTier(seg[1], tier) ?: return ViewResp(409, buildJsonObject { putJsonObject("error") { put("code", "too_many_focus"); put("message", "重点目标最多 5 个，先放下一个") } })
                ok(goalJson(g))
            }
            path == "plans" -> ok(buildJsonObject { put("plans", JsonArray(records.list("plan", q("status") ?: "active", 50).map(::planJson))) })
            first == "plans" && seg.size == 2 && method == "PATCH" -> {
                (body?.get("complete") as? JsonArray)?.forEach { planner.completeMilestone(seg[1], (it as JsonPrimitive).intOrNull ?: return@forEach, true) }
                (body?.get("reopen") as? JsonArray)?.forEach { planner.completeMilestone(seg[1], (it as JsonPrimitive).intOrNull ?: return@forEach, false) }
                body.s("status")?.let { st -> records.update(seg[1]) { it.copy(status = st) } }
                ok(planJson(records.get(seg[1]) ?: return notFound("计划不存在")))
            }
            path == "decisions" -> ok(buildJsonObject { put("items", JsonArray(records.list("decision", null, 50).map(::decisionJson))) })
            first == "decisions" && seg.size == 3 && seg[2] == "choose" -> {
                val r = planner.choose(seg[1], body.s("option").orEmpty(), body.s("note")) ?: return notFound("备忘不存在")
                ok(buildJsonObject { put("memo", decisionJson(r)) })
            }
            path == "reviews" && method == "GET" -> ok(buildJsonObject {
                val kind = q("kind"); val kw = q("q")
                put("items", JsonArray(records.list("review", null, 100, order = "created_at DESC").filter { r ->
                    (kind == null || r.s("rkind") == kind) && (kw.isNullOrBlank() || r.title.contains(kw) || r.body.contains(kw))
                }.map(LocalJson::reviewJson)))
            })
            path == "reviews/run" -> {
                val kind = body.s("kind") ?: "daily"
                val rk = when (kind) { "weekly" -> "weekly"; "monthly" -> "monthly"; else -> "daily" }
                when (rk) { "weekly" -> jobs.get().weeklyReview(); "monthly" -> jobs.get().monthlyReview(force = true); else -> jobs.get().eveningReview() }
                val r = records.list("review", null, 20, order = "created_at DESC").firstOrNull { it.s("rkind") == rk }
                ok(buildJsonObject { r?.let { put("review", LocalJson.reviewJson(it)) } })
            }
            path == "insights" && method == "GET" -> ok(buildJsonObject { put("items", JsonArray(insights.open(30).map(::insightJson))); putJsonArray("weights") {} })
            path == "insights/scan" -> {
                jobs.get().insightScan()
                ok(buildJsonObject { val l = insights.open(30); put("found", l.size); put("items", JsonArray(l.map(::insightJson))) })
            }
            first == "insights" && seg.size == 3 && seg[2] == "feedback" -> {
                val r = records.get(seg[1])
                val v = body.s("verdict") ?: "useless"
                gate.recordFeedback(r?.s("category") ?: "insight", v, seg[1])
                if (v == "useless" || v == "never") records.update(seg[1]) { it.copy(status = "dismissed") }
                ok()
            }
            first == "insights" && seg.size == 3 && seg[2] == "act" -> {
                val r = records.get(seg[1]) ?: return notFound("建议不存在")
                val idx = (body?.get("action") as? JsonPrimitive)?.intOrNull ?: 0
                val a = insights.actionsOf(r).getOrNull(idx) ?: return notFound("没有这个动作")
                gate.recordFeedback(r.s("category") ?: "insight", "acted", r.id)
                records.update(r.id) { it.copy(status = "acted") }
                val taskId = if (a.kind == "ask") spawnTask(a.prompt.orEmpty()) else { runAction(a.tool, a.args); null }
                ok(buildJsonObject { taskId?.let { put("taskId", it) } })
            }
            path == "facts" -> ok(buildJsonObject {
                val kind = q("kind"); val kw = q("q")
                put("items", JsonArray(records.list("fact", "active", 300).filter { f ->
                    (kind == null || f.s("factKind") == kind || LocalJson.kindOfDomain(LocalJson.domainOf(f.s("factKind"), f.title)) == kind) &&
                        (kw.isNullOrBlank() || f.title.contains(kw, true))
                }.map { LocalJson.factJson(it) }))
            })
            path == "facts/completeness" -> ok(buildJsonObject {
                val now = System.currentTimeMillis()
                val txns = tools.txnRows()
                val money = LocalJson.moneySummary(SpendingMath.summarize(txns, now, 30), txns.size)
                put("domains", JsonArray(LocalJson.factDomains(records.list("fact", "active", 500), matters.open(100).filter { it.dueMillis != null && it.s("mkind") != "diary" }, now, money)))
            })
            first == "facts" && seg.size == 3 && method == "GET" -> {
                val f = records.get(seg[2])?.takeIf { it.kind == "fact" } ?: return notFound("这条已经不在账上了")
                ok(LocalJson.factJson(f, linkedMatters(f)))
            }
            first == "facts" && seg.size == 3 && method == "PATCH" -> {
                records.update(seg[2]) { f ->
                    f.copy(
                        title = body.s("title")?.takeIf { it.isNotBlank() } ?: f.title,
                        dueMillis = body.s("dueAt")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: f.dueMillis,
                        status = if ((body?.get("archived") as? JsonPrimitive)?.booleanOrNull == true) "archived" else f.status,
                    ).let {
                        // 主人改过或点了「核对无误」都算核对过
                        if ((body?.get("confirmed") as? JsonPrimitive)?.booleanOrNull == true || body.s("title") != null || body.s("dueAt") != null)
                            it.withData("verified" to JsonPrimitive(true), "verifiedAt" to JsonPrimitive(System.currentTimeMillis().toString())) else it
                    }
                } ?: return notFound("这条已经不在账上了")
                val f = records.get(seg[2])!!
                ok(LocalJson.factJson(f, linkedMatters(f)))
            }
            path == "finance/summary" -> ok(finance(q("days")?.toIntOrNull() ?: 30))
            path == "finance/import" -> ok(importStatement(body.s("content").orEmpty(), (body?.get("dryRun") as? JsonPrimitive)?.booleanOrNull == true))
            path == "journal" -> ok(buildJsonObject {
                val days = q("days")?.toIntOrNull() ?: 7
                put("days", days)
                val fb = records.list("feedback", null, 300).filter { it.sourceRef != null }.reversed().associate { it.sourceRef!! to it.s("verdict") }
                put("entries", JsonArray(audit.recent(days).map { a -> LocalJson.journalJson(a, fb[a.id]) }))
            })
            first == "journal" && seg.size == 3 && seg[2] == "undo" -> {
                val (okk, text) = audit.undo(seg[1])
                ok(buildJsonObject { put("ok", okk); put("summary", text) })
            }
            path == "traits" && method == "GET" -> {
                val items = records.list("trait", null, 100)
                // 还没提炼过（每天一次的任务没跑到）：后台先提炼一次，下次进来就有；一小时内不重复触发
                if (items.isEmpty() && System.currentTimeMillis() - lastDistillKick > 3_600_000L) { lastDistillKick = System.currentTimeMillis(); trigger.soon("distill", 2) }
                ok(buildJsonObject { put("items", JsonArray(items.map(::traitJson))) })
            }
            first == "traits" && seg.size == 2 && method == "PATCH" -> {
                records.update(seg[1]) { t ->
                    val v = body.s("value")
                    t.copy(status = body.s("status") ?: t.status, title = if (v != null) "${t.s("key") ?: ""}：$v" else t.title)
                        .let { if (v != null) it.withData("value" to JsonPrimitive(v)) else it }
                }
                ok(traitJson(records.get(seg[1]) ?: return notFound("条目不存在")))
            }
            path == "cards" -> {
                // 今天还没编辑过（刚装、早上 7 点没跑成）：后台补一次，这次先按规则排，下次打开就是编辑过的
                val list = cards.today(zone, (q("limit")?.toIntOrNull() ?: com.hearth.core.data.brain.TodayCurator.DAILY_MAX).coerceAtMost(com.hearth.core.data.brain.TodayCurator.DAILY_MAX))
                val ids = list.mapNotNull { (it["id"] as? JsonPrimitive)?.contentOrNull }
                if (com.hearth.core.data.brain.TodayCurator.needsCurate(records.get(com.hearth.core.data.brain.TodayCurator.CACHE_ID), java.time.LocalDate.now(zone).toString(), ids, System.currentTimeMillis())) {
                    trigger.soon("todayCurate", 5)
                }
                ok(buildJsonObject { put("cards", JsonArray(list)) })
            }
            first == "cards" && seg.size == 4 && seg[2] == "actions" -> ok(cardAction(seg[1], seg[3].toIntOrNull() ?: 0))
            first == "cards" && seg.size == 3 && seg[2] == "dismiss" -> {
                val r = records.get(seg[1])
                if (r != null) {
                    gate.recordFeedback(r.s("category") ?: "insight", "useless", r.id)
                    records.update(r.id) { it.copy(status = "dismissed") }
                } else cards.dismiss(seg[1]) // 规则卡（快递、到期、花销…）：今天不再出现
                ok(buildJsonObject { put("ok", true) })
            }
            path == "feedback" -> {
                val id = body.s("targetId").orEmpty()
                val cat = records.get(id)?.s("category") ?: body.s("targetType") ?: "other"
                val sig = body.s("signal") ?: "opened"
                val verdict = when (sig) { "useful", "acted", "done" -> "useful"; "useless", "ignored", "dismissed" -> "useless"; "mute", "never" -> "never"; else -> null }
                if (verdict != null) gate.recordFeedback(cat, verdict, id)
                ok(buildJsonObject { put("id", UUID.randomUUID().toString()); put("signal", sig) })
            }
            first == "nudges" && seg.size == 3 && seg[2] == "feedback" -> {
                val v = body.s("verdict")
                val verdict = when (v) { "useful", "acted" -> "useful"; "useless", "dismissed" -> "useless"; "mute" -> "never"; else -> null }
                if (verdict != null) gate.recordFeedback("nudge", verdict, seg[1])
                ok()
            }
            path == "media/batch" && method == "POST" -> ok(submitMedia(body))
            first == "media" && seg.size == 3 && seg[1] == "batch" -> ok(mediaView(records.get(seg[2]) ?: return notFound("批次不存在")))
            else -> null
        }
    }

    // ================= 档案、能力的小工具 =================
    /** 挂在这条档案上的事务：记档案时自动排的「到期」催办，或来源指向它的。 */
    private suspend fun linkedMatters(f: Rec): List<Rec> = records.list("matter", null, 300).filter { it.sourceRef == f.id || it.s("factId") == f.id }

    /** 手机上报的能力清单与主人打开过的能力。 */
    private suspend fun capabilityState(): Pair<JsonArray, Set<String>> {
        val r = records.get(CAPS_ID)
        val specs = r?.arr("specs") ?: JsonArray(emptyList())
        val on = r?.arr("enabled")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet().orEmpty()
        return specs to on
    }

    private suspend fun saveManifest(specs: JsonArray): JsonObject {
        val (_, on) = capabilityState()
        records.upsert(Rec(CAPS_ID, "setting", "active", "手机能力", source = "owner", data = JsonObject(mapOf("specs" to specs, "enabled" to JsonArray(on.map(::JsonPrimitive))))))
        return LocalJson.capabilities(specs, on)
    }

    private suspend fun setCapability(id: String, enabled: Boolean): ViewResp {
        val (specs, on) = capabilityState()
        val spec = specs.mapNotNull { it as? JsonObject }.firstOrNull { (it["id"] as? JsonPrimitive)?.contentOrNull == id } ?: return notFound("这台手机没有这项能力")
        val next = if (enabled) on + id else on - id
        records.upsert(Rec(CAPS_ID, "setting", "active", "手机能力", source = "owner", data = JsonObject(mapOf("specs" to specs, "enabled" to JsonArray(next.map(::JsonPrimitive))))))
        return ok(LocalJson.capabilityView(spec, next))
    }

    // ================= 渲染 =================
    private suspend fun mattersList(status: String): List<Rec> =
        records.list("matter", status.takeIf { it != "all" }, 200, order = "COALESCE(due, 9999999999999) ASC")

    fun matterJson(m: Rec) = buildJsonObject {
        put("id", m.id); put("kind", m.s("mkind") ?: "other"); put("title", m.title)
        if (m.body.isNotBlank()) put("detail", m.body)
        put("status", when (m.status) { "done" -> "done"; "dismissed" -> "dismissed"; else -> "open" })
        iso(m.dueMillis)?.let { put("dueAt", it) }
        put("goals", JsonArray(m.s("goalId")?.let { listOf(JsonPrimitive(it)) } ?: emptyList()))
        put("createdAt", iso(m.createdAt)!!)
    }

    private fun pendingJson(p: Rec) = buildJsonObject {
        put("id", p.id); put("tool", p.s("tool") ?: ""); put("preview", p.title); put("reason", p.body)
        put("status", "pending"); put("createdAt", iso(p.createdAt)!!); put("expiresAt", iso(p.dueMillis ?: (p.createdAt + 3 * 86_400_000L))!!)
    }

    private suspend fun goals(): JsonObject {
        val gs = records.list("goal", "active", 100)
        return buildJsonObject {
            put("maxFocus", Planner.MAX_FOCUS)
            putJsonObject("domains") {}
            put("goals", JsonArray(gs.map { goalJson(it) }))
        }
    }

    private suspend fun goalJson(g: Rec): JsonObject {
        val tier = g.s("tier") ?: "watch"
        val ms = records.list("matter", null, 300).filter { it.s("goalId") == g.id }
        return buildJsonObject {
            put("id", g.id); put("title", g.title); if (g.body.isNotBlank()) put("why", g.body)
            put("domain", g.s("domain") ?: ""); put("owner", "household"); put("declaredTier", tier); put("effectiveTier", tier)
            put("canWake", tier == "focus")
            putJsonObject("activity") { put("open", ms.count { it.status == "open" }); put("done", ms.count { it.status == "done" }) }
        }
    }

    fun planJson(p: Rec): JsonObject {
        val ms = planner.parseMilestones(p)
        return buildJsonObject {
            put("id", p.id); put("title", p.title); if (p.body.isNotBlank()) put("why", p.body)
            p.s("goalId")?.let { put("goalId", it) }
            put("status", p.status)
            put("milestones", JsonArray(ms.map { m -> buildJsonObject { put("title", m.title); iso(m.dueMillis)?.let { put("due", it) }; put("done", m.done) } }))
            put("progress", p.arr("progress"))
            ms.firstOrNull { !it.done }?.let { put("next", it.title) }
            put("updatedAt", iso(p.updatedAt)!!)
        }
    }

    private fun decisionJson(d: Rec) = buildJsonObject {
        put("id", d.id); d.s("matterId")?.let { put("matterId", it) }
        put("memo", JsonObject(d.data.filterKeys { it !in setOf("chosenOption", "chosenNote", "chosenAt", "matterId") }))
        d.s("chosenOption")?.let { put("chosenOption", it) }
        d.s("chosenNote")?.let { put("chosenNote", it) }
        d.s("chosenAt")?.let { put("chosenAt", it) }
        put("createdAt", iso(d.createdAt)!!)
    }

    
    private fun insightJson(r: Rec) = buildJsonObject {
        put("id", r.id); put("kind", r.s("category") ?: ""); put("title", r.title); put("body", r.body)
        put("evidence", JsonArray(r.arr("evidence").mapNotNull { e -> (e as? JsonObject)?.let { buildJsonObject { put("ref", it.s("ref") ?: ""); it.s("text")?.let { t -> put("text", t) } } } }))
        put("impact", (r.data["impact"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 0.5)
        put("urgency", (r.data["urgency"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 0.5)
        put("confidence", (r.data["confidence"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 0.7)
        put("score", insights.score(r))
        put("actions", JsonArray(insights.actionsOf(r).map { a ->
            buildJsonObject {
                put("label", a.label); a.tool?.let { put("tool", it) }; if (a.args.isNotEmpty()) put("args", a.args)
                a.prompt?.let { put("delegate", it) }
            }
        }))
        put("source", "detector"); put("status", r.status); put("createdAt", iso(r.createdAt)!!)
    }

    
    
    private suspend fun finance(days: Int): JsonObject {
        val rows = tools.txnRows()
        val now = System.currentTimeMillis()
        val s = SpendingMath.summarize(rows, now, days)
        return buildJsonObject {
            put("days", days); put("totalOut", s.outCents / 100.0); put("totalIn", s.inCents / 100.0)
            put("byCategory", JsonArray(s.byCategory.map { buildJsonObject { put("category", it.category); put("amount", it.cents / 100.0); put("count", it.count) } }))
            put("recent", JsonArray(rows.take(30).map { r ->
                buildJsonObject {
                    put("id", r.dedupe); put("direction", r.dir); put("amount", r.amountCents / 100.0); put("merchant", r.merchant)
                    put("category", r.category); put("occurredAt", iso(r.atMillis)!!)
                }
            }))
        }
    }

    private suspend fun importStatement(content: String, dryRun: Boolean): JsonObject {
        val rows = runCatching { CsvImport.parse(content, zone) }.getOrDefault(emptyList())
        var added = 0; var dup = 0
        for (r in rows) {
            if (dryRun) continue
            val rec = Rec(
                UUID.randomUUID().toString(), "txn", "done", r.merchant, "", r.atMillis, r.amountCents, "import", null, "txn:imp:${r.dedupe}",
                JsonObject(mapOf("dir" to JsonPrimitive(r.dir), "category" to JsonPrimitive(r.category), "merchant" to JsonPrimitive(r.merchant))),
            )
            if (records.put(rec)) added++ else dup++
        }
        trigger.soon("insightScan", 30)
        return buildJsonObject { put("source", "csv"); put("parsed", rows.size); put("added", added); put("duplicate", dup); put("skipped", 0); put("matched", 0) }
    }

    
    private fun traitJson(t: Rec) = buildJsonObject {
        put("id", t.id); put("kind", "preference"); put("key", t.s("key") ?: t.title); put("value", t.s("value") ?: t.title)
        put("confidence", 0.7); put("status", t.status)
        put("evidence", JsonArray(listOf(buildJsonObject { put("type", t.source); t.sourceRef?.let { put("note", it) }; put("at", iso(t.createdAt)!!) })))
        put("updatedAt", iso(t.updatedAt)!!)
    }

    // ================= 简报 =================
    private suspend fun briefing(): JsonObject {
        val (headline, items) = jobs.get().briefLive()
        val now = System.currentTimeMillis()
        val rows = tools.txnRows()
        val week = SpendingMath.summarize(rows, now, 7)
        val month = SpendingMath.summarize(rows, now, 30)
        val yStart = java.time.LocalDate.now(zone).minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val yDone = records.list("matter", "done", 100).filter { it.updatedAt in yStart until (yStart + 86_400_000L) && it.s("mkind") != "diary" }
        return buildJsonObject {
            put("generatedAt", Instant.now().toString()); put("headline", headline)
            put("items", JsonArray(items.map(::briefItem)))
            if (rows.isNotEmpty()) putJsonObject("spending") {
                put("weekOut", week.outCents / 100.0); put("monthOut", month.outCents / 100.0)
                week.byCategory.firstOrNull()?.let { put("topCategory", it.category) }
                week.changeRatio?.let { put("weekVsAvg", it) }
            }
            put("focusGoals", JsonArray(records.list("goal", "active", 20).filter { it.s("tier") == "focus" }.map { goalJson(it) }))
            if (yDone.isNotEmpty()) putJsonObject("yesterday") { put("count", yDone.size); put("summary", yDone.take(3).joinToString("、") { it.title.take(14) }) }
        }
    }

    private fun briefItem(c: Candidate) = buildJsonObject {
        put("id", c.recId ?: c.key); put("kind", c.kind.ifBlank { "notice" }); put("title", c.title)
        c.detail?.takeIf { it.isNotBlank() }?.let { put("detail", it) }
        if (c.why.isNotBlank()) put("why", c.why)
        iso(c.dueMillis)?.let { put("dueAt", it) }
        put("urgent", c.urgent); put("category", c.category)
        if (c.kind == "matter" && c.recId != null) put("actions", JsonArray(listOf(buildJsonObject { put("type", "matter_done"); put("label", "办完了"); put("matterId", c.recId) })))
    }

    // ================= 卡片动作 =================
    private suspend fun runAction(tool: String?, args: JsonObject): Pair<Boolean, String> {
        if (tool == null) return false to "没有可执行的动作"
        val out = tools.run(tool, args, ToolCtx(origin = Origin.USER))
        return out.ok to out.text.take(200)
    }

    private suspend fun cardAction(cardId: String, index: Int): JsonObject {
        if (cardId == "matters-today") return buildJsonObject { put("ok", true); put("result", ""); putJsonObject("open") { put("target", "matter") } }
        val r = records.get(cardId) ?: return ruleCardAction(cardId, index)
        val a = insights.actionsOf(r).getOrNull(index) ?: return buildJsonObject { put("ok", false); put("result", "没有这个按钮") }
        gate.recordFeedback(r.s("category") ?: "insight", "acted", r.id)
        return when (a.kind) {
            "ask" -> buildJsonObject { put("ok", true); put("result", ""); put("prompt", a.prompt.orEmpty()) }
            "open" -> buildJsonObject { put("ok", true); put("result", ""); putJsonObject("open") { put("target", a.target ?: "matter"); a.targetId?.let { put("id", it) } } }
            else -> {
                val (okk, text) = runAction(a.tool, a.args)
                if (okk) records.update(r.id) { it.copy(status = "acted") }
                val auditId = records.list("audit", null, 1, order = "created_at DESC").firstOrNull()?.takeIf { it.data["undo"] != null }?.id
                buildJsonObject { put("ok", okk); put("result", text); put("undo", JsonArray(listOfNotNull(auditId?.let(::JsonPrimitive)))) }
            }
        }
    }

    /** 规则卡的按钮只有 open / ask 两种（不带写操作）：找回那张卡，照它写的动作回给页面。 */
    private suspend fun ruleCardAction(cardId: String, index: Int): JsonObject {
        val c = cards.find(cardId, zone) ?: return buildJsonObject { put("ok", false); put("result", "这张卡已经更新了，下拉刷新一下") }
        val d = ((c["actions"] as? JsonArray)?.getOrNull(index) as? JsonObject)?.get("do") as? JsonObject
            ?: return buildJsonObject { put("ok", false); put("result", "没有这个按钮") }
        gate.recordFeedback((c["topic"] as? JsonPrimitive)?.contentOrNull ?: "card", "acted", cardId)
        return when (d.s("kind")) {
            "ask" -> buildJsonObject { put("ok", true); put("result", ""); put("prompt", d.s("prompt").orEmpty()) }
            "open" -> buildJsonObject { put("ok", true); put("result", ""); putJsonObject("open") { put("target", d.s("target") ?: "matter"); d.s("id")?.let { put("id", it) } } }
            else -> buildJsonObject { put("ok", false); put("result", "这个按钮在本机不可用") }
        }
    }

    // ================= 交代的事 / 采集 =================
    suspend fun spawnTask(prompt: String, title: String? = null): String {
        val t = Rec(
            UUID.randomUUID().toString(), "task", "queued", (title ?: prompt).take(30), prompt, source = "owner",
            data = JsonObject(mapOf("conversationId" to JsonPrimitive(UUID.randomUUID().toString()))),
        )
        records.upsert(t)
        trigger.soon("task", 3)
        return t.id
    }

    fun taskJson(t: Rec) = buildJsonObject {
        put("id", t.id); put("engineId", "device"); put("conversationId", t.s("conversationId") ?: t.id); put("kind", "ask")
        put("title", t.title); put("prompt", t.body)
        put("status", when (t.status) { "queued" -> "running"; "expired" -> "failed"; else -> t.status })
        t.s("result")?.let { put("result", AnswerPolish.clean(Narration.strip(it), java.time.LocalDateTime.now())) }; t.s("error")?.let { put("error", it) }
        put("createdAt", iso(t.createdAt)!!); t.s("finishedAt")?.let { put("finishedAt", it) }
    }

    suspend fun tasks(): JsonArray = JsonArray(records.list("task", null, 100, order = "created_at DESC").map(::taskJson))

    suspend fun capture(text: String): JsonObject {
        val t = text.trim()
        if (t.length < 2) return buildJsonObject { put("kind", "error"); put("transcript", "没有内容") }
        val r = ingestor.ingest(RawItem("chat", "owner", t, ref = "你交代的"))
        val m = records.list("matter", "open", 5, order = "created_at DESC").firstOrNull { System.currentTimeMillis() - it.createdAt < 5_000 }
        if (r.matters > 0 && m != null) return buildJsonObject {
            put("kind", "matter"); putJsonObject("matter") { put("id", m.id); put("title", m.title) }; iso(m.dueMillis)?.let { put("dueAt", it) }
        }
        val rest = Extractors.extract(t, "chat", null, java.time.ZonedDateTime.now(zone))
        if (rest.isNotEmpty() && r.txns > 0) return buildJsonObject { put("kind", "txn"); putJsonObject("matter") { put("id", rest.first().dedupe); put("title", rest.first().title) } }
        val c = tools.run("note_save", JsonObject(mapOf("content" to JsonPrimitive(t))), ToolCtx(origin = Origin.USER))
        return buildJsonObject { put("kind", "memory"); putJsonObject("matter") { put("id", "note"); put("title", t.take(40)) }; put("transcript", c.text.take(80)) }
    }

    // ================= 多图批处理 =================
    private suspend fun submitMedia(body: JsonObject?): JsonObject {
        val imgs = (body?.get("images") as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.s("data") }
        val id = UUID.randomUUID().toString()
        val rec = Rec(
            id, "mediabatch", "processing", "图片批次", body.s("note").orEmpty(), source = body.s("source") ?: "album",
            data = JsonObject(mapOf("count" to JsonPrimitive(imgs.size))),
        )
        records.upsert(rec)
        scope.launch {
            val res = runCatching { media.get().processImages(imgs, body.s("note")) }
            res.onSuccess { (texts, summary) ->
                texts.forEach { ingestor.ingest(RawItem("album", null, it, ref = "批量图片")) }
                records.update(id) {
                    it.copy(status = "done").withData("texts" to JsonArray(texts.map(::JsonPrimitive)), "summary" to JsonPrimitive(summary))
                }
            }.onFailure { e -> records.update(id) { it.copy(status = "failed").withData("error" to JsonPrimitive(e.message ?: "处理失败")) } }
        }
        return mediaView(rec)
    }

    private companion object {
        const val CAPS_ID = "device-capabilities"
        const val PORTRAIT_ID = "owner-portrait"
    }

    private fun mediaView(r: Rec) = buildJsonObject {
        val texts = r.arr("texts").mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val summary = r.s("summary")
        put("id", r.id); put("source", r.source); if (r.body.isNotBlank()) put("note", r.body)
        put("count", (r.l("count") ?: texts.size.toLong()).toInt())
        put("status", if (r.status == "processing") "processing" else if (r.status == "done") "done" else "failed")
        summary?.let { put("summary", it) }
        if (summary != null) putJsonObject("analysis") { put("summary", summary) }
        put("createdAt", iso(r.createdAt)!!)
        put("items", JsonArray(texts.mapIndexed { i, t -> buildJsonObject { put("id", "${r.id}-$i"); put("idx", i); put("visionText", t); put("status", "done") } }))
    }
}
