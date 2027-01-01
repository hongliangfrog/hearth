package com.hearth.core.data.nutrition

import android.content.Context
import com.hearth.core.data.brain.LocalRecords
import com.hearth.core.data.brain.ProfileFields
import com.hearth.core.data.brain.Rec
import com.hearth.core.data.knowledge.LocalKnowledge
import com.hearth.core.data.knowledge.ToolOutcome
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** 只存在这台手机上、不同步到家里服务器的记录（设计第 8 节：健康信息不出手机）。 */
val LOCAL_ONLY_KINDS = setOf("meal", "health")

private fun undoDelete(id: String) = buildJsonObject { put("op", "delete_rec"); put("id", id) }

/**
 * 健康营养师的数据和工具实现：饮食记录（kind=meal）、健康档案（kind=health，每个字段一条）、指南知识包。
 * 数字全部由 [NutritionMath] 按成分表算。
 */
@Singleton
class Nutrition @Inject constructor(
    @ApplicationContext private val context: Context,
    private val records: LocalRecords,
) {
    val table: FoodTable by lazy {
        FoodTable.parse(runCatching { context.assets.open("nutrition/foods.tsv").bufferedReader().readText() }.getOrDefault(""))
    }

    private val guide: List<Pair<String, String>> by lazy {
        runCatching {
            context.assets.list("knowledge/nutrition").orEmpty().filter { it.endsWith(".md") && it != "README.md" }.flatMap { f ->
                val text = context.assets.open("knowledge/nutrition/$f").bufferedReader().readText()
                text.split(Regex("(?m)^## ")).filter { it.isNotBlank() }.map { sec -> sec.lineSequence().first().trim() to sec.trim() }
            }
        }.getOrDefault(emptyList())
    }

    // ---------------- 饮食记录 ----------------

    suspend fun logMeal(text: String, itemsSpec: String, meal: String?, atMillis: Long, source: String): ToolOutcome {
        val parsed = NutritionMath.parseItems(itemsSpec)
        if (parsed.isEmpty()) return ToolOutcome(false, "items 里没认出食物和克数。每行写一样：食物 克数 食物组，如「米饭 150 谷薯」")
        val parsed2 = parsed.map { (n, g, grp) ->
            val f = table.match(n)
            MealItem(n, g, grp ?: f?.group ?: "其他", f)
        }
        // 炒菜、外卖常常漏了油和盐（真机评测 20261101：宫保鸡丁盖饭只算了 372 千卡）：没写就按常见做法补上，并说明
        val (items, added) = NutritionMath.withCookingDefaults(text, parsed2, table.match("油"), table.match("盐"))
        val t = NutritionMath.totals(items)
        val mealName = meal?.takeIf { it.isNotBlank() } ?: mealOf(atMillis)
        val r = Rec(
            UUID.randomUUID().toString(), "meal", "done", text.take(80), dueMillis = atMillis, source = source,
            data = buildJsonObject {
                put("meal", mealName)
                put("items", buildJsonArray {
                    items.forEach { i -> add(buildJsonObject { put("n", i.name); put("g", i.grams); put("grp", i.group); i.food?.let { put("code", it.code); put("food", it.name) } }) }
                })
                put("kcal", t.kcal); put("protein", t.protein); put("fat", t.fat); put("cho", t.cho); put("fiber", t.fiber); put("na", t.naMg); put("salt", t.addedSaltG)
            },
        )
        records.put(r)
        val listed = items.joinToString("、") { "${it.name} ${NutritionMath.r0(it.grams)} 克" + (it.food?.let { f -> when {
            f.cat.contains("补") && f.cat.contains("约值") -> "（成分表里没有，按常见值估）"
            FoodTable.base(f.name) != it.name -> "（按成分表「${f.name}」算）"
            else -> ""
        } } ?: "（成分表里没有，只记克数）") }
        val sum = "这一餐约 ${NutritionMath.r0(t.kcal)} 千卡，蛋白质 ${NutritionMath.r0(t.protein)} 克，脂肪 ${NutritionMath.r0(t.fat)} 克，钠 ${NutritionMath.r0(t.naMg)} 毫克（折合盐约 ${NutritionMath.r1(t.saltEqG)} 克）。"
        val note = if (added.isNotEmpty()) "（没写油盐，按常见做法补了${added.joinToString("、")}）" else ""
        return ToolOutcome(true, "已记下$mealName：$listed。$sum$note（克数是估的，数字由程序按《中国食物成分表》算）", done = "记一餐：${text.take(24)}", undo = undoDelete(r.id))
    }

    private fun mealOf(at: Long): String {
        val h = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).hour
        return when (h) { in 4..9 -> "早餐"; in 10..14 -> "午餐"; in 17..21 -> "晚餐"; else -> "加餐" }
    }

    private fun itemsOf(r: Rec): List<MealItem> = r.arr("items").mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        val n = (o["n"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        val g = (o["g"] as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
        val food = (o["food"] as? JsonPrimitive)?.contentOrNull?.let { name -> table.foods.firstOrNull { it.name == name } }
        MealItem(n, g, (o["grp"] as? JsonPrimitive)?.contentOrNull ?: food?.group ?: "其他", food)
    }

    suspend fun meals(fromMillis: Long, toMillis: Long): List<Rec> = records.list("meal", null, 500, dueFrom = fromMillis, dueTo = toMillis, order = "due ASC")

    suspend fun totals(fromMillis: Long, toMillis: Long): Totals {
        val ms = meals(fromMillis, toMillis)
        return NutritionMath.totals(ms.flatMap(::itemsOf), meals = ms.size)
    }

    /** day_nutrition：today / yesterday / week。 */
    suspend fun periodText(period: String?, zone: ZoneId): String {
        val today = LocalDate.now(zone)
        val (from, to, days, label) = when (period) {
            "yesterday" -> Quad(today.minusDays(1), today, 1, "昨天")
            "week" -> Quad(today.minusDays(6), today.plusDays(1), 7, "最近 7 天")
            else -> Quad(today, today.plusDays(1), 1, "今天")
        }
        val t = totals(from.atStartOfDay(zone).toInstant().toEpochMilli(), to.atStartOfDay(zone).toInstant().toEpochMilli() - 1)
        val body = bodyInfo()
        val list = meals(from.atStartOfDay(zone).toInstant().toEpochMilli(), to.atStartOfDay(zone).toInstant().toEpochMilli() - 1)
        val detail = if (list.isEmpty()) "" else "\n记录：" + list.takeLast(8).joinToString("；") { (it.s("meal") ?: "") + " " + it.title.take(20) }
        return NutritionMath.describe(label, t, days, body) + detail
    }

    private data class Quad(val a: LocalDate, val b: LocalDate, val c: Int, val d: String)

    suspend fun lookup(name: String): String {
        val list = table.search(name, 3)
        if (list.isEmpty()) return "《中国食物成分表》里没找到「$name」。换个常见叫法试试（如「马铃薯」「番茄」），或拆成原料再查。"
        return list.joinToString("\n") { f ->
            (if (f.cat.contains("约值")) "${f.name}（每 100 克，常见值约数，不在成分表里）：" else "${f.name}（每 100 克可食部）：") + "${NutritionMath.r0(f.kcal)} 千卡，蛋白质 ${f.protein} 克，脂肪 ${f.fat} 克，碳水 ${f.cho} 克，膳食纤维 ${f.fiber} 克，钠 ${NutritionMath.r0(f.naMg)} 毫克，钾 ${NutritionMath.r0(f.kMg)} 毫克，钙 ${NutritionMath.r0(f.caMg)} 毫克" +
                (f.gi?.let { "，升糖指数 GI $it" } ?: "") + "。"
        } + "\n来源：中国食物成分表标准版（第 6 版）" + (if (list.any { it.cat.contains("约值") }) "；标「约数」的是常见包装标签的典型值" else "")
    }

    // ---------------- 健康档案 ----------------

    /** 档案：字段 → （值, 确认日期）。 */
    suspend fun profile(): Map<String, Pair<String, String>> = records.list("health", "active", 100).associate { r ->
        (r.s("field") ?: "") to (r.title to Instant.ofEpochMilli(r.updatedAt).atZone(ZoneId.systemDefault()).toLocalDate().toString())
    }.filterKeys { it.isNotEmpty() }

    suspend fun profileText(): String {
        val p = profile()
        if (p.isEmpty()) return "健康档案还是空的。可以先问主人身高体重、饮食目标、有没有慢病和过敏（一次问一个），主人说了再用 profile_set 提议记下。"
        val body = bodyInfo()
        val extra = buildList {
            body?.let(NutritionMath::bmi)?.let { add("BMI ${NutritionMath.r1(it)}（${NutritionMath.bmiLabel(it)}）") }
            body?.let(NutritionMath::energyNeed)?.let { add("每天约需 ${NutritionMath.r0(it)} 千卡") }
        }
        return "健康档案（主人确认过的）：\n" + ProfileFields.ALL.keys.mapNotNull { k -> p[k]?.let { (v, d) -> "- ${ProfileFields.label(k)}：$v（$d 确认）" } }.joinToString("\n") +
            (if (extra.isNotEmpty()) "\n程序算的：" + extra.joinToString("，") else "")
    }

    /** profile_set 在主人点了「确认」之后执行。 */
    suspend fun setProfile(field: String, value: String): ToolOutcome {
        if (field !in ProfileFields.ALL) return ToolOutcome(false, "field 只能是：" + ProfileFields.ALL.keys.joinToString("/"))
        val v = value.trim().take(120)
        if (v.isEmpty()) return ToolOutcome(false, "value 是空的")
        val old = records.byDedupe("health", "health:$field")
        val r = Rec(old?.id ?: UUID.randomUUID().toString(), "health", "active", v, source = "owner", dedupe = "health:$field",
            data = JsonObject(mapOf("field" to JsonPrimitive(field))), createdAt = old?.createdAt ?: System.currentTimeMillis())
        records.upsert(r)
        return ToolOutcome(true, "已记进健康档案：${ProfileFields.label(field)} $v", done = "健康档案：${ProfileFields.label(field)} $v", undo = undoDelete(r.id).takeIf { old == null })
    }

    /** 资料卡上逐条删（设计第 8 节：健康信息主人能逐条删）。 */
    suspend fun deleteProfile(field: String): Boolean {
        val r = records.byDedupe("health", "health:$field") ?: return false
        records.delete(r.id)
        return true
    }

    suspend fun bodyInfo(): BodyInfo? {
        val p = profile()
        if (p.isEmpty()) return null
        fun num(k: String) = p[k]?.first?.let { Regex("\\d+(\\.\\d+)?").find(it)?.value?.toDoubleOrNull() }
        val sex = p["sex"]?.first
        val by = num("birth_year")?.toInt()
        return BodyInfo(
            male = when { sex == null -> null; sex.contains("女") -> false; sex.contains("男") -> true; else -> null },
            age = by?.let { LocalDate.now().year - it }?.takeIf { it in 10..110 },
            heightCm = num("height_cm")?.let { if (it < 3) it * 100 else it },
            weightKg = num("weight_kg")?.let { if (p["weight_kg"]?.first?.contains("斤") == true) it / 2 else it },
            activity = p["activity"]?.first,
        )
    }

    // ---------------- 指南 ----------------

    fun guideSearch(query: String, k: Int = 3): String {
        val terms = query.split(Regex("[\\s，。、？?！!；;：:]+")).filter { it.length >= 2 }.ifEmpty { listOf(query) }
        val grams = query.windowed(2, 1).filter { it.none { c -> c in " ，。？?！!、" } }
        val scored = guide.map { (title, body) ->
            val s = terms.sumOf { t -> (if (title.contains(t)) 6 else 0) + Regex(Regex.escape(t)).findAll(body).count() * 2 } + grams.count { body.contains(it) }
            Triple(title, body, s)
        }.filter { it.third > 0 }.sortedByDescending { it.third }.take(k)
        if (scored.isEmpty()) return "知识包里没找到相关内容。可以按《中国居民膳食指南（2022）》的通用原则回答，或用 web_search 查权威来源。"
        return scored.joinToString("\n\n") { it.second.take(900) }
    }

    /** 晚间小结用的事实：今天的总量和最重要的 2 条发现。没记饭返回 null。 */
    suspend fun todayFacts(zone: ZoneId): Pair<Totals, List<NutritionMath.Finding>>? {
        val today = LocalDate.now(zone)
        val t = totals(today.atStartOfDay(zone).toInstant().toEpochMilli(), today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1)
        if (t.meals == 0) return null
        return t to NutritionMath.findings(t, 1, bodyInfo())
    }

    suspend fun mealsInLastDays(days: Int): Int = records.list("meal", null, 500, sinceCreated = System.currentTimeMillis() - days * 86_400_000L).size
}

/** 学习教练：读书记录（kind=reading）、复习卡（kind=card，间隔重复由 [Sm2] 排）。 */
@Singleton
class Study @Inject constructor(private val records: LocalRecords) {
    suspend fun logReading(book: String, page: Int?, minutes: Int?, total: Int?, note: String?): ToolOutcome {
        val b = book.trim().trim('《', '》').take(40)
        if (b.isEmpty()) return ToolOutcome(false, "book 是空的")
        val prev = records.list("reading", null, 200).filter { it.title == b }.maxByOrNull { it.createdAt }
        val prevPage = prev?.l("page")?.toInt()
        val r = Rec(UUID.randomUUID().toString(), "reading", "done", b, body = note.orEmpty().take(200), dueMillis = System.currentTimeMillis(), source = "owner",
            data = JsonObject(buildMap {
                page?.let { put("page", JsonPrimitive(it)) }
                minutes?.let { put("minutes", JsonPrimitive(it)) }
                (total ?: prev?.l("total")?.toInt())?.let { put("total", JsonPrimitive(it)) }
            }))
        records.put(r)
        val gain = if (page != null && prevPage != null && page > prevPage) "，比上次多读了 ${page - prevPage} 页" else ""
        val tot = (total ?: prev?.l("total")?.toInt())
        val pct = if (page != null && tot != null && tot > 0) "，进度 ${(page * 100 / tot).coerceAtMost(100)}%" else ""
        return ToolOutcome(true, "已记读书：《$b》" + listOfNotNull(page?.let { "读到第 $it 页" }, minutes?.let { "读了 $it 分钟" }).joinToString("，") + gain + pct, done = "读书：《$b》", undo = undoDelete(r.id))
    }

    suspend fun readingText(): String {
        val all = records.list("reading", null, 500, order = "created_at ASC")
        if (all.isEmpty()) return "还没有读书记录。"
        val weekAgo = System.currentTimeMillis() - 7 * 86_400_000L
        return "读书记录（程序统计）：\n" + all.groupBy { it.title }.entries.sortedByDescending { e -> e.value.maxOf { it.createdAt } }.take(6).joinToString("\n") { (book, rs) ->
            val last = rs.last()
            val page = rs.mapNotNull { it.l("page") }.maxOrNull()
            val total = rs.mapNotNull { it.l("total") }.lastOrNull()
            val week = rs.filter { it.createdAt >= weekAgo }
            val weekMin = week.sumOf { it.l("minutes") ?: 0L }
            val firstWeekPage = rs.filter { it.createdAt < weekAgo }.mapNotNull { it.l("page") }.maxOrNull()
            val weekPages = if (page != null && firstWeekPage != null) page - firstWeekPage else null
            val day = Instant.ofEpochMilli(last.createdAt).atZone(ZoneId.systemDefault()).toLocalDate()
            "- 《$book》" + (page?.let { " 读到第 $it 页" } ?: "") + (if (page != null && total != null && total > 0) "（${page * 100 / total}%）" else "") +
                "，最近一次 ${day.monthValue}月${day.dayOfMonth}日" + (if (week.isNotEmpty()) "；这 7 天读了 ${week.size} 次" + (if (weekMin > 0) "、$weekMin 分钟" else "") + (weekPages?.takeIf { it > 0 }?.let { "、$it 页" } ?: "") else "；这 7 天没读")
        }
    }

    suspend fun addCard(front: String, back: String, deck: String?): ToolOutcome {
        val f = front.trim().take(200)
        val b = back.trim().take(400)
        if (f.isEmpty() || b.isEmpty()) return ToolOutcome(false, "front 和 back 都要填")
        val r = Rec(UUID.randomUUID().toString(), "card", "active", f, body = b, dueMillis = Sm2.startOfToday() + 86_400_000L, source = "owner", dedupe = "card:${f.take(60)}",
            data = JsonObject(mapOf("deck" to JsonPrimitive(deck.orEmpty()), "ef" to JsonPrimitive(2.5), "n" to JsonPrimitive(0), "interval" to JsonPrimitive(0))))
        if (!records.put(r)) return ToolOutcome(true, "这张卡之前就有了：$f")
        return ToolOutcome(true, "已做复习卡：$f（明天第一次复习）", done = "复习卡：${f.take(20)}", undo = undoDelete(r.id))
    }

    suspend fun dueCards(now: Long = System.currentTimeMillis()): List<Rec> =
        records.list("card", "active", 200, order = "due ASC").filter { (it.dueMillis ?: 0) <= Sm2.endOfToday(now) }

    suspend fun dueText(): String {
        val due = dueCards()
        val total = records.count("card", "active")
        if (due.isEmpty()) return if (total == 0) "还没有复习卡。" else "今天没有要复习的卡（一共 $total 张）。"
        return "今天要复习 ${due.size} 张（一共 $total 张）。一次问一张，先只说问题，等主人回答后再对答案、用 card_grade 打分：\n" +
            due.take(10).joinToString("\n") { "- [${it.id.take(8)}] 问：${it.title} ｜ 答：${it.body.take(80)}" }
    }

    suspend fun grade(idPrefix: String, grade: Int): ToolOutcome {
        val c = records.list("card", "active", 500).firstOrNull { it.id.startsWith(idPrefix.trim()) } ?: return ToolOutcome(false, "没找到这张卡（id 填 card_due 里方括号中的 8 位）")
        val st = Sm2.State(ef = (c.data["ef"] as? JsonPrimitive)?.doubleOrNull ?: 2.5, n = c.l("n")?.toInt() ?: 0, interval = c.l("interval")?.toInt() ?: 0)
        val next = Sm2.next(st, grade.coerceIn(0, 2))
        val due = Sm2.startOfToday() + next.interval * 86_400_000L
        records.update(c.id) { it.copy(dueMillis = due).withData("ef" to JsonPrimitive(next.ef), "n" to JsonPrimitive(next.n), "interval" to JsonPrimitive(next.interval)) }
        return ToolOutcome(true, "已打分（${listOf("忘了", "模糊", "记得")[grade.coerceIn(0, 2)]}），下次复习：${next.interval} 天后", done = "复习：${c.title.take(16)}")
    }
}

/** 间隔重复（SM-2 的简化版：三档打分）。纯函数，单测。 */
object Sm2 {
    data class State(val ef: Double, val n: Int, val interval: Int)

    /** grade：0 忘了 → 明天重来；1 模糊 → 间隔不涨太多；2 记得 → 1、6、之后按易度系数放大。 */
    fun next(s: State, grade: Int): State {
        val q = when (grade) { 0 -> 2; 1 -> 3; else -> 5 }
        val ef = (s.ef + (0.1 - (5 - q) * (0.08 + (5 - q) * 0.02))).coerceAtLeast(1.3)
        if (grade == 0) return State(ef, 0, 1)
        val n = s.n + 1
        val interval = when (n) {
            1 -> 1
            2 -> if (grade == 1) 3 else 6
            else -> Math.round(s.interval.coerceAtLeast(1) * (if (grade == 1) 1.2 else ef)).toInt().coerceAtLeast(s.interval + 1)
        }
        return State(ef, n, interval)
    }

    fun startOfToday(now: Long = System.currentTimeMillis()): Long =
        Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    fun endOfToday(now: Long = System.currentTimeMillis()): Long = startOfToday(now) + 86_400_000L - 1
}

/** 认知伙伴：观点（kind=belief），回看旧想法；日记原话从本机资料里一字不差地取。 */
@Singleton
class Beliefs @Inject constructor(private val records: LocalRecords, private val knowledge: LocalKnowledge) {
    suspend fun note(text: String, topic: String?): ToolOutcome {
        val t = text.trim().take(300)
        if (t.isEmpty()) return ToolOutcome(false, "text 是空的")
        val r = Rec(UUID.randomUUID().toString(), "belief", "active", t, source = "owner", dedupe = "belief:${t.take(60)}",
            data = JsonObject(mapOf("topic" to JsonPrimitive(topic.orEmpty()))))
        if (!records.put(r)) return ToolOutcome(true, "这个观点之前记过了。")
        return ToolOutcome(true, "已记下观点：「$t」。过几周我会拿出来问你现在怎么看。", done = "观点：${t.take(20)}", undo = undoDelete(r.id))
    }

    /** belief_review：[days] 天以前记下的观点 + 那段时间日记里的原话（带日期，一字不差）。 */
    suspend fun reviewText(days: Int, topic: String?): String {
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        val old = records.list("belief", "active", 100, order = "created_at ASC").filter { it.createdAt <= cutoff && (topic.isNullOrBlank() || it.title.contains(topic) || it.s("topic")?.contains(topic) == true) }
        val quotes = diaryQuotes(days, topic, 4)
        if (old.isEmpty() && quotes.isEmpty()) return "没有 $days 天以前的观点或日记可以回看。"
        return buildString {
            if (old.isNotEmpty()) append("以前记下的观点：\n").append(old.take(5).joinToString("\n") { "- ${day(it.createdAt)}：「${it.title}」" })
            if (quotes.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append("那段时间日记里的原话（引用时一字不差）：\n").append(quotes.joinToString("\n") { (d, q) -> "- $d：「$q」" })
            }
        }
    }

    /** 大约 [days] 天前（前后 7 天）日记里像观点的一句话：带「我觉得 / 我发现 / 应该 / 原则 / 决定」的句子。 */
    suspend fun diaryQuotes(days: Int, topic: String?, k: Int): List<Pair<String, String>> {
        val center = LocalDate.now().minusDays(days.toLong())
        val from = center.minusDays(7).toString()
        val to = center.plusDays(7).toString()
        return runCatching { knowledge.bySource("journal") }.getOrDefault(emptyList())
            .filter { it.date.take(10) in from..to }
            .flatMap { c -> sentences(c.text).filter { s -> OPINION.containsMatchIn(s) && (topic.isNullOrBlank() || s.contains(topic)) }.map { c.date.take(10) to it } }
            .distinctBy { it.second }
            .sortedBy { it.first }
            .take(k)
    }

    private fun sentences(t: String): List<String> = t.split(Regex("(?<=[。！？!?])|\\n")).map { it.trim() }.filter { it.length in 8..90 }

    private fun day(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate().let { "${it.monthValue}月${it.dayOfMonth}日" }

    companion object {
        val OPINION = Regex("我觉得|我认为|我发现|我意识到|我想明白|应该|不应该|原则|决定|关键是|本质|最重要的是|比.{1,8}更(重要|危险|有用)")
    }
}

/** 购物清单（kind=shop，一样东西一条；买到了 status=done）。家庭管家、生活助理共用。 */
@Singleton
class Shopping @Inject constructor(private val records: LocalRecords) {
    private fun split(items: String) = items.split(Regex("[、，,；;\\n和]+|\\s{2,}")).map { it.trim().trim('。') }.filter { it.isNotEmpty() && it.length <= 30 }

    suspend fun add(items: String, note: String?): ToolOutcome {
        val list = split(items)
        if (list.isEmpty()) return ToolOutcome(false, "items 是空的")
        val open = records.list("shop", "open", 300).map { it.title }
        val fresh = list.filter { it !in open }
        fresh.forEach { records.put(Rec(UUID.randomUUID().toString(), "shop", "open", it, body = note.orEmpty().take(80), source = "owner")) }
        val dup = list - fresh.toSet()
        return ToolOutcome(true, (if (fresh.isNotEmpty()) "已加进购物清单：" + fresh.joinToString("、") else "") + (if (dup.isNotEmpty()) "（${dup.joinToString("、")} 已经在清单里）" else "") +
            "。清单里现在有 ${open.size + fresh.size} 样。", done = if (fresh.isNotEmpty()) "购物清单：${fresh.joinToString("、").take(24)}" else null)
    }

    suspend fun openItems(): List<Rec> = records.list("shop", "open", 300, order = "created_at ASC")

    suspend fun listText(): String {
        val open = openItems()
        if (open.isEmpty()) return "购物清单是空的。"
        return "购物清单（${open.size} 样）：" + open.joinToString("、") { it.title + (if (it.body.isNotBlank()) "（${it.body}）" else "") }
    }

    suspend fun done(items: String): ToolOutcome {
        val open = openItems()
        val hit = if (items.trim() in setOf("全部", "所有", "都买了", "all")) open else split(items).flatMap { n -> open.filter { it.title.contains(n) || n.contains(it.title) } }.distinctBy { it.id }
        if (hit.isEmpty()) return ToolOutcome(false, "清单里没有这些：$items")
        hit.forEach { r -> records.update(r.id) { it.copy(status = "done") } }
        return ToolOutcome(true, "已勾掉：" + hit.joinToString("、") { it.title } + "。还剩 ${open.size - hit.size} 样。", done = "买到：${hit.joinToString("、") { it.title }.take(24)}")
    }
}
