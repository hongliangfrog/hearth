package com.hearth.core.data.knowledge

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

/**
 * 问题里的时间表达 → 日期区间（ONDEVICE §5.3 第 1 步）。
 *
 * 纯向量检索对「国庆」「上周末」这类说法不敏感（电脑端实测：问「国庆我们去哪了」召回的全是 8 月片段），
 * 所以先把时间说法翻成区间，检索时命中区间的段大幅加分。认不出就返回 null，不影响原检索。
 * 「过去」优先：今天是 10 月 17 日问「国庆」指今年 10/1–10/7；今天是 9 月问「国庆」指去年的。
 */
object TimeExpr {
    data class Range(val from: LocalDate, val to: LocalDate, val label: String) {
        fun contains(d: LocalDate) = !d.isBefore(from) && !d.isAfter(to)
    }

    /** 中秋、春节、端午按年份查表（农历节日没有公式可算）。 */
    private val LUNAR = mapOf(
        "中秋" to mapOf(2024 to "2024-09-17", 2025 to "2025-10-06", 2026 to "2026-09-25", 2027 to "2027-09-15"),
        "春节" to mapOf(2024 to "2024-02-10", 2025 to "2025-01-29", 2026 to "2026-02-17", 2027 to "2027-02-06"),
        "端午" to mapOf(2024 to "2024-06-10", 2025 to "2025-05-31", 2026 to "2026-06-19", 2027 to "2027-06-09"),
    )

    private val YMD = Regex("(20\\d{2})[-/.年](\\d{1,2})[-/.月](\\d{1,2})")
    private val MD = Regex("(\\d{1,2})月(\\d{1,2})[日号]")
    private val M = Regex("(\\d{1,2})月(份)?")

    fun parse(text: String, today: LocalDate): Range? {
        YMD.find(text)?.let { m ->
            val d = runCatching { LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull()
            if (d != null) return Range(d, d, d.toString())
        }
        MD.find(text)?.let { m ->
            val d = pastDate(today, m.groupValues[1].toInt(), m.groupValues[2].toInt())
            if (d != null) return Range(d, d, d.toString())
        }
        when {
            "国庆" in text || "十一假期" in text || "十一长假" in text -> {
                val y = if (today.isBefore(LocalDate.of(today.year, 10, 1))) today.year - 1 else today.year
                return Range(LocalDate.of(y, 10, 1), LocalDate.of(y, 10, 8), "国庆")
            }
            "元旦" in text -> {
                val y = today.year
                return Range(LocalDate.of(y, 1, 1), LocalDate.of(y, 1, 3), "元旦")
            }
            "五一" in text || "劳动节" in text -> {
                val y = if (today.isBefore(LocalDate.of(today.year, 5, 1))) today.year - 1 else today.year
                return Range(LocalDate.of(y, 5, 1), LocalDate.of(y, 5, 5), "五一")
            }
        }
        for ((name, table) in LUNAR) {
            if (name !in text) continue
            val day = table[today.year]?.let(LocalDate::parse)?.takeIf { !it.isAfter(today) }
                ?: table[today.year - 1]?.let(LocalDate::parse)
                ?: continue
            return Range(day.minusDays(1), day.plusDays(3), name)
        }
        if ("今天" in text) return Range(today, today, "今天")
        if ("昨天" in text) return today.minusDays(1).let { Range(it, it, "昨天") }
        if ("前天" in text) return today.minusDays(2).let { Range(it, it, "前天") }
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        if ("上周末" in text || "上个周末" in text) return Range(monday.minusDays(2), monday.minusDays(1), "上周末")
        if ("上周" in text || "上星期" in text || "上个星期" in text) return Range(monday.minusDays(7), monday.minusDays(1), "上周")
        if ("这周" in text || "本周" in text || "这星期" in text) return Range(monday, today, "本周")
        if ("周末" in text) {
            val sat = if (today.dayOfWeek >= DayOfWeek.SATURDAY) monday.plusDays(5) else monday.minusDays(2)
            return Range(sat, sat.plusDays(1), "周末")
        }
        if ("上个月" in text || "上月" in text) {
            val first = today.withDayOfMonth(1).minusMonths(1)
            return Range(first, first.with(TemporalAdjusters.lastDayOfMonth()), "上个月")
        }
        if ("这个月" in text || "本月" in text) return Range(today.withDayOfMonth(1), today, "本月")
        if ("去年" in text) return Range(LocalDate.of(today.year - 1, 1, 1), LocalDate.of(today.year - 1, 12, 31), "去年")
        M.find(text)?.let { m ->
            val month = m.groupValues[1].toInt()
            if (month in 1..12) {
                val y = if (month > today.monthValue) today.year - 1 else today.year
                val first = LocalDate.of(y, month, 1)
                return Range(first, first.with(TemporalAdjusters.lastDayOfMonth()), "${month}月")
            }
        }
        return null
    }

    private fun pastDate(today: LocalDate, month: Int, day: Int): LocalDate? {
        val d = runCatching { LocalDate.of(today.year, month, day) }.getOrNull() ?: return null
        return if (d.isAfter(today.plusDays(60))) d.minusYears(1) else d
    }
}
