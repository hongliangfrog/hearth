package com.hearth.core.data.brain

import com.hearth.core.data.knowledge.LocalTools
import com.hearth.core.model.Repeat
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 家人与关系（生活打磨 P2）：生日、纪念日每年都要记得。
 * 档案里记一条「妈妈生日 3 月 12 日」→ 两条每年重复的提醒：提前一周的晚上（留出准备礼物、订餐的时间）和当天早上。
 * 日期计算是纯函数，可单测。
 */
object Celebrations {
    private val WORDS = Regex("生日|纪念日|结婚|忌日|周年|生辰")
    private val FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    fun isCelebration(kind: String, title: String): Boolean = WORDS.containsMatchIn(kind) || WORDS.containsMatchIn(title)

    /** 今年或明年里，这个月日下一次出现的那天（2 月 29 日在平年按 2 月 28 日）。 */
    fun nextOccurrence(dateMillis: Long, nowMillis: Long, zone: ZoneId): LocalDate {
        val d = Instant.ofEpochMilli(dateMillis).atZone(zone).toLocalDate()
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        fun inYear(y: Int): LocalDate = runCatching { LocalDate.of(y, d.month, d.dayOfMonth) }.getOrElse { LocalDate.of(y, d.month, 28) }
        val thisYear = inYear(today.year)
        return if (thisYear.isBefore(today)) inYear(today.year + 1) else thisYear
    }

    /** 两条提醒的时间（本地时间字符串）：提前 7 天 20:00、当天 08:30。已经过去的那条顺延到下一年。 */
    fun reminderTimes(dateMillis: Long, nowMillis: Long, zone: ZoneId): Pair<String, String> {
        val now = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDateTime()
        val day = nextOccurrence(dateMillis, nowMillis, zone)
        var before: LocalDateTime = day.minusDays(7).atTime(20, 0)
        if (!before.isAfter(now)) before = before.plusYears(1)
        var onDay: LocalDateTime = day.atTime(8, 30)
        if (!onDay.isAfter(now)) onDay = onDay.plusYears(1)
        return before.format(FMT) to onDay.format(FMT)
    }

    /** 建好两条每年重复的提醒，返回给主人的补充说明。 */
    suspend fun schedule(title: String, dateMillis: Long, zone: ZoneId, tools: LocalTools): String {
        val t = title.take(30)
        val (before, onDay) = reminderTimes(dateMillis, System.currentTimeMillis(), zone)
        val a = tools.createReminder("下周是$t，要准备礼物或安排吗？", before, zone, Repeat.Yearly)
        val b = tools.createReminder("今天是$t", onDay, zone, Repeat.Yearly)
        return when {
            a.ok && b.ok -> "，每年提前一周和当天都会提醒（已建好，不用再另建提醒）"
            a.ok || b.ok -> "，每年会提醒（有一条没建成）"
            else -> "（提醒没建成：${b.text.take(40)}）"
        }
    }
}
