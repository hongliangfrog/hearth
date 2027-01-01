package com.hearth.core.data.brain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

/**
 * 从短信、通知、屏幕文字里抽截止时间（纯函数，可单测）。
 * 只认明确的说法；认不出就返回 null，不猜。只写日期没写钟点时取当天 18:00（截止类事项的常见收口时间）。
 */
object DateHints {
    data class Hit(val millis: Long, val explicitTime: Boolean, val matched: String)

    private val YMD = Regex("(20\\d{2})[年\\-/.](\\d{1,2})[月\\-/.](\\d{1,2})[日号]?")
    private val MD = Regex("(\\d{1,2})月(\\d{1,2})[日号]")
    private val DAY_BEFORE = Regex("(\\d{1,2})[日号]\\s?(?:前|之前|止|截止|到期)")
    private val REL = Regex("(今天|今日|明天|明日|后天|本周[一二三四五六日天]|下周[一二三四五六日天]|周[一二三四五六日天])")
    private val HM = Regex("(\\d{1,2})[:：点时](\\d{1,2})?分?")

    fun parse(text: String, now: ZonedDateTime): Hit? {
        val zone = now.zone
        val today = now.toLocalDate()
        var date: LocalDate? = null
        var matched = ""
        YMD.find(text)?.let { m ->
            date = runCatching { LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull()
            matched = m.value
        }
        if (date == null) MD.find(text)?.let { m ->
            val d = runCatching { LocalDate.of(today.year, m.groupValues[1].toInt(), m.groupValues[2].toInt()) }.getOrNull()
            if (d != null) { date = if (d.isBefore(today.minusDays(30))) d.plusYears(1) else d; matched = m.value }
        }
        if (date == null) DAY_BEFORE.find(text)?.let { m ->
            val day = m.groupValues[1].toInt()
            val d = runCatching { today.withDayOfMonth(day) }.getOrNull()
            if (d != null) { date = if (d.isBefore(today)) d.plusMonths(1) else d; matched = m.value }
        }
        if (date == null) REL.find(text)?.let { m ->
            date = relative(m.groupValues[1], today)
            matched = m.value
        }
        val d = date ?: return null
        val hm = HM.find(text.substring(text.indexOf(matched).coerceAtLeast(0)))
        val hour = hm?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..23 }
        val minute = hm?.groupValues?.get(2)?.toIntOrNull()?.takeIf { it in 0..59 } ?: 0
        val time = if (hour != null) LocalTime.of(hour, minute) else LocalTime.of(18, 0)
        return Hit(d.atTime(time).atZone(zone).toInstant().toEpochMilli(), hour != null, matched)
    }

    private fun relative(word: String, today: LocalDate): LocalDate = when {
        word == "今天" || word == "今日" -> today
        word == "明天" || word == "明日" -> today.plusDays(1)
        word == "后天" -> today.plusDays(2)
        word.startsWith("本周") || word.startsWith("周") -> today.with(TemporalAdjusters.nextOrSame(dow(word.last())))
        word.startsWith("下周") -> today.with(TemporalAdjusters.next(DayOfWeek.MONDAY)).with(TemporalAdjusters.nextOrSame(dow(word.last())))
        else -> today
    }

    private fun dow(c: Char) = when (c) {
        '一' -> DayOfWeek.MONDAY
        '二' -> DayOfWeek.TUESDAY
        '三' -> DayOfWeek.WEDNESDAY
        '四' -> DayOfWeek.THURSDAY
        '五' -> DayOfWeek.FRIDAY
        '六' -> DayOfWeek.SATURDAY
        else -> DayOfWeek.SUNDAY
    }

    private val FULL = Regex("(20\\d{2})\\s*[年\\-/.]\\s*(\\d{1,2})\\s*[月\\-/.]\\s*(\\d{1,2})\\s*[日号]?")

