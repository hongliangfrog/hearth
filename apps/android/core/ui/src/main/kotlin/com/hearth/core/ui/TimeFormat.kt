package com.hearth.core.ui

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * 时间格式化：服务端返回 UTC ISO 8601，按家庭时区显示（不是手机时区，避免出差时时间错乱）。
 */
class TimeFormat(timezone: String, private val clock: () -> Instant = Instant::now) {
    val zone: ZoneId = runCatching { ZoneId.of(timezone) }.getOrDefault(ZoneId.systemDefault())

    private val hm = DateTimeFormatter.ofPattern("HH:mm", Locale.CHINA)
    private val md = DateTimeFormatter.ofPattern("M月d日", Locale.CHINA)
    private val mdw = DateTimeFormatter.ofPattern("M月d日 EEEE", Locale.CHINA)
    private val ymd = DateTimeFormatter.ofPattern("yyyy年M月d日", Locale.CHINA)

    fun parse(iso: String): ZonedDateTime? = runCatching { Instant.parse(iso).atZone(zone) }.getOrNull()

    fun now(): ZonedDateTime = clock().atZone(zone)

    fun today(): LocalDate = now().toLocalDate()

    /** “今天”页顶部的日期：9月28日 星期一 */
    fun todayLabel(): String = now().format(mdw)

    /** 早上好 / 中午好 / 下午好 / 晚上好 */
    fun greeting(): String = when (now().hour) {
        in 5..10 -> "早上好"
        in 11..12 -> "中午好"
        in 13..17 -> "下午好"
        in 18..22 -> "晚上好"
        else -> "夜深了"
    }

    fun time(iso: String): String = parse(iso)?.format(hm) ?: ""

    /** 相对日期：今天 / 明天 / 后天 / 周三 / 10月1日 / 2027年1月1日 */
    fun relativeDay(date: LocalDate): String {
        val today = today()
        val days = ChronoUnit.DAYS.between(today, date)
        return when {
            days == 0L -> "今天"
            days == 1L -> "明天"
            days == 2L -> "后天"
            days == -1L -> "昨天"
            days in 3..6 -> date.format(DateTimeFormatter.ofPattern("EEEE", Locale.CHINA))
            date.year == today.year -> date.format(md)
            else -> date.format(ymd)
        }
    }

    /** 提醒时间：今天 09:00 / 明天 18:30 / 10月1日 09:00 */
    fun dueLabel(iso: String): String {
        val t = parse(iso) ?: return ""
        return "${relativeDay(t.toLocalDate())} ${t.format(hm)}"
    }

    /** 列表中的更新时间：刚刚 / 5 分钟前 / 14:20 / 昨天 / 9月20日 */
    fun ago(iso: String): String {
        val t = parse(iso) ?: return ""
        val minutes = Duration.between(t, now()).toMinutes()
        return when {
            minutes < 1 -> "刚刚"
            minutes < 60 -> "$minutes 分钟前"
            t.toLocalDate() == today() -> t.format(hm)
            else -> relativeDay(t.toLocalDate())
        }
    }

    /** 发给服务端的本地时间：YYYY-MM-DD HH:mm（按家庭时区解释） */
    fun toServerLocal(dateTime: LocalDateTime): String =
        dateTime.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))

    fun isOverdue(iso: String): Boolean = parse(iso)?.isBefore(now()) ?: false
}
