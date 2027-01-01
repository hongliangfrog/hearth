package com.hearth.feature.today

import com.hearth.core.model.CalendarEvent
import com.hearth.core.model.Reminder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class DayPulseTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    // 2026-10-01 10:00 北京时间
    private val now = Instant.parse("2026-10-01T02:00:00Z")

    private fun r(id: String, due: String) = Reminder(id = id, title = "提醒$id", dueAt = due)

    @Test
    fun calmDay() {
        val p = computeDayPulse(0, emptyList(), emptyList(), now, zone)
        assertEquals("今天很清爽，没有要操心的", p.headline)
        assertNull(p.next)
    }

    @Test
    fun overdueFirst() {
        val p = computeDayPulse(
            pendingCount = 2,
            reminders = listOf(r("a", "2026-10-01T01:00:00Z"), r("b", "2026-10-01T02:30:00Z")),
            events = emptyList(),
            now = now,
            zone = zone,
        )
        assertEquals("1 件已逾期 · 2 件等你拍板 · 今天还剩 1 件", p.headline)
        assertEquals("a", p.next?.reminder?.id)
        assertEquals("已逾期", p.next?.whenLabel)
    }

    @Test
    fun earliestOfReminderAndEvent() {
        val ev = CalendarEvent("e1", "家长会", startAt = "2026-10-01T02:20:00Z", endAt = "2026-10-01T03:00:00Z")
        val p = computeDayPulse(0, listOf(r("b", "2026-10-01T06:30:00Z")), listOf(ev), now, zone)
        assertEquals("家长会", p.next?.title)
        assertEquals("20 分钟后", p.next?.whenLabel)
    }

    @Test
    fun labels() {
        assertEquals("14:30", whenLabel(Instant.parse("2026-10-01T06:30:00Z"), now, zone))
        assertEquals("明天 09:00", whenLabel(Instant.parse("2026-10-02T01:00:00Z"), now, zone))
        assertEquals("10月5日 09:00", whenLabel(Instant.parse("2026-10-05T01:00:00Z"), now, zone))
    }
}
