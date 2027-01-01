package com.hearth.core.data.brain

import com.hearth.core.data.agent.LocalAgent
import com.hearth.core.data.knowledge.LocalKnowledge
import com.hearth.core.data.ondevice.OnDevicePrefs
import com.hearth.core.data.security.TokenCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * 后台任务（ODA M4 / M5）：管家"不被问也在干活"的部分。每个任务是一个幂等的小函数，
 * 由 WorkManager（BrainWorker）按时间表或事件触发，也可以在设置里手动跑（便于验收）。
 *
 * 共同约定：
 *  - 先过价值闸：没价值就静默，不推送。每天最多 5 条推送，夜间免打扰，同类连续没用自动降频。
 *  - 用到大脑的任务（抽取、周复盘、记忆提炼）先问 PowerGuard：过热、低电量、内存紧就推迟。
 *  - 数字（金额、天数、完成率）全由代码计算，大脑只负责措辞和建议。
 */
@Singleton
class BrainJobs @Inject constructor(
    private val records: LocalRecords,
    private val matters: Matters,
    private val planner: Planner,
    private val insights: Insights,
    private val gate: ValueGate,
    private val notifier: BrainNotifier,
    private val device: Provider<DeviceActions>,
    private val media: Provider<MediaProcessor>,
    private val brain: BrainClient,
    private val tools: ToolRegistry,
    private val metrics: ValueMetrics,
    private val knowledge: LocalKnowledge,
    private val prefs: OnDevicePrefs,
    private val ingestor: Ingestor,
    private val home: HomeBridge,
    private val hub: com.hearth.core.data.local.HomeHub,
    private val agent: Provider<LocalAgent>,
    private val cipher: TokenCipher,
    private val cards: CardFactory,
    private val curator: Provider<TodayCurator>,
    private val team: com.hearth.core.data.team.TeamHub,
    private val roster: com.hearth.core.data.team.AgentRoster,
    private val nutrition: com.hearth.core.data.nutrition.Nutrition,
    private val study: com.hearth.core.data.nutrition.Study,
    private val beliefs: com.hearth.core.data.nutrition.Beliefs,
    private val shopping: com.hearth.core.data.nutrition.Shopping,
) {
    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val hm = DateTimeFormatter.ofPattern("HH:mm")
    private val md = DateTimeFormatter.ofPattern("M月d日 HH:mm")

    /** 任务入口。返回一句人话（设置页"立即运行"显示，WorkManager 记日志）。 */
    suspend fun run(job: String): String = withContext(Dispatchers.IO) {
        when (job) {
            "morningBrief" -> morningBrief()
            "eveningReview" -> eveningReview()
            "weeklyReview" -> weeklyReview()
            "monthlyReview" -> monthlyReview()
            "todayCurate" -> curator.get().curate(zone)
            "deadlineScan" -> deadlineScan()
            "insightScan", "planCheck" -> insightScan()
            "extract" -> extractQueue()
            "distill" -> distillMemory()
            "valueReview" -> valueReview()
            "albumScan" -> albumScan()
            "mailPoll" -> mailPoll()
            "homeSync" -> homeSync()
            "cleanup" -> cleanup()
            "repair" -> repair()
            "task" -> runTasks()
            "baseline" -> baselineFromJournal()
            // 智能体团队的主动消息（docs/AGENT_TEAM_DESIGN.md 第 5、9.6 节）
            "financeWeekly" -> financeWeekly()
            "nutritionEvening" -> nutritionEvening()
            "nutritionWeekly" -> nutritionWeekly()
            "studyDaily" -> studyDaily()
            "beliefWeekly" -> beliefWeekly()
            "shopWeekly" -> shopWeekly()
            else -> "未知任务：$job"
        }
    }

    // ================= 推送（过价值闸）=================
    /** deliverText：进智能体会话的全文（通知里只放得下开头）；不给就用通知的标题和正文。 */
    private suspend fun push(c: Candidate, body: String? = null, deliverText: String? = null): Boolean {
        val now = System.currentTimeMillis()
        // 智能体团队：每条推送归一位智能体（按类别），通知标题带名字，点开进它的会话；主人关了它的主动消息就不推
        val owner = roster.ownerOf(c.category)
        if (!team.proactiveOn(owner.id)) return false
        if (gate.muted(c.category)) return false
        if (gate.pushedToday(c.key, now)) return false
        if (!gate.pushAllowed(now, c.urgent)) return false
        val text = body ?: c.detail.orEmpty()
        notifier.notify(c.key, "${owner.name}：${c.title}", text, c.urgent, owner.threadId)
        gate.markPushed(c.key, c.category)
        runCatching { team.deliverOnce(c.key, owner.id, deliverText ?: listOf(c.title, text).filter { it.isNotBlank() }.distinct().joinToString("\n")) }
        return true
    }

    /** 每天、每周一次的小结：通知被价值闸拦下（免打扰、超过每天上限）也照样进智能体的会话。 */
    private suspend fun say(key: String, agentId: String, title: String, text: String, category: String): Boolean {
        val pushed = push(Candidate(key, category, title, text.take(80), urgent = false), text.take(160), deliverText = "$title\n$text")
        if (!pushed && team.proactiveOn(agentId)) runCatching { team.deliverOnce(key, agentId, "$title\n$text") }
        return pushed
    }

    // ================= 智能体团队的主动消息 =================
    /** 健康营养师 20:30：今天记了饭 → 小结 + 明天一个建议；一顿没记、但最近两周用过 → 问一句。每天最多 1 条。 */
    suspend fun nutritionEvening(): String {
        val id = com.hearth.core.data.team.AgentRoster.NUTRITION
        if (!team.proactiveOn(id)) return "健康营养师：主动消息已关"
        val today = LocalDate.now(zone)
        val facts = nutrition.todayFacts(zone)
        if (facts == null) {
            if (nutrition.mealsInLastDays(14) == 0) return "健康营养师：最近没记过饭，不打扰"
            say("nutrition:ask:$today", id, "今天吃了什么？", "今天还没记饭。说一句或拍张照就行，我帮你算算营养。", "nutrition")
            return "健康营养师：今天没记饭，问了一句"
        }
        val (t, f) = facts
        val sent = say("nutrition:evening:$today", id, "今天的饮食小结", com.hearth.core.data.nutrition.NutritionMath.eveningText(t, f), "nutrition")
        return "健康营养师：晚间小结（${t.meals} 顿，${f.size} 条发现，${if (sent) "已推送" else "只进会话"}）"
    }

    /** 健康营养师周日：这周的饮食小结。 */
    suspend fun nutritionWeekly(): String {
        val id = com.hearth.core.data.team.AgentRoster.NUTRITION
        if (!team.proactiveOn(id)) return "健康营养师：主动消息已关"
        val today = LocalDate.now(zone)
        val from = today.minusDays(6).atStartOfDay(zone).toInstant().toEpochMilli()
        val to = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
        val meals = nutrition.meals(from, to)
        if (meals.isEmpty()) return "健康营养师：这周没记饭"
        val t = nutrition.totals(from, to)
        val takeout = meals.count { Regex("外卖|点的|美团|饿了么|快餐").containsMatchIn(it.title) }
        val week = today.get(java.time.temporal.IsoFields.WEEK_OF_WEEK_BASED_YEAR)
        say("nutrition:week:${today.year}-$week", id, "这周的饮食小结", com.hearth.core.data.nutrition.NutritionMath.weeklyText(t, 7, takeout, nutrition.bodyInfo()), "nutrition")
        return "健康营养师：周小结（${meals.size} 顿）"
    }

    /** 财务管家周日 19:00：最近 7 天的收支和分类（金额由程序算，和前 7 天比）。这周没记账就不说。 */
    suspend fun financeWeekly(): String {
        val id = com.hearth.core.data.team.AgentRoster.FINANCE
        if (!team.proactiveOn(id)) return "财务管家：主动消息已关"
        val start = System.currentTimeMillis() - 7 * 86_400_000L
        if (tools.txnRows().none { it.atMillis >= start }) return "财务管家：这周没有记账"
        val today = LocalDate.now(zone)
        val week = today.get(java.time.temporal.IsoFields.WEEK_OF_WEEK_BASED_YEAR)
        say("finance:week:${today.year}-$week", id, "这周的花销", tools.spendingText(7, "最近 7 天") + "\n（金额由程序按账本算）", "spending")
        return "财务管家：周花销小结"
    }

    /** 学习教练 21:00：有到期的复习卡，或这周在读的书今天还没读，才说一句。 */
    suspend fun studyDaily(): String {
        val id = com.hearth.core.data.team.AgentRoster.STUDY
        if (!team.proactiveOn(id)) return "学习教练：主动消息已关"
        val today = LocalDate.now(zone)
        val due = study.dueCards().size
        val start = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val reading = records.list("reading", null, 200)
        val readToday = reading.any { it.createdAt >= start }
        val recent = reading.filter { it.createdAt >= start - 7 * 86_400_000L }.maxByOrNull { it.createdAt }
        val text = when {
            due > 0 -> "今天有 $due 张复习卡到期，来我这里说「开始复习」，几分钟就好。"
            recent != null && !readToday -> "《${recent.title}》" + (recent.l("page")?.let { "读到第 $it 页，" } ?: "") + "今晚续 20 分钟？读完跟我说一声读到哪。"
            else -> return "学习教练：今天没有要提醒的"
        }
        say("study:$today", id, "今天的学习", text, "study")
        return "学习教练：$text"
    }

    /** 认知伙伴周六上午：拿一条三周以前的观点，或一个月前日记里的原话，问问现在怎么看。每周最多 1 条。 */
    suspend fun beliefWeekly(): String {
        val id = com.hearth.core.data.team.AgentRoster.INSIGHT
        if (!team.proactiveOn(id)) return "认知伙伴：主动消息已关"
        val today = LocalDate.now(zone)
        val week = today.get(java.time.temporal.IsoFields.WEEK_OF_WEEK_BASED_YEAR)
        val old = records.list("belief", "active", 100, order = "created_at ASC").filter { System.currentTimeMillis() - it.createdAt > 21 * 86_400_000L }
        val pick = old.getOrNull(week % old.size.coerceAtLeast(1))
        val text = if (pick != null) {
            val d = Instant.ofEpochMilli(pick.createdAt).atZone(zone).toLocalDate()
            "${d.monthValue}月${d.dayOfMonth}日你记下过：「${pick.title}」。现在还这么看吗？有变化的话跟我说说。"
        } else {
            val q = beliefs.diaryQuotes(30, null, 3).firstOrNull() ?: return "认知伙伴：没有可以回看的"
            val d = LocalDate.parse(q.first)
            "一个月前（${d.monthValue}月${d.dayOfMonth}日）你在日记里写：「${q.second}」。现在还这么看吗？"
        }
        say("belief:${today.year}-$week", id, "回看一个旧想法", text, "belief")
        return "认知伙伴：$text"
    }

    /** 生活助理周六上午：购物清单里还有没买的才提醒。 */
    suspend fun shopWeekly(): String {
        val id = com.hearth.core.data.team.AgentRoster.LIFE
        if (!team.proactiveOn(id)) return "生活助理：主动消息已关"
        val open = shopping.openItems()
        if (open.isEmpty()) return "生活助理：购物清单是空的"
        val today = LocalDate.now(zone)
        val text = "购物清单里还有 ${open.size} 样没买：" + open.take(8).joinToString("、") { it.title } + (if (open.size > 8) " 等" else "") + "。买到了跟我说一声，我帮你勾掉。"
        say("shop:$today", id, "周末买东西", text, "shop")
        return "生活助理：${open.size} 样"
    }

    // ================= 简报 =================
    /** 今天要看的东西：已过价值闸，去重、去过期、去屏蔽类、有出处、最多 7 条。App 的"今天"页实时读它。 */
    suspend fun briefLive(): Pair<String, List<Candidate>> {
        val now = System.currentTimeMillis()
        val cands = ArrayList<Candidate>()
        val horizon = now + 3 * 86_400_000L
        for (m in matters.open(60)) {
            val due = m.dueMillis ?: continue
            if (due > horizon || m.s("mkind") == "diary") continue
            cands += Candidate(
                "matter:${m.id}", m.s("mkind") ?: "other", m.title, m.body.take(80), due, urgent = due < now + 86_400_000L,
                sourceRef = m.sourceRef ?: m.source, recId = m.id, kind = "matter", why = Matters.stageText(Matters.stageFor(due, now, zone, m.s("mkind").orEmpty()), m.s("mkind").orEmpty()),
            )
        }
        val endOfDay = LocalDate.now(zone).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        for (r in knowledge.upcomingReminders(30)) {
            if (r.dueMillis < endOfDay) cands += Candidate("reminder:${r.id}", "reminder", r.title, null, r.dueMillis, r.dueMillis < now, "提醒", r.id, "reminder", Instant.ofEpochMilli(r.dueMillis).atZone(zone).format(hm))
        }
        runCatching { device.get().calendarEvents(1) }.getOrDefault(emptyList()).forEach { e ->
            cands += Candidate("cal:${e.title}:${e.startMillis}", "calendar", e.title, e.location, e.startMillis, false, "日历", null, "event", Instant.ofEpochMilli(e.startMillis).atZone(zone).format(hm))
        }
        for (p in records.list("plan", "active", 20)) {
            val due = p.dueMillis ?: continue
            if (due <= horizon) cands += Candidate("plan:${p.id}:${due / 86_400_000L}", "plan", planner.parseMilestones(p).firstOrNull { !it.done }?.title ?: p.title, p.title, due, due < now, "计划：${p.title}", p.id, "matter", "计划里程碑")
        }
        for (i in insights.open(2)) {
            cands += Candidate("insight:${i.id}", i.s("category") ?: "insight", i.title, i.body.take(80), null, false, i.sourceRef ?: "管家", i.id, "insight", "新发现")
        }
        val pending = records.count("pending", "pending")
        if (pending > 0) cands += Candidate("pending:$pending", "pending", "$pending 件事等你确认", null, null, false, "待确认", null, "matter", "管家想做但需要你点头")
        val kept = gate.brief(cands, now)
        val urgent = kept.count { it.urgent }
        val headline = when {
            kept.isEmpty() -> "今天没有需要你操心的事"
            urgent > 0 -> "今天 ${kept.size} 件事，$urgent 件比较急"
            else -> "今天 ${kept.size} 件事"
        }
        return headline to kept
    }

    suspend fun morningBrief(): String {
        val (headline, items) = briefLive()
        records.upsert(
            Rec(
                "briefing-latest", "briefing", "done", headline,
                items.joinToString("\n") { "· ${it.title}" }, source = "agent",
                data = JsonObject(mapOf("count" to JsonPrimitive(items.size))),
            ),
        )
        if (items.isEmpty()) return "简报：没有值得推送的内容，保持安静"
        val body = items.take(3).joinToString("；") { it.title }
        val full = headline + "\n" + items.take(7).joinToString("\n") { "· ${it.title}" }
        val sent = push(Candidate("brief:${LocalDate.now(zone)}", "brief", headline, body, urgent = false), body, deliverText = full)
        // 大总管的会话里放完整的晨报（通知里只放前 3 件）
        if (!sent && team.proactiveOn(com.hearth.core.data.team.AgentRoster.CHIEF)) runCatching { team.deliverOnce("brief:${LocalDate.now(zone)}", com.hearth.core.data.team.AgentRoster.CHIEF, full) }
        return "简报：$headline（${if (sent) "已推送" else "未推送"}）"
    }

    // ================= 晚间复盘 + 日记行动 =================
    suspend fun eveningReview(): String {
        val today = LocalDate.now(zone)
        val start = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val doneToday = records.list("matter", "done", 100).filter { it.updatedAt >= start && it.s("mkind") != "diary" }
        val tomorrowEnd = today.plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()
        // 「明天前还有」只数最近一周内到期的，过期很久的不算（同 Today 的 STALE_DAYS）
        val left = matters.open(60).filter { it.dueMillis != null && it.dueMillis!! < tomorrowEnd && it.dueMillis!! > start - 7 * 86_400_000L && it.s("mkind") != "diary" }
        val newDiary = diaryToMatters(today.toString())
        val closed = closeDiaryItems()
        // 今天新记下的（事项、档案、账）和接下来 7 天要到期的：没办完事的日子也有话可说，而且都是数得出来的事实
        val newMatters = records.list("matter", null, 100, sinceCreated = start).filter { it.s("mkind") != "diary" }
        val newFacts = records.list("fact", "active", 50, sinceCreated = start)
        val spentToday = tools.txnRows().filter { it.dir == "out" && it.atMillis >= start }
        val weekEnd = today.plusDays(8).atStartOfDay(zone).toInstant().toEpochMilli()
        val upcoming = (matters.open(80).filter { it.dueMillis != null && it.dueMillis!! in tomorrowEnd until weekEnd && it.s("mkind") != "diary" } +
            records.list("fact", "active", 200).filter { it.dueMillis != null && it.dueMillis!! in start until weekEnd })
            .sortedBy { it.dueMillis }.distinctBy { it.title }
        val body = buildString {
            // 一件没办完时不以「今天办完 0 件」开头（真机 20261031：复盘只有这一句）
            if (doneToday.isNotEmpty()) append("今天办完 ${doneToday.size} 件：").append(doneToday.take(3).joinToString("、") { briefTitle(it.title) }).append("。")
            if (newMatters.isNotEmpty()) append("\n新记下 ${newMatters.size} 件要办的：").append(newMatters.take(3).joinToString("、") { briefTitle(it.title) }).append("。")
            if (newFacts.isNotEmpty()) append("\n存进档案：").append(newFacts.take(3).joinToString("、") { briefTitle(it.title, 16) }).append("。")
            if (spentToday.isNotEmpty()) append("\n今天记账 ${spentToday.size} 笔，共 ${SpendingMath.yuan(spentToday.sumOf { it.amountCents })} 元。")
            if (left.isNotEmpty()) append("\n明天前还有 ${left.size} 件：").append(left.take(3).joinToString("、") { briefTitle(it.title) }).append("。")
            if (upcoming.isNotEmpty()) append("\n未来 7 天到期：").append(upcoming.take(3).joinToString("、") { "${briefTitle(it.title)}（${Instant.ofEpochMilli(it.dueMillis!!).atZone(zone).monthValue}月${Instant.ofEpochMilli(it.dueMillis!!).atZone(zone).dayOfMonth}日）" }).append("。")
            if (newDiary.isNotEmpty()) append("\n日记里你写到想做：").append(newDiary.joinToString("；") { briefTitle(it, 16) }).append("，我已记成待办。")
            if (closed > 0) append("\n另外 $closed 件日记里的打算已经做成了。")
            if (isBlank()) append("今天没有新记下、也没有办完的事；明天前也没有要到期的。")
        }.trim()
        records.upsert(Rec("review-day-$today", "review", "done", "今日复盘 $today", body, source = "agent", data = JsonObject(mapOf("period" to JsonPrimitive(today.toString()), "rkind" to JsonPrimitive("daily")))))
        val worth = left.isNotEmpty() || newDiary.isNotEmpty()
        if (worth) say("evening:$today", com.hearth.core.data.team.AgentRoster.CHIEF, "今日复盘", body, "review")
        return "晚间复盘：办完 ${doneToday.size}，剩余 ${left.size}，日记新增 ${newDiary.size}，核销 $closed"
    }

    /** 今天的日记里"想做的事" → 事务（mkind=diary，次日晚 8 点为期，V2 的分子分母）。 */
    private suspend fun diaryToMatters(date: String): List<String> {
        val texts = knowledge.bySource("journal").filter { it.date == date }.map { it.text }
        val out = ArrayList<String>()
        for (t in texts) for (f in DiaryActions.extract(t)) {
            val due = LocalDate.parse(date).plusDays(1).atTime(20, 0).atZone(zone).toInstant().toEpochMilli()
            val rec = Rec(
                UUID.randomUUID().toString(), "matter", "open", "日记里的打算：${f.text.take(30)}", f.text, due, source = "journal", sourceRef = "日记 $date",
                dedupe = "diary:" + f.text.hashCode(), data = JsonObject(mapOf("mkind" to JsonPrimitive("diary"), "stage" to JsonPrimitive(0))),
            )
            if (records.put(rec)) out += f.text
        }
        return out
    }

    private suspend fun closeDiaryItems(): Int {
        val open = records.list("matter", "open", 100).filter { it.s("mkind") == "diary" }
        if (open.isEmpty()) return 0
        val later = knowledge.bySource("journal").filter { it.date >= LocalDate.now(zone).minusDays(1).toString() }.map { it.text } +
            records.list("matter", "done", 50).map { it.title }
        var n = 0
        for (m in open) if (DiaryActions.closed(m.body, later)) { matters.setStatus(m.id, "done"); n++ }
        return n
    }

    // ================= 周复盘 =================
    suspend fun weeklyReview(): String {
        val now = System.currentTimeMillis()
        val weekAgo = now - 7 * 86_400_000L
        val done = records.list("matter", "done", 300).count { it.updatedAt >= weekAgo && it.s("mkind") != "diary" }
        val snap = metrics.snapshot(now)
        metrics.saveDaily(snap)
        val plans = records.list("plan", "active", 20).joinToString("；") { p ->
            val ms = planner.parseMilestones(p); "${briefTitle(p.title)} ${ms.count { it.done }}/${ms.size}"
        }
        // 第一行是「这周替你做了什么」（推送只显示第一行）
        val fired = knowledge.reminders().count { it.dueMillis in weekAgo..now && it.status != "cancelled" }
        val value = metrics.week(now, fired)
        val facts = buildString {
            append(value.line()).append("\n")
            append("本周办完 $done 件事；近 30 天错过截止 ${snap.v1Missed}/${snap.v1Total}。\n")
            append(tools.spendingText(7)).append("\n")
            if (plans.isNotEmpty()) append("计划进度：$plans。\n")
            snap.v2Rate?.let { append("日记里想做的事，办成了 ${(it * 100).toInt()}%。\n") }
        }.trim()
        val note = if (brain.available()) runCatching {
            brain.complete(
                "你是家庭管家。根据下面这周的数据，写 2 到 3 句观察和一条下周最该做的建议。不要编造数据里没有的数字，不要客套。",
                facts, maxTokens = 220, background = true,
            )
        }.getOrNull().orEmpty() else ""
        val body = if (note.isBlank()) facts else "$facts\n\n$note"
        val week = LocalDate.now(zone).let { "${it.year}-W${it.get(java.time.temporal.IsoFields.WEEK_OF_WEEK_BASED_YEAR)}" }
        records.upsert(Rec("review-week-$week", "review", "done", "每周复盘 $week", body, source = "agent", data = JsonObject(mapOf("period" to JsonPrimitive(week), "rkind" to JsonPrimitive("weekly")))))
        say("weekly:$week", com.hearth.core.data.team.AgentRoster.CHIEF, "每周复盘", body.take(600), "review")
        return "周复盘：已生成（${if (note.isBlank()) "规则版" else "含大脑点评"}）"
    }

    // ================= 月复盘 =================
    /** 每月 1 号复盘上个月（复盘页承诺的）；force = 主人在复盘页点「本月」，复盘最近 30 天。 */
    /**
     * 月复盘（U3）：数字由 [MonthlyReview] 从账本、事项、提醒算；大脑只写一句 ≤ 30 字的结论，过 [MonthlyReview.checkSentence]
     * （单句、不客套、每个数字都得是算出来的），不过就用规则句。句子和数字指纹（statsKey）一起存进 rec，
     * Today 的月度卡只在数字没变时用这句。非 force：每月 1–7 日都可补跑（1 号关机也不漏），本期已生成就跳过。
     */
    suspend fun monthlyReview(force: Boolean = false): String {
        val today = LocalDate.now(zone)
        val now = System.currentTimeMillis()
        if (!force && today.dayOfMonth > 7) return "月复盘：不在每月 1–7 日，跳过"
        val ym = java.time.YearMonth.from(today).minusMonths(1)
        val period = if (force) today.toString().take(7) else ym.toString()
        // 只认自动生成的那份：复盘页上手动点过「本月」（近 30 天）不能挡住 1 号的正式月复盘
        if (!force && records.get("review-month-$period")?.s("auto") == "true") return "月复盘：$period 已生成，跳过"
        val (from, to) = if (force) (now - 30 * 86_400_000L) to now else MonthlyReview.window(ym, zone)
        // 环比窗口与 Today 月度卡（CardFactory.lastMonthReview）同一口径，statsKey 才对得上
        val prevFrom = if (force) from - (to - from) else MonthlyReview.window(ym.minusMonths(1), zone).first
        val stats = MonthlyReview.compute(
            if (force) "近30天" else period, from, to, prevFrom, tools.txnRows(), records.list("matter", "done", 500), knowledge.reminders().map { it.createdAt },
        )
        val snap = metrics.snapshot(now)
        val goals = records.list("goal", "active", 20)
        val plans = records.list("plan", "active", 20).joinToString("；") { p ->
            val ms = planner.parseMilestones(p); "${briefTitle(p.title)} ${ms.count { it.done }}/${ms.size}"
        }
        val facts = buildString {
            append(MonthlyReview.promptFacts(stats)).append("\n")
            append("近 30 天错过截止 ${snap.v1Missed}/${snap.v1Total}。\n")
            if (goals.isNotEmpty()) append("进行中的目标 ${goals.size} 个：").append(goals.take(3).joinToString("、") { briefTitle(it.title) }).append("。\n")
            if (plans.isNotEmpty()) append("计划进度：$plans。\n")
        }.trim()
        val brainSentence = if (brain.available()) runCatching {
            MonthlyReview.checkSentence(
                brain.complete(
                    "你是家庭管家。根据下面这个月的数字，只写一句不超过 30 个字的结论（这个月最值得主人知道的一件事）。" +
                        "数字只能用下面给出的，不许自己算新数字；不客套、不用「您」、不反问、不要英文；只输出这一句话。",
                    MonthlyReview.promptFacts(stats), maxTokens = 80, background = true,
                ),
                stats,
            )
        }.getOrNull() else null
        val sentence = brainSentence ?: MonthlyReview.ruleSentence(stats)
        val origin = if (brainSentence != null) "brain" else "rule"
        val body = "$facts\n\n$sentence"
        records.upsert(Rec("review-month-$period", "review", "done", "每月复盘 $period", body, source = "agent", data = JsonObject(mapOf(
            "period" to JsonPrimitive(period), "rkind" to JsonPrimitive("monthly"),
            "statsKey" to JsonPrimitive(stats.key()), "sentence" to JsonPrimitive(sentence), "sentenceOrigin" to JsonPrimitive(origin), "auto" to JsonPrimitive(if (force) "false" else "true"),
        ))))
        if (!force) push(Candidate("monthly:$period", "review", "每月复盘", sentence, urgent = false), sentence)
        return "月复盘：已生成（${if (origin == "brain") "大脑一句" else "规则句"}）"
    }

    // ================= 截止阶梯 =================
    suspend fun deadlineScan(): String {
        val now = System.currentTimeMillis()
        var moved = 0
        var pushed = 0
        for (m in matters.open(100)) {
            val due = m.dueMillis ?: continue
            if (m.s("mkind") == "diary") continue
            matters.ensureReminder(m)
            val mk = m.s("mkind").orEmpty()
            val stage = Matters.stageFor(due, now, zone, mk)
            val cur = (m.l("stage") ?: 0L).toInt()
            if (stage <= cur) continue
            matters.setStage(m.id, stage)
            moved++
            if (stage >= 2) {
                val timeText = Instant.ofEpochMilli(due).atZone(zone).format(md)
                if (push(Candidate("deadline:${m.id}:$stage", m.s("mkind") ?: "other", "${Matters.stageText(stage, mk)}：${m.title}", timeText, due, urgent = stage >= 3, sourceRef = m.sourceRef, recId = m.id), "$timeText · ${m.title}")) pushed++
            }
        }
        return "截止扫描：推进 $moved 件，推送 $pushed 条"
    }

    // ================= 洞察探测 =================
    suspend fun insightScan(): String {
        val now = System.currentTimeMillis()
        var found = 0
        // 1. 某类花销异常
        val rows = tools.txnRows()
        for (cat in rows.filter { it.dir == "out" }.map { it.category }.distinct()) {
            val (week, avg) = SpendingMath.weekVsAverage(rows, cat, now)
            val abnormal = week >= 20_000 && (avg > 0 && week > avg * 3 / 2 || avg == 0L && week >= 50_000)
            if (abnormal) {
                val r = insights.add(
                    "spending_anomaly", "spending:$cat", "「$cat」这周花得比平时多",
                    "近 7 天 ${SpendingMath.yuan(week)} 元，此前每周平均 ${SpendingMath.yuan(avg)} 元。",
                    listOf("账单记录" to "近 5 周 $cat 支出"),
                    listOf(InsightBtn("看看花在哪", "ask", prompt = "帮我看看最近一周「$cat」的支出花在哪了，有没有可以省的"), InsightBtn("放进预算", "ask", prompt = "我想给「$cat」设个每周预算，你建议多少？")),
                    impact = 0.6, urgency = 0.4, confidence = 0.9, dedupeExtra = cat,
                )
                if (r != null) found++
            }
        }
        // 1b. 周期扣费（会员、订阅、保费）：每月提醒一次合计，三天内要扣的单独提醒（生活打磨 P1 · 钱）
        val subs = SpendingMath.recurring(rows, now)
        if (subs.isNotEmpty()) {
            val monthly = subs.sumOf { it.monthlyCents }
            val month = LocalDate.now(zone).withDayOfMonth(1).toString()
            if (subs.size >= 2 && monthly >= 3_000) {
                insights.add(
                    "subscriptions", "spending", "每月固定扣 ${SpendingMath.yuan(monthly)} 元（${subs.size} 项）",
                    subs.take(5).joinToString("；") { "${it.merchant} ${SpendingMath.yuan(it.cents)} 元/${if (it.period == "month") "月" else "年"}" },
                    subs.take(3).map { "账单记录" to "${it.merchant} 已扣 ${it.count} 次" },
                    listOf(InsightBtn("哪些可以停", "ask", prompt = "我每个月固定扣费的会员和订阅有哪些？帮我看看哪些可以停掉")),
                    impact = 0.5, urgency = 0.3, confidence = 0.85, dayKey = month,
                )?.let { found++ }
            }
            for (s in subs.filter { it.nextMillis - now in 0..3 * 86_400_000L }) {
                insights.add(
                    "renewal_soon", "spending", "${s.merchant} 约 ${Instant.ofEpochMilli(s.nextMillis).atZone(zone).format(md)} 再扣 ${SpendingMath.yuan(s.cents)} 元",
                    "按以往每${if (s.period == "month") "月" else "年"}一次推算（已扣 ${s.count} 次）。不用了就在这之前取消。",
                    listOf("账单记录" to "${s.merchant} 上次扣款 ${SpendingMath.dayStr(s.lastMillis, zone)}"),
                    emptyList(), impact = 0.4, urgency = 0.6, confidence = 0.75, dayKey = SpendingMath.dayStr(s.nextMillis, zone), dedupeExtra = s.merchant,
                )?.let { found++ }
            }
        }
        // 1c. 大额单笔：不常见的一大笔，请主人看一眼（可能是误扣或盗刷）
        for (r in SpendingMath.largeCharges(rows, now)) {
            insights.add(
                "large_charge", "spending", "一笔 ${SpendingMath.yuan(r.amountCents)} 元的支出：${r.merchant.take(12)}",
                "比这一类平时的单笔大很多。是你自己花的就不用管；不认识的话尽快联系银行。",
                listOf("账单记录" to "${SpendingMath.dayStr(r.atMillis, zone)} ${r.merchant}"),
                emptyList(), impact = 0.7, urgency = 0.7, confidence = 0.8, dedupeExtra = r.dedupe,
            )?.let { found++ }
        }
        // 1d. 日程撞车：接下来 3 天日历上时间重叠的两件事（生活打磨 P1 · 时间）
        val events = runCatching { device.get().calendarEvents(3) }.getOrDefault(emptyList())
        for ((x, y) in CalendarConflicts.pairs(events).take(3)) {
            val f = { e: CalEvent -> Instant.ofEpochMilli(e.startMillis).atZone(zone).format(md) }
            insights.add(
                "calendar_clash", "calendar", "「${x.title.take(10)}」和「${y.title.take(10)}」时间撞了",
                "${f(x)} 和 ${f(y)} 有重叠，要调一个吗？",
                listOf("日历" to "${x.title} / ${y.title}"),
                listOf(InsightBtn("帮我想想怎么调", "ask", prompt = "「${x.title}」（${f(x)}）和「${y.title}」（${f(y)}）时间冲突了，帮我想想怎么调")),
                impact = 0.6, urgency = 0.7, confidence = 0.9, dayKey = SpendingMath.dayStr(x.startMillis, zone), dedupeExtra = "${x.title}|${y.title}",
            )?.let { found++ }
        }
        // 2. 一周内要缴的钱合计
        val bills = matters.open(100).filter { it.s("mkind") == "bill" && it.dueMillis != null && it.dueMillis!! < now + 7 * 86_400_000L }
        val billSum = bills.sumOf { it.amountCents ?: 0L }
        if (bills.size >= 2 && billSum >= 100_000) {
            insights.add(
                "bill_total", "bill", "一周内要缴 ${SpendingMath.yuan(billSum)} 元",
                bills.take(4).joinToString("；") { it.title.removePrefix("缴费：") }, bills.take(3).map { (it.sourceRef ?: it.source) to it.title },
                listOf(InsightBtn("看事项", "open", target = "matter")), impact = 0.7, urgency = 0.7, confidence = 0.9, dayKey = LocalDate.now(zone).toString(),
            )?.let { found++ }
        }
        // 3. 计划卡住：下一个里程碑逾期 2 天以上
        for (p in records.list("plan", "active", 20)) {
            val due = p.dueMillis ?: continue
            // 卡住 2~7 天提醒；更久的不再每天出一张（真机 20261031：卡住 12 天的计划天天上首页，主人嫌烦）。
            // 计划本身还在 Today 的进度卡里，点「调整计划」随时能改
            if (now - due > 2 * 86_400_000L && now - due <= 7 * 86_400_000L) {
                val next = planner.parseMilestones(p).firstOrNull { !it.done }?.title ?: continue
                insights.add(
                    "plan_stall", "plan", "「${TodayCards.clip(p.title, 16)}」卡住了", "下一步「$next」已经超期 ${(now - due) / 86_400_000L} 天。",
                    listOf("计划里程碑" to "${p.title}：$next"),
                    listOf(InsightBtn("调整计划", "ask", prompt = "我的计划「${p.title}」卡在「$next」了，帮我调整一下时间和步骤"), InsightBtn("这步做完了", "tool", "plan_progress", JsonObject(mapOf("plan_id" to JsonPrimitive(p.id.take(8)), "index" to JsonPrimitive((planner.parseMilestones(p).indexOfFirst { !it.done } + 1).toString()))))),
                    impact = 0.6, urgency = 0.6, confidence = 0.85, dedupeExtra = p.id,
                )?.let { found++ }
            }
        }
        // 4. 重点目标还没有计划
        val planned = records.list("plan", null, 100).mapNotNull { it.s("goalId") }.toSet()
        for (g in records.list("goal", "active", 20).filter { it.s("tier") == "focus" && it.id !in planned }) {
            insights.add(
                "goal_noplan", "goal", "目标「${TodayCards.clip(g.title, 16)}」还没有计划", "重点目标没有拆成步骤，容易一直停在想法上。", listOf("目标" to g.title),
                listOf(InsightBtn("帮我拆成步骤", "tool", "plan_create", JsonObject(mapOf("title" to JsonPrimitive(g.title), "goal_id" to JsonPrimitive(g.id.take(8)))))),
                impact = 0.7, urgency = 0.3, confidence = 0.9, dedupeExtra = g.id,
            )?.let { found++ }
        }
        // 5. 日记里的打算堆着没动
        val stale = records.list("matter", "open", 100).filter { it.s("mkind") == "diary" && now - it.createdAt > 3 * 86_400_000L }
        if (stale.size >= 3) {
            insights.add(
                "diary_stale", "diary", "日记里有 ${stale.size} 件想做的事还没动", stale.take(3).joinToString("；") { it.body.take(14) },
                stale.take(3).map { (it.sourceRef ?: "日记") to it.body.take(30) },
                listOf(InsightBtn("挑一件今天做", "ask", prompt = "我日记里想做但还没做的事有：" + stale.take(5).joinToString("；") { it.body } + "。帮我排个先后，今天只做一件"), InsightBtn("都不做了", "open", target = "matter")),
                impact = 0.6, urgency = 0.3, confidence = 0.8,
            )?.let { found++ }
        }
        // 6. 明后天有预约，提醒准备
        for (a in matters.open(60).filter { it.s("mkind") == "appointment" && it.dueMillis != null && it.dueMillis!! in now..(now + 2 * 86_400_000L) }) {
            insights.add(
                "appointment_prep", "appointment", "快到了：${a.title.removePrefix("预约：").take(20)}", "需要带什么、提前做什么，要不要我列个清单？",
                listOf((a.sourceRef ?: a.source) to a.title), listOf(InsightBtn("列准备清单", "ask", prompt = "我有个预约：${a.title}，帮我列个准备清单")),
                impact = 0.5, urgency = 0.8, confidence = 0.8, dedupeExtra = a.id,
            )?.let { found++ }
        }
        // 紧急的洞察推送一次
        for (i in insights.open(5)) {
            val urgency = (i.data["urgency"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 0.0
            // 诈骗提醒算紧急：不等免打扰结束、不占每天的推送名额（晚一点主人可能已经转账了）
            if (urgency > 0.75) push(Candidate("insight:${i.id}", i.s("category") ?: "insight", i.title, i.body, urgent = i.s("category") == "fraud"), i.body)
        }
        return "洞察扫描：新发现 $found 条"
    }

    // ================= 抽取队列 / 记忆提炼 =================
    suspend fun extractQueue(): String {
        val q = records.list("queue", "open", 30).filter { it.s("type") == "extract" }.take(5)
        if (q.isEmpty()) return "抽取：队列为空"
        if (!brain.available()) return "抽取：大脑不可用，推迟"
        if (!brain.heavyBackgroundOk()) return "抽取：本机模型等充电时再做，推迟"
        if (!brain.privateAllowed()) return "抽取：云端大脑未获准读取短信原文，只用规则抽取"
        var made = 0
        for (r in q) {
            val j = runCatching {
                brain.completeJson(
                    "判断下面这条消息有没有需要主人跟进的事（交钱、取东西、预约、交材料、开会）。" +
                        "格式：{\"actionable\":true/false,\"kind\":\"parcel|bill|appointment|school|other\",\"title\":\"一句话\",\"due\":\"YYYY-MM-DD HH:mm 或空\",\"amountYuan\":数字或0}。营销广告一律 false。",
                    InjectionGuard.fence(r.source, r.body.take(500)), maxTokens = 160, background = true, privateData = true,
                )
            }.getOrNull()
            if (j == null) { records.update(r.id) { it.copy(status = "failed") }; continue }
            val act = (j["actionable"] as? JsonPrimitive)?.contentOrNull == "true"
            val title = (j["title"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.length >= 2 }
            if (act && title != null) {
                val due = tools.parseWhen((j["due"] as? JsonPrimitive)?.contentOrNull, zone)
                val cents = ((j["amountYuan"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 0.0).let { Math.round(it * 100) }.takeIf { it > 0 }
                matters.add(title, due, (j["kind"] as? JsonPrimitive)?.contentOrNull ?: "other", r.body.take(100), r.source, r.sourceRef ?: r.body.take(60), amountCents = cents)
                made++
            }
            records.update(r.id) { it.copy(status = "done") }
        }
        return "抽取：处理 ${q.size} 条，新增事项 $made"
    }

    suspend fun distillMemory(): String {
        if (!brain.available()) return "记忆提炼：大脑不可用"
        if (!brain.heavyBackgroundOk()) return "记忆提炼：本机模型等充电时再做，推迟"
        if (!brain.privateAllowed()) return "记忆提炼：云端大脑未获准读取日记"
        // 依据：日记 + 主人让记住的笔记 + 档案（没写日记的人也能慢慢被了解）
        val journal = knowledge.bySource("journal").sortedByDescending { it.date }.take(20).map { "${it.date} 日记：${it.text.take(200)}" }
        val notes = knowledge.bySource("note").sortedByDescending { it.createdAt }.take(20).map { "${it.date} 笔记：${it.text.take(120)}" }
        val facts = records.list("fact", "active", 30).map { "档案：${it.title}" }
        val texts = (journal + notes + facts).joinToString("\n")
        if (texts.length < 120) return "记忆提炼：资料太少，先不提炼"
        val j = runCatching {
            brain.completeJson(
                "从主人的日记、笔记和档案里提炼稳定的偏好、习惯或家庭情况，最多 5 条，每条是一句事实，必须在资料里有依据，不要推测。" +
                    "格式：{\"traits\":[{\"key\":\"短名\",\"value\":\"一句话\"}]}",
                texts.take(3000), maxTokens = 400, background = true, privateData = true,
            )
        }.getOrNull() ?: return "记忆提炼：这次没有产出"
        var n = 0
        (j["traits"] as? JsonArray)?.forEach { e ->
            val o = e as? JsonObject ?: return@forEach
            val key = (o["key"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
            val v = (o["value"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
            if (records.put(Rec(UUID.randomUUID().toString(), "trait", "inferred", "$key：$v", source = "journal", sourceRef = "日记、笔记与档案", dedupe = "trait:$key", data = JsonObject(mapOf("key" to JsonPrimitive(key), "value" to JsonPrimitive(v)))))) n++
        }
        return "记忆提炼：新增 $n 条（在「管家眼中的我」里可以改）"
    }

    suspend fun valueReview(): String {
        val s = metrics.snapshot()
        metrics.saveDaily(s)
        return "价值复核：错过截止 ${s.v1Missed}/${s.v1Total}，日记行动率 ${s.v2Rate?.let { "${(it * 100).toInt()}%" } ?: "暂无"}，无用占比 ${s.v3Ratio?.let { "${(it * 100).toInt()}%" } ?: "暂无"}"
    }

    /** V2 基线：用已有日记回算"想做的事 → 后来做成"的比例，只写一次。 */
    suspend fun baselineFromJournal(): String {
        if (metrics.baseline("v2") != null) return "基线已存在"
        val js = knowledge.bySource("journal").sortedBy { it.date }
        if (js.size < 10) return "日记不足 10 篇，暂不能算基线"
        var total = 0
        var done = 0
        js.forEachIndexed { i, c ->
            val later = js.drop(i + 1).take(7).map { it.text }
            for (f in DiaryActions.extract(c.text)) { total++; if (DiaryActions.closed(f.text, later)) done++ }
        }
        if (total == 0) return "日记里没找到明确的打算"
        val rate = done.toDouble() / total
        metrics.setBaseline("v2", rate, "日记 ${js.size} 篇，打算 $total 条，7 天内有记录做成 $done 条（回溯估计，仅作对比基线）")
        return "V2 基线：${(rate * 100).toInt()}%（$done/$total）"
    }

    // ================= 相册 / 邮件 / 家里 =================
    suspend fun albumScan(): String {
        val s = prefs.current()
        if (!s.albumScan) return "相册扫描：未开启"
        val items = media.get().albumScan(s.albumDays)
        var m = 0
        var t = 0
        items.forEach { ingestor.ingest(it).let { r -> m += r.matters; t += r.txns } }
        return "相册扫描：${items.size} 张有文字，新增事项 $m、收支 $t"
    }

    suspend fun mailPoll(): String {
        val s = prefs.current()
        if (s.mailHost.isBlank() || s.mailUser.isBlank() || !s.mailHasPass) return "邮件：未配置"
        val pass = prefs.mailPassEncrypted()?.let(cipher::decrypt) ?: return "邮件：授权码读取失败，请重新填写"
        com.hearth.core.network.EgressGuard.allow(s.mailHost)
        val since = ((System.currentTimeMillis() - prefs.lastRun("mailPoll")) / 86_400_000L).toInt().coerceIn(1, 7)
        val msgs = runCatching { Imap(s.mailHost, s.mailUser, pass).use { it.connect(); it.recent(since, 20) } }
            .getOrElse { return "邮件：${it.message ?: "连接失败"}" }
        var m = 0
        msgs.forEach { msg ->
            m += ingestor.ingest(RawItem("mail", msg.from.take(40), "${msg.subject}\n${msg.text}", msg.atMillis ?: System.currentTimeMillis(), msg.subject)).matters
        }
        prefs.markRun("mailPoll")
        return "邮件：读到 ${msgs.size} 封，新增事项 $m"
    }

    suspend fun homeSync(): String {
        val up = home.syncUp()
        val down = home.pullOutbox(insights)
        // 家庭枢纽（拓扑 C）：副本、审计摘要、加密备份；连不上就跳过，不影响手机
        val hubReport = runCatching { hub.sync() }.getOrElse { "家庭枢纽：${it.message}" }
        return "同步家里：上行 $up 条，取回建议 $down 条；$hubReport"
    }

    // ================= 交代的事 =================
    suspend fun runTasks(): String {
        // 上次被打断的（运行中超过 10 分钟）重新排队
        records.list("task", "running", 20).filter { System.currentTimeMillis() - it.updatedAt > 600_000L }.forEach { t -> records.update(t.id) { it.copy(status = "queued") } }
        val queued = records.list("task", "queued", 5, order = "created_at ASC")
        var ok = 0
        for (t in queued) {
            records.update(t.id) { it.copy(status = "running") }
            val r = runCatching { agent.get().oneShot(t.body.ifBlank { t.title }, emptyList(), conversationId = t.s("conversationId")) }
            r.onSuccess { out ->
                records.update(t.id) { it.copy(status = "done").withData("result" to JsonPrimitive(out.take(4000)), "finishedAt" to JsonPrimitive(Instant.now().toString())) }
                notifier.notify("task:${t.id}", "办好了：${t.title.take(20)}", out.take(100))
                ok++
            }.onFailure { e ->
                records.update(t.id) { it.copy(status = "failed").withData("error" to JsonPrimitive(e.message ?: "失败")) }
            }
        }
        return "交代的事：办完 $ok/${queued.size}"
    }

    // ================= 清理 =================
    suspend fun cleanup(): String {
        val now = System.currentTimeMillis()
        records.purge("audit", now - 90 * 86_400_000L)
        records.purge("push", now - 30 * 86_400_000L)
        records.purge("feedback", now - 180 * 86_400_000L)
        records.list("queue", "done", 200).filter { now - it.updatedAt > 14 * 86_400_000L }.forEach { records.delete(it.id) }
        records.list("pending", "pending", 100).filter { (it.dueMillis ?: Long.MAX_VALUE) < now }.forEach { p -> records.update(p.id) { it.copy(status = "expired") } }
        records.list("upq", "sent", 500).filter { now - it.updatedAt > 3 * 86_400_000L }.forEach { records.delete(it.id) }
        val fixed = runCatching { repair() }.getOrDefault("")
        return "清理完成 $fixed".trim()
    }

    /**
     * 数据修复（2026-10-31 体验迭代）：旧版本留下的问题，新规则只能防以后，已有的要在这里收拾。每晚清理时跑一次，幂等。
     * - 同一件事的多张发现卡（如「卡住了」超期 11 天、12 天各一张）：只留最新的
     * - 重复事项（标题大半相同、截止同一天）：留最早记的那条，其余标「不用办」并取消提醒
     * - 短信抽出的缴费待办：用现在的规则再判一次，已经不算待缴的（如话费缴费回执）标「不用办」
     * 都只改状态、不删记录，误判了还能在「任务」里找回。
     */
    suspend fun repair(): String {
        var cards = 0
        records.list("insight", "open", 300).filter { (it.dedupe ?: "").count { c -> c == ':' } >= 2 }
            .groupBy { r -> r.s("detector") + "|" + r.dedupe!!.substringAfterLast(':') }
            .filterKeys { !it.endsWith("|") }
            .values.forEach { g -> g.sortedByDescending { it.createdAt }.drop(1).forEach { old -> records.update(old.id) { it.copy(status = "expired") }; cards++ } }
        // 发现卡讲的是「这几天」的事：一周前出的还没处理，多半已经过时（如已更正的 1120 元误记），收起
        val weekAgo = System.currentTimeMillis() - 7 * 86_400_000L
        // 计划卡住超过 7 天的「卡住了」卡也收起（规则同 insightScan）
        records.list("insight", "open", 300).filter { it.s("detector") == "plan_stall" && Regex("超期 (\\d+) 天").find(it.body)?.groupValues?.get(1)?.toIntOrNull()?.let { d -> d > 7 } == true }
            .forEach { old -> records.update(old.id) { it.copy(status = "expired") }; cards++ }
        records.list("insight", "open", 300).filter { it.createdAt < weekAgo && it.s("detector") != "fraud" }.forEach { old -> records.update(old.id) { it.copy(status = "expired") }; cards++ }
        val zone = ZoneId.systemDefault()
        fun day(m: Long?) = m?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
        var dups = 0
        val open = matters.open(300).filter { it.s("mkind") != "diary" }.sortedBy { it.createdAt }
        val gone = HashSet<String>()
        for ((i, a) in open.withIndex()) {
            if (a.id in gone) continue
            for (b in open.drop(i + 1)) {
                if (b.id in gone || day(a.dueMillis) != day(b.dueMillis) || !MatterSimilarity.same(a.title, b.title)) continue
                matters.setStatus(b.id, "dismissed"); gone += b.id; dups++
            }
        }
        var bills = 0
        val nowZ = java.time.ZonedDateTime.now(zone)
        for (m in matters.open(300).filter { it.s("mkind") == "bill" && it.source == "sms" && it.id !in gone }) {
            val text = m.body
            if (text.isBlank()) continue
            if (Extractors.extract(text, "sms", null, nowZ).none { it.mkind == "bill" }) { matters.setStatus(m.id, "dismissed"); bills++ }
        }
        return "修复：重复卡片 $cards、重复事项 $dups、不再算待缴的账单 $bills"
    }

    @Suppress("unused")
    private suspend fun unused() = cards.today()
}

/**
 * 复盘、周报里列标题：太长就截断加「…」，不留半个括号、冒号、逗号
 * （真机 20261101：「10天收敛计划（大、学校通知：明天早上通知我妈，」）。
 */
internal fun briefTitle(title: String, max: Int = 14): String {
    val t = title.trim().trimEnd('，', ',', '、', '；', ';', '。', '：', ':', ' ')
    if (t.length <= max) return t
    return t.take(max - 1).trimEnd('（', '(', '「', '《', '【', '：', ':', '，', ',', '、', ' ') + "…"
}