    /** 主人原话里明确写出的完整日期（年月日）。 */
    fun explicitDates(text: String): Set<java.time.LocalDate> = FULL.findAll(text).mapNotNull { m ->
        runCatching { java.time.LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull()
    }.toSet()

    /**
     * 写入前核对：工具参数里出现的完整日期，必须是主人原话里说过的日期之一。
     * 主人没说完整日期（说“后天”“下周三”）时不检查——那类由程序侧换算；只拦“主人明明说了 2030-05-01，参数里却是别的”。
     * 返回不一致的日期（给模型看的提示用），一致或无需检查返回 null。
     */
    fun dateMismatch(userText: String, argValues: Collection<String>): String? {
        val said = explicitDates(userText)
        if (said.isEmpty()) return null
        val given = argValues.flatMap { explicitDates(it) }
        val bad = given.firstOrNull { it !in said } ?: return null
        return "主人说的日期是 " + said.sorted().joinToString("、") + "，你填的是 " + bad
    }

    /** 明确的写入指令：不用先翻资料（预取的日记片段反而会把日期带歪，实测「护照 2030-05-01」答成 2030-11-30）。 */
    private val WRITE_COMMAND = Regex("记到档案|存档|记在档案|记一笔|记账|提醒我|叫我|帮我记|记住|记下|备忘|(删掉|删除|删了|取消).{0,12}提醒|提醒.{0,12}(删掉|删除|删了|取消|不用了)|办完了|搞定了|已经取了|交完了")
    fun writeCommand(text: String): Boolean = WRITE_COMMAND.containsMatchIn(text)

    /**
     * 回答里冒出的完整日期，既不是主人说的、也不在本轮工具结果里——模型把日期说错了。
     * 只在主人说了恰好一个完整日期、且本轮有写操作成功时检查。返回错的日期（空 = 没问题）。纯函数，可单测。
     */
    fun contradictingDates(userText: String, answer: String, writeTexts: String, today: java.time.LocalDate = java.time.LocalDate.now()): Set<java.time.LocalDate> {
        // 主人说的日期（含「24号」「12月1日」）为准；只和本轮写进去的结果比，不和查到的资料比——
        // 真机实测：主人说 24 号，模型照短信里的 28 号回答，而 28 号恰好在查到的资料里，旧版守卫放过了
        val said = saidDates(userText, today)
        if (said.isEmpty() || otherDayMentioned(userText)) return emptySet()
        val odd = saidDates(answer, today) - said - saidDates(writeTexts, today)
        // 提前提醒的那天（「提前一周 12月1日会提醒你」）不算说错：在主人那天之前 1–7 天、回答里说了「提前 / 前一天 / 前 N 天」
        // （电脑端回放 20261101：纪念日记好了，回答被当成说错日期，换成了一行「已办好：…」）
        if (!ADVANCE.containsMatchIn(answer)) return odd
        return odd.filterNot { d -> said.any { s -> d.isBefore(s) && !d.isBefore(s.minusDays(7)) } }.toSet()
    }

    /** 有日期含义的工具参数名。 */
    val DATE_ARGS = setOf("due", "start", "target", "until")
    /** 给人看的文字参数：里面写错的完整日期也要纠正。 */
    val TEXT_ARGS = setOf("title", "name", "content", "text", "detail", "note")

    /**
     * 日期以主人原话为准：原话里恰好有一个明确的完整日期，且工具带日期参数（due / start / target / until），
     * 就用原话里的日期覆盖模型填的（保留模型给的钟点；没有就用 00:00 以外不加）。
     * 模型把话转成结构化字段这一步不可靠（实测同一句话 8 次里有 3 次日期不对），所以日期由程序取。
     * 返回 (新参数, 是否改动)。
     */
    private val MONTH_DAY = Regex("(?<![年\\d\\-/.])(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]")
    private val DAY_ONLY = Regex("(?<![月\\d\\-/.])(\\d{1,2})\\s*[号日](?![内后前]?[天]|[楼线门柜位房床窗车口院])")

    /**
     * 原话里说到的日期：完整日期；没写年份的「12月1日」（今年，已过就明年）；只写日子的「25号」（本月，已过就下月）。
     * 说成「下周三」「后天」的不在这里（那些交给模型和 QuickReminderParser）。
     */
    fun saidDates(text: String, today: java.time.LocalDate = java.time.LocalDate.now()): Set<java.time.LocalDate> {
        val full = explicitDates(text)
        val rest = FULL.replace(text, " ")
        val md = MONTH_DAY.findAll(rest).mapNotNull { m ->
            runCatching { java.time.LocalDate.of(today.year, m.groupValues[1].toInt(), m.groupValues[2].toInt()) }.getOrNull()?.let { if (it.isBefore(today)) it.plusYears(1) else it }
        }.toSet()
        val rest2 = MONTH_DAY.replace(rest, " ")
        val d = DAY_ONLY.findAll(rest2).mapNotNull { m ->
            val day = m.groupValues[1].toInt()
            runCatching { today.withDayOfMonth(day) }.getOrNull()?.let { if (it.isBefore(today)) runCatching { today.plusMonths(1).withDayOfMonth(day) }.getOrNull() else it }
        }.toSet()
        return full + md + d
    }

    /** 工具结果末尾的说明：日期已按主人原话改过（回放器 replay.py 同一句话）。 */
    fun correctedNote(fixed: String, given: String? = null, today: java.time.LocalDate = java.time.LocalDate.now()): String {
        // 说清为什么改：模型填的那天已经过去了（真机 20261030：只说「这个日期是对的」，模型仍认定 24 号是 10-24，接着推迟、另建提醒）
        val why = given?.take(10)?.let { g -> runCatching { java.time.LocalDate.parse(g) }.getOrNull() }
            ?.takeIf { it.isBefore(today) }?.let { "你填的 $it 已经过去了（今天是 $today），" }.orEmpty()
        return "\n（${why}日期已按主人原话换算成 ${fixed.take(10)}：只说「几号」没说月份时，按今天往后最近的那一天算。" +
            "事情已经办好、日期是对的，不要再改、推迟、另建提醒或删掉重建，直接告诉主人办好了、截止 ${fixed.take(10)}。）"
    }

    /**
     * 原话里除了写出来的日期，还说了「周五前」「明天」「月底」这类相对的日子：那是两个日子，不能都按写出来的那个改
     * （电脑端回放 20261101：「秋游费 11月15日前交，回执这周五前交」两件事都被改成了 11 月 15 日）。
     * 「今天」不算：常常只是在说「今天想起来」，而且今天的事模型很少写错。
     */
    private val OTHER_DAY = Regex("明天|明日|后天|大后天|(这|本|下|下个)?(周|星期|礼拜)[一二三四五六日天]|月底|月初|年底|下个月|下月")
    private val ADVANCE = Regex("提前|前一天|前 ?[1-7一二三四五六七] ?天|前一周|前一个星期")
    fun otherDayMentioned(userText: String): Boolean = OTHER_DAY.containsMatchIn(userText)

    /** 「明天」「后天」「周五」「下周六」：原话里相对说的日子（「上周五」「每周五」里的也认，前者不算）。 */
    private val REL_DAY = Regex("大后天|(?<![上大])后天|明天|明日|(?<![上])(下|这|本)?(周|星期|礼拜)([一二三四五六日天])")
    fun relativeDays(text: String, today: java.time.LocalDate): List<java.time.LocalDate> = REL_DAY.findAll(text).map { m ->
        when {
            m.value == "大后天" -> today.plusDays(3)
            m.value == "后天" -> today.plusDays(2)
            m.value == "明天" || m.value == "明日" -> today.plusDays(1)
            m.groupValues[1] == "下" -> today.with(TemporalAdjusters.next(DayOfWeek.MONDAY)).with(TemporalAdjusters.nextOrSame(dow(m.groupValues[3].first())))
            else -> today.with(TemporalAdjusters.nextOrSame(dow(m.groupValues[3].first())))
        }
    }.toList()

    fun anchorDates(userText: String, args: Map<String, String>, fillKeys: Set<String> = emptySet(), today: java.time.LocalDate = java.time.LocalDate.now()): Pair<Map<String, String>, Boolean> {
        // 「提前一天提醒我」：要的就是别的日子，不改
        if (ADVANCE.containsMatchIn(userText)) return args to false
        val said = saidDates(userText, today)
        // 原话里只有一个日子：写出来的（「25 号」），或者只说了一个相对的（「下周六」：电脑端回放 20261101，模型把 11月1日的「下周六」算成了 8 日）
        val saidDay = when {
            said.size == 1 && !otherDayMentioned(userText) -> said.first()
            said.isEmpty() -> relativeDays(userText, today).distinct().singleOrNull() ?: return args to false
            else -> return args to false
        }
        val day = saidDay.toString()
        var changed = false
        val out = args.toMutableMap()
        // D4：标题、内容里写错的完整日期也改成原话的日期（主人在列表里看到的就是标题）；只写了月日、差一两天的也改
        for (k in TEXT_ARGS) {
            val v = out[k] ?: continue
            val fixed = fixMonthDay(fixTextDates(v, saidDay), saidDay)
            if (fixed != v) { out[k] = fixed; changed = true }
        }
        // D4：工具有日期参数、模型却没填（或填了空串），用原话的日期补上
        for (k in fillKeys intersect DATE_ARGS) {
            if (out[k].isNullOrBlank()) { out[k] = day; changed = true }
        }
        for (k in DATE_ARGS) {
            val v = out[k] ?: continue
            if (v.isBlank()) continue
            val time = Regex("(\\d{1,2}:\\d{2})").find(v)?.value
            val fixed = if (time != null) "$day $time" else day
            if (fixed != v) { out[k] = fixed; changed = true }
        }
        return out to changed
    }

    /**
     * 文字里只写了月日（「老妈生日：11月8日（下周六）」），只有这一个、和原话的日子差 1–3 天：多半是同一天算错了，改成原话的日子。
     * 差得多的、有好几个的不动（可能本来就是别的日子）。纯函数，可单测。
     */
    fun fixMonthDay(v: String, saidDay: java.time.LocalDate): String {
        val ms = MONTH_DAY.findAll(v).toList()
        if (ms.size != 1) return v
        val m = ms.first()
        val d = runCatching { java.time.LocalDate.of(saidDay.year, m.groupValues[1].toInt(), m.groupValues[2].toInt()) }.getOrNull() ?: return v
        val gap = kotlin.math.abs(java.time.temporal.ChronoUnit.DAYS.between(d, saidDay))
        if (gap == 0L || gap > 3) return v
        return v.replaceRange(m.range, "${saidDay.monthValue}月${saidDay.dayOfMonth}日")
    }

    /**
     * 文字里与原话不一致的完整日期：文字里已经有原话的日期，就把多出来的删掉（连同「（主人于 X 记录）」这类括号）；
     * 没有就改成原话的日期。纯函数，可单测。
     */
    fun fixTextDates(v: String, saidDay: java.time.LocalDate): String {
        fun dateOf(m: MatchResult) = runCatching { java.time.LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull()
        val hasSaid = FULL.findAll(v).any { dateOf(it) == saidDay }
        if (!hasSaid) {
            // 不在括号里的第一个错日期改成原话日期（括号里多半是「于某天记录」这类附注），再按「已有原话日期」处理其余的
            val first = FULL.findAll(v).firstOrNull { m -> dateOf(m) != null && !inParens(v, m.range.first) }
                ?: FULL.findAll(v).firstOrNull { dateOf(it) != null } ?: return v
            return fixTextDates(v.replaceRange(first.range, "${saidDay.year}年${saidDay.monthValue}月${saidDay.dayOfMonth}日"), saidDay)
        }
        // 先删「（…错日期…）」整个括号，再删落单的错日期
        var t = Regex("[（(][^（）()]*?(20\\d{2}\\s*[年\\-/.]\\s*\\d{1,2}\\s*[月\\-/.]\\s*\\d{1,2}\\s*[日号]?)[^（）()]*?[)）]").replace(v) { m ->
            val inner = FULL.find(m.value)
            if (inner != null && dateOf(inner) != saidDay) "" else m.value
        }
        t = FULL.replace(t) { m -> val d = dateOf(m); if (d == null || d == saidDay) m.value else "" }
        return t.replace(Regex("\\s{2,}"), " ").trim()
    }

    private fun inParens(s: String, at: Int): Boolean {
        val open = maxOf(s.lastIndexOf('（', at), s.lastIndexOf('(', at))
        val close = maxOf(s.lastIndexOf('）', at), s.lastIndexOf(')', at))
        return open > close
    }

    /** 提醒时刻：截止前一天 09:00；不够一天就提前 2 小时；已经过去返回 null（不设过期提醒）。 */
    fun reminderTime(dueMillis: Long, nowMillis: Long, zone: java.time.ZoneId): Long? {
        val due = java.time.Instant.ofEpochMilli(dueMillis).atZone(zone)
        val dayBefore = due.toLocalDate().minusDays(1).atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        val candidate = if (dayBefore > nowMillis + 30 * 60_000L) dayBefore else dueMillis - 2 * 3_600_000L
        return candidate.takeIf { it > nowMillis + 60_000L }
    }
}
