package com.hearth.core.data.offline

/*
 * 一句话建提醒的本地解析（docs/R05_PLAN.md W11.3，任务 21.2）。
 *
 * 这是 packages/butler/src/quick-reminder.ts 的**逐条对照移植**：
 * 同一个输入，离线时的手机和在线时的服务端必须给出同样的 (标题, 时刻, 重复)，
 * 否则主人离线说的一句话联网后会变成另一件事。黄金样例表见 QuickReminderGolden.kt，
 * 两端共用同一批输入输出（Property 7）。
 *
 * 规矩：只认带触发词（提醒 / 叫我 / 记得 / 别忘了…）且能解析出时间的句子，其余一律返回 null，
 * 交回正常的对话流程 —— 宁可不建，也不要建错（需求 21.3）。
 */

import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

enum class QuickRepeat { None, Daily, Weekly, Monthly, Yearly }

data class QuickReminder(
    val title: String,
    val dueAt: ZonedDateTime,
    val repeat: QuickRepeat,
) {
    /** 与服务端 `formatLocal(d, tz).slice(0,16)` 一字不差的展示串。 */
    val localText: String get() = dueAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
}

object QuickReminderParser {

    private val TRIGGER = Regex("(提醒我|提醒一下|提醒|叫我|喊我|记得|别忘了|不要忘了)")
    private val CN_DIGIT = mapOf(
        "零" to 0.0, "〇" to 0.0, "一" to 1.0, "二" to 2.0, "两" to 2.0, "三" to 3.0,
        "四" to 4.0, "五" to 5.0, "六" to 6.0, "七" to 7.0, "八" to 8.0, "九" to 9.0,
    )
    private const val NUM = "(\\d{1,2}|[零〇一二两三四五六七八九十]{1,3})"
    private val WEEKDAY = mapOf("一" to 1, "二" to 2, "三" to 3, "四" to 4, "五" to 5, "六" to 6, "日" to 7, "天" to 7)

    /** 「十二」「二十五」「3」「两」→ 数字；认不出来返回 NaN（与服务端 cnNumber 同）。 */
    fun cnNumber(s: String): Double {
        if (Regex("^\\d+$").matches(s)) return s.toDouble()
        if (s == "十") return 10.0
        val m = Regex("^([一二两三四五六七八九])?十([一二三四五六七八九])?$").find(s)
        if (m != null) {
            val tens = m.groupValues[1].ifEmpty { null }?.let { CN_DIGIT[it] ?: 0.0 } ?: 1.0
            val ones = m.groupValues[2].ifEmpty { null }?.let { CN_DIGIT[it] ?: 0.0 } ?: 0.0
            return tens * 10 + ones
        }
        if (s.length == 1) CN_DIGIT[s]?.let { return it }
        return Double.NaN
    }

    private data class Local(val year: Int, val month: Int, val day: Int)

    private fun addDays(d: Local, n: Long): Local {
        val t = LocalDate.of(d.year, d.month, d.day).plusDays(n)
        return Local(t.year, t.monthValue, t.dayOfMonth)
    }

    /** ISO 星期：周一 = 1 … 周日 = 7。 */
    private fun isoWeekday(d: Local): Int = LocalDate.of(d.year, d.month, d.day).dayOfWeek.value

    private fun nextMonth(d: Local, day: Int): Local {
        var month = d.month + 1
        var year = d.year
        if (month > 12) {
            month = 1
            year++
        }
        return Local(year, month, day)
    }

