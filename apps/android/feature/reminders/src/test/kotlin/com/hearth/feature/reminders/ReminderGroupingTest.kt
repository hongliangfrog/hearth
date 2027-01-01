package com.hearth.feature.reminders

import com.hearth.core.model.Reminder
import com.hearth.core.model.ReminderStatus
import com.hearth.core.ui.TimeFormat
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class ReminderGroupingTest {
    // 上海时间 2026-09-28 周一 10:00
    private val time = TimeFormat("Asia/Shanghai") { Instant.parse("2026-09-28T02:00:00Z") }

    private fun r(id: String, due: String, status: ReminderStatus = ReminderStatus.Active) =
        Reminder(id = id, title = id, dueAt = due, status = status)

    @Test
    fun `按相对日期分组并按时间排序`() {
        val groups = groupReminders(
            listOf(
                r("later", "2026-10-20T01:00:00Z"),
                r("overdue", "2026-09-28T01:00:00Z"),
                r("today2", "2026-09-28T12:00:00Z"),
                r("today1", "2026-09-28T03:00:00Z"),
                r("tomorrow", "2026-09-29T01:00:00Z"),
                r("week", "2026-10-03T01:00:00Z"), // 周六
                r("done", "2026-09-27T01:00:00Z", ReminderStatus.Done),
                r("cancelled", "2026-09-29T01:00:00Z", ReminderStatus.Cancelled),
            ),
            time,
        )
        assertEquals(
            listOf(ReminderGroup.Overdue, ReminderGroup.Today, ReminderGroup.Tomorrow, ReminderGroup.ThisWeek, ReminderGroup.Later, ReminderGroup.Done),
            groups.keys.toList(),
        )
        assertEquals(listOf("today1", "today2"), groups[ReminderGroup.Today]?.map { it.id })
        assertEquals(listOf("week"), groups[ReminderGroup.ThisWeek]?.map { it.id })
        // 已取消的不显示
        assertEquals(null, groups.values.flatten().firstOrNull { it.id == "cancelled" })
    }
}
