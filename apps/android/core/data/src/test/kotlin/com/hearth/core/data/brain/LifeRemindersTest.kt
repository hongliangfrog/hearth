package com.hearth.core.data.brain

import com.hearth.core.data.knowledge.LocalTools
import com.hearth.core.model.Repeat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** 生活打磨 P1 / P2：证件到期分级催办、生日纪念日每年提醒、提醒的重复参数。 */
class LifeRemindersTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private fun ms(s: String) = LocalDateTime.parse(s).atZone(zone).toInstant().toEpochMilli()
    private val now = ms("2026-10-29T10:00:00")

    @Test fun `证件到期按 60 30 7 天催，普通事务仍按 3 1 当天`() {
        fun stage(due: String, mk: String) = Matters.stageFor(ms(due), now, zone, mk)
        assertEquals(0, stage("2027-01-15T00:00:00", Matters.EXPIRY))  // 78 天
        assertEquals(1, stage("2026-12-20T00:00:00", Matters.EXPIRY))  // 52 天
        assertEquals(2, stage("2026-11-20T00:00:00", Matters.EXPIRY))  // 22 天
        assertEquals(3, stage("2026-11-03T00:00:00", Matters.EXPIRY))  // 5 天
        assertEquals(4, stage("2026-10-28T00:00:00", Matters.EXPIRY))
        assertEquals(0, stage("2026-11-20T00:00:00", "bill"))
        assertEquals(1, stage("2026-11-01T00:00:00", "bill"))
        assertTrue(Matters.stageText(2, Matters.EXPIRY).contains("续办"))
    }

    @Test fun `生日纪念日的识别`() {
        assertTrue(Celebrations.isCelebration("家人", "妈妈生日"))
        assertTrue(Celebrations.isCelebration("纪念日", "结婚十周年"))
        assertFalse(Celebrations.isCelebration("证件", "护照有效期"))
    }

    @Test fun `下一次出现：今年还没到用今年，过了用明年，2 月 29 日平年按 28 日`() {
        assertEquals("2026-12-12", Celebrations.nextOccurrence(ms("1960-12-12T00:00:00"), now, zone).toString())
        assertEquals("2027-03-12", Celebrations.nextOccurrence(ms("1960-03-12T00:00:00"), now, zone).toString())
        assertEquals("2026-10-29", Celebrations.nextOccurrence(ms("1990-10-29T00:00:00"), now, zone).toString())
        assertEquals("2027-02-28", Celebrations.nextOccurrence(ms("2024-02-29T00:00:00"), now, zone).toString())
    }

    @Test fun `两条提醒：提前一周晚上 8 点、当天早上 8 点半，过去了的顺延一年`() {
        assertEquals("2026-12-05 20:00" to "2026-12-12 08:30", Celebrations.reminderTimes(ms("1960-12-12T00:00:00"), now, zone))
        // 今天就是生日、早上 8:30 已过：当天那条顺延到明年；提前一周那条也已过 → 明年
        assertEquals("2027-10-22 20:00" to "2027-10-29 08:30", Celebrations.reminderTimes(ms("1990-10-29T00:00:00"), now, zone))
        // 5 天后的纪念日：提前一周已过 → 明年，当天的还在今年
        assertEquals("2027-10-27 20:00" to "2026-11-03 08:30", Celebrations.reminderTimes(ms("2016-11-03T00:00:00"), now, zone))
    }

    @Test fun `提醒的重复参数`() {
        assertEquals(Repeat.Yearly, LocalTools.repeatOf("yearly"))
        assertEquals(Repeat.Monthly, LocalTools.repeatOf("每月"))
        assertEquals(Repeat.Daily, LocalTools.repeatOf(" DAILY "))
        assertEquals(Repeat.None, LocalTools.repeatOf(null))
        assertEquals(Repeat.None, LocalTools.repeatOf("隔天"))
    }
}

class WeekValueTest {
    @Test fun `这周替你做了什么：只写有的项`() {
        val w = WeekValue(autoTxns = 12, autoTxnCents = 123_450, capturedMatters = 3, mattersDone = 2, remindersFired = 5, fraudWarned = 1, chargeAlerts = 0, factsSaved = 0)
        assertEquals("这周替你：从短信自动记账 12 笔（支出 1234.50 元），记下 3 件要办的事，按时提醒 5 次，拦下 1 条像诈骗的消息。你办完了 2 件事。", w.line())
        assertEquals(21, w.total)
    }

    @Test fun `什么都没做时如实说`() {
        val w = WeekValue(0, 0, 0, 0, 0, 0, 0, 0)
        assertTrue(w.line().startsWith("这周它没替你做什么事"))
    }
}

class CalendarConflictsTest {
    private val h = 3_600_000L
    private fun ev(t: String, s: Long, e: Long, allDay: Boolean = false) = CalEvent(t, s * h, e * h, null, allDay)

    @Test fun `新日程和已有日程重叠才算，首尾相接和全天的不算`() {
        val events = listOf(ev("开会", 9, 10), ev("接孩子", 17, 18), ev("妈妈生日", 0, 24, allDay = true))
        assertEquals(listOf("开会"), CalendarConflicts.overlapping(events, (9.5 * h).toLong(), (10.5 * h).toLong()).map { it.title })
        assertTrue(CalendarConflicts.overlapping(events, 10 * h, 11 * h).isEmpty())
        assertTrue(CalendarConflicts.overlapping(events, 12 * h, 13 * h).isEmpty())
    }

    @Test fun `已有日程里两两撞车`() {
        val events = listOf(ev("家长会", 19, 21), ev("和朋友吃饭", 20, 22), ev("健身", 7, 8), ev("早会", 8, 9))
        val p = CalendarConflicts.pairs(events).map { it.first.title to it.second.title }
        assertEquals(listOf("家长会" to "和朋友吃饭"), p)
    }
}
