package com.hearth.core.data.brain

import com.hearth.core.data.knowledge.Chunk
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * Today 页的规则卡（V3 3.8）：每类一个纯函数，输入本机数据，输出 App 卡片协议的 JSON。
 *
 * 规矩：
 * - 所有数字、日期、剩余天数都在这里由代码算好；模型（3.9 CardWriter）只能改写措辞，不能改数字。
 * - 数据不够就返回 null（不出卡），宁缺毋滥。
 * - 卡上的按钮只用现有动作（open / ask / dismiss），不加新操作（铁律 A）。
 * - 卡片 id 带日期：同一张卡当天收起就不再出现，第二天重新判断。
 */
object TodayCards {
    private const val DAY = 86_400_000L
    private val mdFmt = DateTimeFormatter.ofPattern("M月d日")
    private val hmFmt = DateTimeFormatter.ofPattern("HH:mm")

    /** 卡片类型白名单（3.9/3.10 的模型只能在这些里排序和改写）。 */
    val TYPES = listOf("matters", "parcel", "doc-countdown", "spend-trend", "goal-progress", "week-review", "month-review", "memory-lane", "insight")

    // ---------------- 月度回顾 ----------------

    /**
     * 每月 1–7 日显示上个月：一句结论（模型写、已校验，或规则句）+ 四个数字 + 花得最多的类 + 出处。
     * id 按月份（month-review-2026-10）：这一期里收起了就不再出现。数据全空不出。
     */
    fun monthReview(data: MonthlyReviewData, nowMillis: Long, zone: ZoneId): JsonObject? {
        val s = data.stats
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        if (today.dayOfMonth > 7 || s.isEmpty) return null
        val pct = MonthlyReview.changePct(s)
        val headline = data.sentence?.takeIf { it.isNotBlank() } ?: MonthlyReview.ruleSentence(s)
        return buildJsonObject {
            put("id", "month-review-${s.period}"); put("topic", "month-review")
            putJsonObject("tag") { put("period", "上月"); put("label", "${s.monthLabel}回顾"); put("icon", "calendar") }
            put("tone", "teal"); put("headline", ValueRules.headline(headline, 40))
            putJsonArray("blocks") {
                add(buildJsonObject {
                    put("type", "metrics")
                    putJsonArray("items") {
                        add(buildJsonObject {
                            put("label", "支出"); put("value", "¥${SpendingMath.yuan(s.outCents)}")
                            pct?.let { put("trend", if (kotlin.math.abs(it) < 5) "flat" else if (it > 0) "up" else "down") }
                        })
                        add(buildJsonObject { put("label", "收入"); put("value", "¥${SpendingMath.yuan(s.inCents)}") })
                        add(buildJsonObject { put("label", "办完"); put("value", "${s.doneMatters} 件") })
                        add(buildJsonObject { put("label", "新设提醒"); put("value", "${s.newReminders} 条") })
                    }
                })
                if (s.topCategories.isNotEmpty()) add(buildJsonObject {
                    put("type", "rows")
                    putJsonArray("rows") {
                        s.topCategories.forEach { c -> add(buildJsonObject { put("label", c.category.take(6)); put("text", "${SpendingMath.yuan(c.cents)} 元 · ${c.count} 笔") }) }
                    }
                })
            }
            actions(open("看明细", "money"))
            // 出处只列有数的那几项（「办完 0 件」不是出处）
            evidence(*listOfNotNull(
                "账本 · ${s.monthLabel} ${s.outCount + s.inCount} 笔流水".takeIf { s.outCount + s.inCount > 0 },
                "事项 · 办完 ${s.doneMatters} 件".takeIf { s.doneMatters > 0 },
                "提醒 · 新设 ${s.newReminders} 条".takeIf { s.newReminders > 0 },
            ).toTypedArray())
            put("priority", if (today.dayOfMonth <= 3) 0.6 else 0.5)
            put("status", "active"); put("createdAt", Instant.ofEpochMilli(nowMillis).toString())
        }
    }

    fun cardId(type: String, day: LocalDate) = "$type-$day"
    fun typeOf(cardId: String): String = TYPES.firstOrNull { cardId.startsWith("$it-") } ?: "insight"

    // ---------------- 花销趋势 ----------------

