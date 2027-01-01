package com.hearth.feature.reminders

import com.hearth.core.model.Reminder
import com.hearth.core.model.ReminderStatus
import com.hearth.core.ui.TimeFormat
import java.time.DayOfWeek
import java.time.temporal.TemporalAdjusters

enum class ReminderGroup(val title: String) {
    Overdue("已过期"),
    Today("今天"),
    Tomorrow("明天"),
    ThisWeek("本周"),
    Later("以后"),
    Done("已完成"),
}

/** 按“已过期 / 今天 / 明天 / 本周 / 以后 / 已完成”分组（按家庭时区）。已取消的不显示。 */
fun groupReminders(reminders: List<Reminder>, time: TimeFormat): Map<ReminderGroup, List<Reminder>> {
    val now = time.now()
    val today = now.toLocalDate()
    val endOfWeek = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))
    return reminders
        .filter { it.status != ReminderStatus.Cancelled }
        .sortedBy { it.dueAt }
        .groupBy { r ->
            if (r.status == ReminderStatus.Done) return@groupBy ReminderGroup.Done
            val due = time.parse(r.dueAt) ?: return@groupBy ReminderGroup.Later
            val date = due.toLocalDate()
            when {
                due.isBefore(now) -> ReminderGroup.Overdue
                date == today -> ReminderGroup.Today
                date == today.plusDays(1) -> ReminderGroup.Tomorrow
                !date.isAfter(endOfWeek) -> ReminderGroup.ThisWeek
                else -> ReminderGroup.Later
            }
        }
        .mapValues { (group, list) -> if (group == ReminderGroup.Done) list.sortedByDescending { it.updatedAt }.take(20) else list }
        .toSortedMap(compareBy { it.ordinal })
}
