package com.hearth.feature.today

import com.hearth.core.model.CalendarEvent
import com.hearth.core.model.Reminder
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 今天页顶部“今日脉搏”：一句话结论 + 下一件事（docs/iterations/R001.md）。 */
data class DayPulse(
    val headline: String,
    val next: NextUp?,
    val overdue: Int,
)

/** 下一件事：提醒（可完成、可推迟）或日程（只读）。 */
data class NextUp(
    val title: String,
    /** 倒计时或时刻：“42 分钟后” / “14:30” / “明天 09:00” / “已逾期” */
    val whenLabel: String,
    val reminder: Reminder? = null,
    val event: CalendarEvent? = null,
)

private val HM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

private fun instant(iso: String): Instant? = runCatching { Instant.parse(iso) }.getOrNull()

/** 相对时间标签，纯函数便于测试。 */
internal fun whenLabel(at: Instant, now: Instant, zone: ZoneId): String {
    val minutes = Duration.between(now, at).toMinutes()
    if (at.isBefore(now)) return "已逾期"
    if (minutes < 1) return "马上"
    if (minutes < 60) return "$minutes 分钟后"
    val day = at.atZone(zone).toLocalDate()
    val today = now.atZone(zone).toLocalDate()
    val hm = at.atZone(zone).format(HM)
    return when (day) {
        today -> hm
        today.plusDays(1) -> "明天 $hm"
        else -> "${day.monthValue}月${day.dayOfMonth}日 $hm"
    }
}

/**
 * 计算今日脉搏。
 * @param reminders 即将到来的提醒（含逾期）
 * @param events 今天剩下的日程
 */
fun computeDayPulse(
    pendingCount: Int,
    reminders: List<Reminder>,
    events: List<CalendarEvent>,
    now: Instant,
    zone: ZoneId,
): DayPulse {
    val today = now.atZone(zone).toLocalDate()
    val timed = reminders.mapNotNull { r -> instant(r.dueAt)?.let { r to it } }
    val overdue = timed.filter { it.second.isBefore(now) }
    val todayLeft = timed.count { (_, at) -> !at.isBefore(now) && at.atZone(zone).toLocalDate() == today } +
        events.count { ev -> !ev.allDay && instant(ev.startAt)?.let { !it.isBefore(now) } == true }

    val parts = buildList {
        if (overdue.isNotEmpty()) add("${overdue.size} 件已逾期")
        if (pendingCount > 0) add("$pendingCount 件等你拍板")
        if (todayLeft > 0) add("今天还剩 $todayLeft 件")
    }
    val headline = if (parts.isEmpty()) "今天很清爽，没有要操心的" else parts.joinToString(" · ")

    // 下一件：逾期提醒优先（最早的那条），否则取最早未开始的提醒或日程
    val next: NextUp? = overdue.minByOrNull { it.second }?.let { (r, _) -> NextUp(r.title, "已逾期", reminder = r) }
        ?: run {
            val upcomingR = timed.filter { !it.second.isBefore(now) }.minByOrNull { it.second }
            val upcomingE = events.filter { !it.allDay }
                .mapNotNull { ev -> instant(ev.startAt)?.takeIf { !it.isBefore(now) }?.let { ev to it } }
                .minByOrNull { it.second }
            when {
                upcomingR == null && upcomingE == null -> null
                upcomingE == null || (upcomingR != null && !upcomingR.second.isAfter(upcomingE.second)) ->
                    NextUp(upcomingR!!.first.title, whenLabel(upcomingR.second, now, zone), reminder = upcomingR.first)
                else -> upcomingE!!.let { (ev, at) -> NextUp(ev.title, whenLabel(at, now, zone), event = ev) }
            }
        }
    return DayPulse(headline, next, overdue.size)
}
