package com.hearth.feature.today

import com.hearth.core.model.Reminder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class TodayTagsTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    // 2026-10-01（周四）10:00 北京时间
    private val now = Instant.parse("2026-10-01T02:00:00Z")

    private fun r(id: String, due: String, title: String = "事$id") = Reminder(id = id, title = title, dueAt = due)

    @Test
    fun tagsRecognised() {
        assertEquals(listOf(TodayTag.Pay), tagsOf("交物业费"))
        assertEquals(listOf(TodayTag.Pay, TodayTag.Kids), tagsOf("周五前交研学费 380"))
        assertEquals(listOf(TodayTag.Parcel), tagsOf("去驿站取件"))
        assertEquals(listOf(TodayTag.Health), tagsOf("给孩子约牙医").filter { it == TodayTag.Health })
        assertTrue(tagsOf("随便写点什么").isEmpty())
    }

    @Test
    fun atMostTwoTags() {
        assertTrue(tagsOf("孩子学校开会交学费买药").size <= 2)
    }

    @Test
    fun dayParts() {
        // 10:00 当前；11:00 上午；15:00 下午；20:00 今晚；09:00 已逾期
        assertEquals(DayPart.Overdue, dayPartOf(Instant.parse("2026-10-01T01:00:00Z"), now, zone))
        assertEquals(DayPart.Morning, dayPartOf(Instant.parse("2026-10-01T03:00:00Z"), now, zone))
        assertEquals(DayPart.Afternoon, dayPartOf(Instant.parse("2026-10-01T07:00:00Z"), now, zone))
        assertEquals(DayPart.Evening, dayPartOf(Instant.parse("2026-10-01T12:00:00Z"), now, zone))
    }

    @Test
    fun groupingOrderedAndNoEmptyGroups() {
        val groups = groupByDayPart(
            listOf(
                r("late", "2026-10-01T12:00:00Z"),
                r("over", "2026-10-01T01:00:00Z"),
                r("pm2", "2026-10-01T09:00:00Z"),
                r("pm1", "2026-10-01T07:00:00Z"),
            ),
            now,
            zone,
        )
        assertEquals(listOf(DayPart.Overdue, DayPart.Afternoon, DayPart.Evening), groups.map { it.first })
        assertEquals(listOf("pm1", "pm2"), groups[1].second.map { it.id })
    }

    @Test
    fun snoozeTonightIs1900() {
        // 10:00 → 19:00 = 540 分钟
        assertEquals(540, snoozeMinutes(SnoozePreset.Tonight, now, zone))
    }

    @Test
    fun snoozeTonightAfter1900FallsBackToTwoHours() {
        val late = Instant.parse("2026-10-01T12:30:00Z") // 20:30
        assertEquals(120, snoozeMinutes(SnoozePreset.Tonight, late, zone))
    }

    @Test
    fun snoozeTomorrowMorning() {
        // 10:00 → 次日 08:30 = 22.5 小时 = 1350 分钟
        assertEquals(1350, snoozeMinutes(SnoozePreset.TomorrowMorning, now, zone))
    }

    @Test
    fun snoozeWeekendGoesToSaturday() {
        // 周四 10:00 → 周六 09:00 = 47 小时 = 2820 分钟
        assertEquals(2820, snoozeMinutes(SnoozePreset.Weekend, now, zone))
    }

    @Test
    fun snoozeWeekendOnSaturdayAfter9GoesNextWeek() {
        val sat = Instant.parse("2026-10-03T05:00:00Z") // 周六 13:00
        val minutes = snoozeMinutes(SnoozePreset.Weekend, sat, zone)
        assertEquals(7 * 24 * 60 - 4 * 60, minutes)
    }

    @Test
    fun suggestions() {
        assertTrue(suggestionsFor(0, 0, 10, false).isEmpty())
        assertEquals("snooze_overdue_tonight", suggestionsFor(3, 0, 10, false).first().id)
        assertTrue(suggestionsFor(1, 0, 22, false).any { it.id == "snooze_overdue_tomorrow" })
        assertTrue(suggestionsFor(0, 2, 10, true).map { it.id }.containsAll(listOf("open_pending", "open_mind")))
        assertTrue(suggestionsFor(0, 0, 21, false).any { it.id == "review_today" })
    }
}