    /**
     * @param now 主人的「现在」（带时区），服务端用的是 Date + timeZone 字符串
     * @param zone 主人的时区，决定「明天早上 8 点」到底是哪一刻
     */
    fun parse(text: String, now: ZonedDateTime, zone: ZoneId = now.zone): QuickReminder? {
        val raw = text
            .replace(Regex("\\s+"), " ")
            .replace(Regex("(\\d)\\s+(?=[点时分号日月:：]|个|小时|分钟)"), "$1")
            .replace(Regex("([点月])\\s+(?=\\d)"), "$1")
            .trim()
        if (!TRIGGER.containsMatchIn(raw) || raw.length > 200) return null

        var rest = raw
        // 命中就把这段从 rest 里摘掉（两端同一个「摘除 + 补空格」写法，标题才对得上）
        fun cut(re: Regex): MatchResult? {
            val m = re.find(rest) ?: return null
            rest = rest.substring(0, m.range.first) + " " + rest.substring(m.range.last + 1)
            return m
        }

        val today = Local(now.year, now.monthValue, now.dayOfMonth)

        // ---- 相对时间：N 分钟后 / N 小时后 / 半小时后 ----
        val rel = cut(Regex("(半|${NUM}个?半?)(分钟|分|小时|个小时|钟头|个钟头)(之后|以后|后)"))
        if (rel != null) {
            val unitIsHour = Regex("时|钟头").containsMatchIn(rel.groupValues[3])
            var n = if (rel.groupValues[1] == "半") 0.5 else cnNumber(rel.groupValues[2].replace(Regex("个|半"), ""))
            if (rel.groupValues[1] != "半" && Regex("半").containsMatchIn(rel.groupValues[1])) n += 0.5
            if (!n.isFinite() || n <= 0) return null
            val ms = (if (unitIsHour) 3_600_000.0 else 60_000.0) * n
            val title = cleanTitle(rest)
            if (title.isEmpty()) return null
            // ZonedDateTime 没有 plusMillis（那是 Instant 上的），只有 plus(amount, unit)
            return QuickReminder(title, now.plus(ms.toLong(), ChronoUnit.MILLIS), QuickRepeat.None)
        }

        // ---- 重复 ----
        var repeat = QuickRepeat.None
        var date: Local? = null
        var weekdayTarget: Int? = null
        var monthDay: Double? = null

        if (cut(Regex("每天|每日|天天")) != null) repeat = QuickRepeat.Daily
        val everyWeek = cut(Regex("每(?:个)?(?:周|星期|礼拜)([一二三四五六日天])"))
        if (everyWeek != null) {
            repeat = QuickRepeat.Weekly
            weekdayTarget = WEEKDAY[everyWeek.groupValues[1]]
        }
        val everyMonth = cut(Regex("每(?:个)?月$NUM(?:号|日)"))
        if (everyMonth != null) {
            repeat = QuickRepeat.Monthly
            monthDay = cnNumber(everyMonth.groupValues[1])
        }
        if (cut(Regex("每年")) != null) repeat = QuickRepeat.Yearly

        // ---- 日期 ----
        var period: Period? = null
        val combo = cut(Regex("(今晚|明早|明晚|今早)"))
        if (combo != null) {
            val w = combo.groupValues[1]
            date = if (w.startsWith("明")) addDays(today, 1) else today
            period = if (w.endsWith("早")) Period.Morning else Period.Evening
        }
        val dayWord = cut(Regex("(大后天|后天|明天|今天)"))
        if (dayWord != null) {
            val offsets = mapOf("今天" to 0L, "明天" to 1L, "后天" to 2L, "大后天" to 3L)
            date = addDays(today, offsets[dayWord.groupValues[1]] ?: 0L)
        }
        val week = cut(Regex("(下下|下个?|这个?|本)?(?:周|星期|礼拜)([一二三四五六日天])"))
        if (week != null && weekdayTarget == null) {
            val target = WEEKDAY[week.groupValues[2]] ?: 1
            val cur = isoWeekday(today)
            val prefix = week.groupValues[1]
            var diff = target - cur
            when {
                prefix.startsWith("下下") -> diff += 14
                prefix.startsWith("下") -> diff += 7
                diff < 0 -> diff += 7 // 「周五」：本周已过则下周
            }
            date = addDays(today, diff.toLong())
        }
        val md = cut(Regex("${NUM}月${NUM}(?:号|日)"))
        if (md != null) {
            val month = cnNumber(md.groupValues[1])
            val day = cnNumber(md.groupValues[2])
            if (month in 1.0..12.0 && day in 1.0..31.0) {
                var year = today.year
                if (month < today.month || (month == today.month.toDouble() && day < today.day)) year++
                date = Local(year, month.toInt(), day.toInt())
            }
        } else if (monthDay == null) {
            val dOnly = cut(Regex("$NUM(?:号|日)(?!子)"))
            if (dOnly != null) {
                val day = cnNumber(dOnly.groupValues[1])
                if (day in 1.0..31.0) {
                    var month = today.month
                    var year = today.year
                    if (day < today.day) {
                        month++
                        if (month > 12) {
                            month = 1
                            year++
                        }
                    }
                    date = Local(year, month, day.toInt())
                }
            }
        }

        // ---- 时段与时刻 ----
        val p = cut(Regex("(早上|早晨|清早|上午|中午|下午|傍晚|晚上|夜里|凌晨)"))
        if (p != null) {
            val w = p.groupValues[1]
            period = when {
                Regex("早|上午|凌晨").containsMatchIn(w) -> Period.Morning
                w == "中午" -> Period.Noon
                w == "下午" -> Period.Afternoon
                else -> Period.Evening
            }
            if (w == "凌晨") period = null
        }
        var hour: Double? = null
        var minute = 0.0
        val colon = cut(Regex("(\\d{1,2})[:：](\\d{2})"))
        if (colon != null) {
            hour = colon.groupValues[1].toDoubleOrNull()
            minute = colon.groupValues[2].toDoubleOrNull() ?: 0.0
        } else {
            val hm = cut(Regex("${NUM}(?:点|时)(半|一刻|三刻|${NUM}分?)?"))
            if (hm != null) {
                hour = cnNumber(hm.groupValues[1])
                val tail = hm.groupValues[2]
                minute = when (tail) {
                    "半" -> 30.0
                    "一刻" -> 15.0
                    "三刻" -> 45.0
                    // 只说了「8 点」：后面那个可选组根本没参与，tail 是空串。
                    // TS 那边靠 `else if (tail)` 走不进去，minute 保持 0；
                    // 这里不单独拦一下就会去算 cnNumber("") → NaN，整句被判成解析失败。
                    "" -> 0.0
                    else -> hm.groups[3]?.value?.takeIf { it.isNotEmpty() }?.let { cnNumber(it) }
                        ?: cnNumber(tail.replace("分", ""))
                }
            }
        }
        if (hour != null) {
            if (!hour.isFinite() || hour > 24 || !minute.isFinite() || minute > 59) return null
            var h = hour
            if ((period == Period.Afternoon || period == Period.Evening) && h < 12) h += 12
            if (period == Period.Noon && h < 11) h += 12
            if (h == 24.0) h = 0.0
            hour = h
        } else if (period != null) {
            hour = when (period) {
                Period.Morning -> 8.0
                Period.Noon -> 12.0
                Period.Afternoon -> 15.0
                Period.Evening -> 20.0
            }
        }

        val hasWhen = date != null || hour != null || repeat != QuickRepeat.None
        if (!hasWhen) return null

        // 重复规则下推算首个日期（先取成只读局部变量，免得在 lambda 里 smart cast 不上）
        val wd = weekdayTarget
        val mdy = monthDay
        val firstDay = date ?: when {
            wd != null -> addDays(today, ((wd - isoWeekday(today) + 7) % 7).toLong())
            mdy != null && mdy >= 1 && mdy <= 31 -> {
                val d = Local(today.year, today.month, mdy.toInt())
                if (mdy < today.day) nextMonth(today, mdy.toInt()) else d
            }
            else -> today
        }
        val h = (hour ?: 9.0).toInt()
        val m = minute.toInt()
        var due = ZonedDateTime.of(firstDay.year, firstDay.month, firstDay.day, h, m, 0, 0, zone)
        // 已经过去：今天的时刻顺延到明天；重复规则顺延一个周期
        if (due.isBefore(now) || due.isEqual(now)) {
            val step = when (repeat) {
                QuickRepeat.Weekly -> 7L
                QuickRepeat.Monthly, QuickRepeat.Yearly -> 0L
                else -> 1L
            }
            val dayWordText = dayWord?.groupValues?.get(1)
            when {
                step > 0 && (dayWord == null || dayWordText == "今天") && md == null && week == null -> {
                    val nd = addDays(firstDay, step)
                    due = ZonedDateTime.of(nd.year, nd.month, nd.day, h, m, 0, 0, zone)
                }
                step == 0L && repeat == QuickRepeat.Monthly -> {
                    val nd = nextMonth(firstDay, firstDay.day)
                    due = ZonedDateTime.of(nd.year, nd.month, nd.day, h, m, 0, 0, zone)
                }
                // 明确给了过去的日期，交给待办处理，不建提醒
                else -> return null
            }
        }

        val title = cleanTitle(rest)
        if (title.isEmpty()) return null
        return QuickReminder(title, due, repeat)
    }

    private enum class Period { Morning, Noon, Afternoon, Evening }

    /** 去掉触发词、语气词与多余标点，剩下的就是要做的事（与服务端 cleanTitle 同序）。 */
    private fun cleanTitle(rest: String): String = rest
        .replaceFirst(TRIGGER, " ")
        .replace(Regex("(的时候|时候)"), " ")
        .replace(Regex("[，。,.!！~～]+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
        // 语气词在 trim 之后剥（与服务端同一顺序）：cut() 摘词后必留一个前导空格，
        // 放在 trim 之前那句 `^(请|帮我…)` 永远匹不到。
        .replaceFirst(Regex("^(请|帮我|麻烦|你)+\\s*"), "")
        .replaceFirst(Regex("^(要|去|该|得|在|的|把)\\s*"), "")
        .replaceFirst(Regex("(一下|哦|啊|呀|吧)$"), "")
        .trim()
        .take(60)
}