    /** 近 14 天每天的支出柱状 + 近 30 天对比前 30 天。近 30 天少于 5 笔支出不出。 */
    fun spendTrend(rows: List<TxnRow>, nowMillis: Long, zone: ZoneId): JsonObject? {
        val s = SpendingMath.summarize(rows, nowMillis, 30)
        val outCount = rows.count { it.dir == "out" && it.atMillis in (nowMillis - 30 * DAY)..nowMillis }
        if (outCount < 5 || s.outCents <= 0) return null
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val days = (13 downTo 0).map { today.minusDays(it.toLong()) }
        val byDay = rows.filter { it.dir == "out" }.groupBy { Instant.ofEpochMilli(it.atMillis).atZone(zone).toLocalDate() }
        val points = days.map { d -> (byDay[d]?.sumOf { it.amountCents } ?: 0L) / 100.0 }
        val change = s.changeRatio
        val pct = change?.let { Math.round(kotlin.math.abs(it) * 100).toInt() }
        val headline = when {
            change == null -> "近 30 天花了 ${SpendingMath.yuan(s.outCents)} 元"
            pct!! < 5 -> "近 30 天花了 ${SpendingMath.yuan(s.outCents)} 元，和前 30 天差不多"
            change > 0 -> "近 30 天花了 ${SpendingMath.yuan(s.outCents)} 元，比前 30 天多 $pct%"
            else -> "近 30 天花了 ${SpendingMath.yuan(s.outCents)} 元，比前 30 天少 $pct%"
        }
        val top = s.byCategory.firstOrNull()
        val week = points.takeLast(7).sum()
        return card(cardId("spend-trend", today), "spend-trend", "花销", "wallet", if (change != null && change > 0.15) "orange" else "teal", headline, nowMillis) {
            top?.let { put("detail", "花得最多的是${it.category}：${SpendingMath.yuan(it.cents)} 元（${it.count} 笔）") }
            putJsonArray("blocks") {
                add(buildJsonObject {
                    put("type", "trend"); put("caption", "近 14 天每天支出"); put("unit", "元"); put("style", "bar")
                    put("highlight", "近 7 天 ${prettyYuan(week)} 元")
                    putJsonArray("points") { points.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
                    putJsonArray("labels") { days.forEach { add(kotlinx.serialization.json.JsonPrimitive(it.format(mdFmt))) } }
                })
                if (change != null) add(buildJsonObject {
                    put("type", "compare"); put("caption", "和前 30 天比")
                    putJsonObject("left") { put("label", "近 30 天"); put("value", "¥${SpendingMath.yuan(s.outCents)}") }
                    putJsonObject("right") { put("label", "前 30 天"); put("value", "¥${SpendingMath.yuan(s.prevOutCents)}") }
                    val diff = s.outCents - s.prevOutCents
                    put("delta", if (pct!! < 5) "基本持平" else "${if (diff > 0) "多" else "少"} ${SpendingMath.yuan(kotlin.math.abs(diff))} 元（$pct%）")
                    put("direction", if (pct < 5) "flat" else if (diff > 0) "up" else "down")
                })
            }
            actions(open("看明细", "money"))
            evidence("账本 · 近 30 天 $outCount 笔支出")
            put("priority", if (change != null && change > 0.3) 0.62 else 0.45)
        }
    }

    // ---------------- 证件 / 保单倒计时 ----------------

    /** 档案里 90 天内到期（或过期不到 30 天）的，最多 3 条。 */
    fun docCountdown(facts: List<Rec>, nowMillis: Long, zone: ZoneId): JsonObject? {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val soon = facts.filter { it.status == "active" && it.dueMillis != null && it.dueMillis!! in (nowMillis - 30 * DAY)..(nowMillis + 90 * DAY) }
            .sortedBy { it.dueMillis }.take(3)
        if (soon.isEmpty()) return null
        fun daysLeft(f: Rec) = ChronoUnit.DAYS.between(today, Instant.ofEpochMilli(f.dueMillis!!).atZone(zone).toLocalDate()).toInt()
        val first = soon.first()
        val d0 = daysLeft(first)
        val name = shortName(first.title)
        val headline = when {
            soon.size == 1 && d0 < 0 -> "${name}已经过期 ${-d0} 天了"
            soon.size == 1 && d0 == 0 -> "${name}今天到期"
            soon.size == 1 -> "${name}还有 $d0 天到期"
            d0 < 0 -> "${soon.size} 份证件或保单要处理，${name}已过期 ${-d0} 天"
            else -> "${soon.size} 份证件或保单快到期，最近的是${name}（$d0 天）"
        }
        val tone = when { d0 <= 7 -> "red"; d0 <= 30 -> "orange"; else -> "blue" }
        return card(cardId("doc-countdown", today), "doc-countdown", "到期", "clock", tone, headline, nowMillis) {
            putJsonArray("blocks") {
                soon.forEach { f ->
                    val due = Instant.ofEpochMilli(f.dueMillis!!).atZone(zone).toLocalDate()
                    add(buildJsonObject {
                        put("type", "countdown"); put("title", shortName(f.title)); put("days", daysLeft(f)); put("at", due.toString())
                        put("sub", listOfNotNull("到期日 ${due.year}年${due.format(mdFmt)}", f.s("factKind")?.takeIf { it.isNotBlank() }).joinToString(" · "))
                    })
                }
            }
            actions(open("去账本看看", "memory"), ask("${name}快到期了，续办要准备什么？"))
            evidence(*soon.map { "档案 · ${it.title.take(20)}" }.toTypedArray())
            put("priority", when { d0 <= 7 -> 0.9; d0 <= 30 -> 0.7; else -> 0.5 })
        }
    }

    // ---------------- 目标 / 计划进度 ----------------

    /** 最近在推进、还没做完的一个计划：进度条 + 里程碑（有日期画时间轴，没日期画清单）。 */
    fun goalProgress(plans: List<Rec>, milestones: (Rec) -> List<Planner.Milestone>, nowMillis: Long, zone: ZoneId): JsonObject? {
        val p = plans.filter { it.status == "active" }.mapNotNull { pl -> milestones(pl).takeIf { it.isNotEmpty() && it.any { m -> !m.done } }?.let { pl to it } }
            .maxByOrNull { it.first.updatedAt } ?: return null
        val (plan, ms) = p
        val done = ms.count { it.done }
        val next = ms.first { !it.done }
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val nextDue = next.dueMillis?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
        // 标题 ≤ 40 字：计划名和下一步各取前半句，日期放得下才写（时间轴里有完整日期）
        val whenText = nextDue?.let { d ->
            val left = ChronoUnit.DAYS.between(today, d)
            if (left < 0) "（已晚 ${-left} 天）" else if (left == 0L) "（今天）" else "（${d.format(mdFmt)}）"
        }.orEmpty()
        val base = "${clip(plan.title, 10)}：完成 $done/${ms.size} 步，下一步：${clip(next.title, 12)}"
        val headline = if (base.length + whenText.length <= 40) base + whenText else base
        val overdue = nextDue != null && nextDue.isBefore(today)
        return card(cardId("goal-progress", today), "goal-progress", "目标", "target", if (overdue) "orange" else "green", headline, nowMillis) {
            putJsonArray("blocks") {
                add(buildJsonObject { put("type", "progress"); put("caption", "计划进度"); put("value", done); put("target", ms.size); put("unit", "步") })
                val window = ms.withIndex().filter { (i, _) -> i >= (ms.indexOf(next) - 1).coerceAtLeast(0) }.take(4)
                if (window.all { it.value.dueMillis != null }) {
                    add(buildJsonObject {
                        put("type", "timeline")
                        putJsonArray("items") {
                            window.forEach { (_, m) ->
                                add(buildJsonObject {
                                    put("time", Instant.ofEpochMilli(m.dueMillis!!).atZone(zone).toLocalDate().format(mdFmt)); put("title", clip(m.title, 18))
                                    put("state", if (m.done) "past" else if (m == next) "now" else "next")
                                })
                            }
                        }
                    })
                } else add(buildJsonObject {
                    put("type", "checklist")
                    putJsonArray("items") { window.forEach { (_, m) -> add(buildJsonObject { put("text", m.title.take(30)); put("done", m.done) }) } }
                })
            }
            actions(ask("「${plan.title.take(16)}」下一步「${next.title.take(16)}」具体怎么做？"))
            evidence("计划 · ${plan.title.take(20)}")
            put("priority", if (overdue) 0.66 else 0.5)
        }
    }

    // ---------------- 快递 ----------------

    /** 待取的快递（事务 mkind = parcel）：取件码与时限一行一个。 */
    fun parcels(open: List<Rec>, nowMillis: Long, zone: ZoneId): JsonObject? {
        val ps = open.filter { it.status == "open" && it.s("mkind") == "parcel" && !ValueRules.expired(it.dueMillis, nowMillis, graceDays = 3) }
            .sortedBy { it.dueMillis ?: Long.MAX_VALUE }.take(5)
        if (ps.isEmpty()) return null
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val first = ps.first()
        val urgent = first.dueMillis != null && first.dueMillis!! < nowMillis + DAY
        val code0 = pickupCode(first.title + " " + first.body)
        val headline = if (ps.size == 1) "有个快递待取" + (code0?.let { "，取件码 $it" } ?: "：${parcelPlace(first.title)}") +
            (first.dueMillis?.let { "，${dueText(it, nowMillis, zone)}前" }.orEmpty())
        else "${ps.size} 个快递待取" + (first.dueMillis?.let { "，最急的${dueText(it, nowMillis, zone)}前" }.orEmpty())
        return card(cardId("parcel", today), "parcel", "快递", "home", if (urgent) "orange" else "teal", headline, nowMillis) {
            putJsonArray("blocks") {
                add(buildJsonObject {
                    put("type", "rows")
                    putJsonArray("rows") {
                        ps.forEach { m ->
                            add(buildJsonObject {
                                put("label", pickupCode(m.title + " " + m.body) ?: "快递"); put("text", parcelPlace(m.title).take(24))
                                m.dueMillis?.let { d ->
                                    putJsonObject("chip") {
                                        put("text", dueText(d, nowMillis, zone)); put("at", Instant.ofEpochMilli(d).toString())
                                        put("urgency", if (d < nowMillis) "overdue" else if (d < nowMillis + DAY) "soon" else "normal")
                                    }
                                }
                            })
                        }
                    }
                })
            }
            actions(open("去处理", "matter"))
            evidence(*ps.mapNotNull { it.sourceRef?.take(20) }.distinct().take(2).map { "来源 · $it" }.toTypedArray().ifEmpty { arrayOf("短信与通知") })
            put("priority", if (urgent) 0.92 else 0.7)
        }
    }

    // ---------------- 周复盘 ----------------

    /** 周日、周一显示：本周办完 vs 上周，加复盘里管家的那段点评（第一段之后）。 */
    fun weekReview(review: Rec?, doneThisWeek: Int, doneLastWeek: Int, nowMillis: Long, zone: ZoneId): JsonObject? {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        if (today.dayOfWeek != java.time.DayOfWeek.SUNDAY && today.dayOfWeek != java.time.DayOfWeek.MONDAY) return null
        if (review == null || nowMillis - review.updatedAt > 2 * DAY) return null
        val note = review.body.split("\n\n").getOrNull(1)?.trim()?.take(140)
        val diff = doneThisWeek - doneLastWeek
        val headline = when {
            doneThisWeek == 0 -> "这周没有办完的事，下周从最急的一件开始"
            diff > 0 -> "这周办完 $doneThisWeek 件事，比上周多 $diff 件"
            diff < 0 -> "这周办完 $doneThisWeek 件事，比上周少 ${-diff} 件"
            else -> "这周办完 $doneThisWeek 件事，和上周一样"
        }
        return card(cardId("week-review", today), "week-review", "本周", "calendar", "green", headline, nowMillis) {
            putJsonArray("blocks") {
                add(buildJsonObject {
                    put("type", "compare"); put("caption", "办完的事")
                    putJsonObject("left") { put("label", "本周"); put("value", "$doneThisWeek 件") }
                    putJsonObject("right") { put("label", "上周"); put("value", "$doneLastWeek 件") }
                    put("direction", if (diff > 0) "up" else if (diff < 0) "down" else "flat")
                })
                if (!note.isNullOrBlank()) add(buildJsonObject { put("type", "note"); put("text", note) })
            }
            actions(open("看复盘", "review"))
            evidence("每周复盘 · ${review.s("period") ?: ""}")
            put("priority", 0.55)
        }
    }

    // ---------------- 那年今日 ----------------

    /** 往年今天的日记（最近的一年），摘一两句。只在手机上显示，不发给云端改写。 */
    fun memoryLane(journal: List<Chunk>, nowMillis: Long, zone: ZoneId): JsonObject? {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val md = "-%02d-%02d".format(today.monthValue, today.dayOfMonth)
        val hit = journal.filter { it.date.length >= 10 && it.date.substring(4, 10) == md && (it.date.take(4).toIntOrNull() ?: 9999) < today.year }
            .groupBy { it.date.take(4) }.maxByOrNull { it.key }?.value ?: return null
        val text = excerpt(hit.joinToString("") { it.text }) ?: return null
        val year = hit.first().date.take(4).toInt()
        val ago = today.year - year
        return card(cardId("memory-lane", today), "memory-lane", "那年今日", "spark", "purple", "$ago 年前的今天，你写过这些", nowMillis) {
            putJsonArray("blocks") {
                add(buildJsonObject { put("type", "memory"); put("date", "${year}年${today.format(mdFmt)}"); put("text", text); put("source", "日记") })
            }
            actions(ask("${year}年${today.monthValue}月${today.dayOfMonth}日前后我还写了什么？"))
            evidence("日记 · ${hit.first().date}")
            put("priority", 0.3)
        }
    }

    // ---------------- 小工具 ----------------

    /** 取一两句完整的话（≤ 90 字），不在半句处截断。 */
    fun excerpt(text: String): String? {
        val t = text.replace(Regex("\\s+"), " ").trim()
        if (t.length < 6) return null
        if (t.length <= 90) return t
        val cut = t.take(90)
        val end = cut.indexOfLast { it in "。！？!?；" }
        return if (end >= 20) cut.substring(0, end + 1) else cut.take(88) + "…"
    }

    /** 取件码：「取件码 8-3-2046」「凭 673921 取件」。 */
    fun pickupCode(text: String): String? =
        Regex("(?:取件码|取货码|提货码|凭)[：: ]*(\\d{4,8}|[A-Za-z0-9]{1,4}(?:-[A-Za-z0-9]{1,6}){1,3})").find(text)?.groupValues?.get(1)

    /** 取前半句：在第一个「，、；并」等处断开，再限长。 */
    fun clip(s: String, max: Int): String {
        val first = s.split(Regex("[，,；;。、]|并且|并")).first().trim().ifBlank { s }
        // 截断要有省略号、不能留半个冒号（真机 20261031：「具身智能一体化体系：：完成」「标准接口协议及数」）
        val cut = if (first.length <= max) first else first.take(max - 1).trimEnd() + "…"
        return cut.trimEnd('：', ':', '，', ',', '、', ' ')
    }

    /** 「护照有效期至2026年11月10日」「驾照2026年10月23日到期」→「护照」「驾照」：去掉日期与「有效期/到期」。 */
    fun shortName(title: String): String {
        val head = title.split(Regex("[ ，,：:（(]")).first()
        val name = head.replace(Regex("(有效期至|有效期|到期日?|截止)?\\d.*$"), "").replace(Regex("(有效期至|有效期|到期|截止)$"), "").trim()
        return name.ifBlank { head.take(10) }.take(12)
    }

    /** 快递事项标题去掉「取快递：」前缀和取件码，剩下地点（「幸福小区东门驿站」）。 */
    fun parcelPlace(title: String): String =
        title.removePrefix("取快递：").removePrefix("取快递:").replace(Regex("[，,]?\\s*(取件码|取货码|凭)[：: ]*[A-Za-z0-9-]+.*$"), "").trim().ifBlank { title }

    private fun dueText(d: Long, now: Long, zone: ZoneId): String {
        val t = Instant.ofEpochMilli(d).atZone(zone)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return when (t.toLocalDate()) {
            today -> "今天 ${t.format(hmFmt)}"
            today.plusDays(1) -> "明天 ${t.format(hmFmt)}"
            else -> t.format(DateTimeFormatter.ofPattern("M月d日 HH:mm"))
        }
    }

    private fun prettyYuan(v: Double): String = SpendingMath.yuan(Math.round(v * 100))

    private fun card(id: String, topic: String, label: String, icon: String, tone: String, headline: String, now: Long, body: JsonObjectBuilder.() -> Unit): JsonObject =
        buildJsonObject {
            put("id", id); put("topic", topic)
            putJsonObject("tag") { put("period", "今天"); put("label", label); put("icon", icon) }
            put("tone", tone); put("headline", ValueRules.headline(headline, 40))
            body()
            put("status", "active"); put("createdAt", Instant.ofEpochMilli(now).toString())
        }

    private fun open(label: String, target: String) = buildJsonObject { put("label", label); put("style", "primary"); putJsonObject("do") { put("kind", "open"); put("target", target) } }
    private fun ask(prompt: String) = buildJsonObject { put("label", "问问管家"); put("style", "secondary"); putJsonObject("do") { put("kind", "ask"); put("prompt", prompt) } }
    private fun JsonObjectBuilder.actions(vararg a: JsonObject) = put("actions", JsonArray(a.toList()))
    private fun JsonObjectBuilder.evidence(vararg labels: String) = putJsonArray("evidence") { labels.forEach { l -> add(buildJsonObject { put("label", l) }) } }
}
