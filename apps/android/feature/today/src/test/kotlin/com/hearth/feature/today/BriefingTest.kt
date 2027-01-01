package com.hearth.feature.today

import com.hearth.core.model.CalendarEvent
import com.hearth.core.model.Reminder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class BriefingTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    // 2026-10-01 10:00 北京时间
    private val now = Instant.parse("2026-10-01T02:00:00Z")

    private fun r(id: String, due: String, title: String = "事$id") = Reminder(id = id, title = title, dueAt = due)

    @Test
    fun periods() {
        assertEquals(BriefPeriod.Morning, briefPeriod(7))
        assertEquals(BriefPeriod.Noon, briefPeriod(13))
        assertEquals(BriefPeriod.Evening, briefPeriod(19))
        assertEquals(BriefPeriod.Night, briefPeriod(23))
        assertEquals(BriefPeriod.Night, briefPeriod(2))
    }

    @Test
    fun calmDay() {
        val b = computeTimelineBrief(emptyList(), emptyList(), 0, now, zone)
        assertEquals("今天没有要操心的", b.headline)
        assertTrue(b.nodes.isEmpty())
        assertNull(b.action)
    }

    @Test
    fun calmTodayButSomethingTomorrowSaysWhatIsNext() {
        // 走查：明早 8 点有提醒，卡片却写「没有提醒，也没有日程」
        val b = computeTimelineBrief(listOf(r("1", "2026-10-02T00:00:00Z", "吃药")), emptyList(), 0, now, zone)
        assertEquals("今天没有要操心的", b.headline)
        assertEquals("下一件：明天 08:00 吃药。", b.detail)
    }

    @Test
    fun overdueOffersSnoozeToTonight() {
        val b = computeTimelineBrief(listOf(r("a", "2026-10-01T01:00:00Z", "交物业费")), emptyList(), 1, now, zone)
        assertEquals("有 1 件事已经过了时间", b.headline)
        assertTrue(b.detail.contains("交物业费"))
        assertTrue(b.detail.contains("1 件等你确认"))
        val a = b.action as BriefAction.SnoozeOverdue
        assertEquals(SnoozePreset.Tonight, a.preset)
        assertEquals("逾期的推到今晚", a.label)
    }

    @Test
    fun overdueLateAtNightOffersTomorrowMorning() {
        val late = Instant.parse("2026-10-01T13:00:00Z") // 21:00
        val b = computeTimelineBrief(listOf(r("a", "2026-10-01T01:00:00Z")), emptyList(), 0, late, zone)
        assertEquals(SnoozePreset.TomorrowMorning, (b.action as BriefAction.SnoozeOverdue).preset)
    }

    @Test
    fun nextUpIsMarkedCurrentAndCompletable() {
        val b = computeTimelineBrief(
            listOf(r("a", "2026-10-01T07:00:00Z", "接孩子"), r("b", "2026-10-01T10:00:00Z", "吃药")),
            emptyList(), 0, now, zone,
        )
        assertEquals("下一件：接孩子", b.headline)
        assertEquals(2, b.nodes.size)
        assertTrue(b.nodes[0].current)
        assertFalse(b.nodes[1].current)
        assertTrue(b.detail.contains("之后还有 1 件"))
        val a = b.action as BriefAction.CompleteNext
        assertEquals("a", a.reminder.id)
    }

    @Test
    fun eventsMixedInOrder() {
        val ev = CalendarEvent("e1", "家长会", startAt = "2026-10-01T05:00:00Z", endAt = "2026-10-01T06:00:00Z")
        val b = computeTimelineBrief(listOf(r("a", "2026-10-01T09:00:00Z", "买菜")), listOf(ev), 0, now, zone)
        assertEquals(listOf("家长会", "买菜"), b.nodes.map { it.title })
        assertTrue(b.nodes[0].current)
        // 日程不是提醒，不能“办完了”，改为看全部
        assertTrue(b.action is BriefAction.OpenReminders)
    }

    @Test
    fun tomorrowRemindersNotOnTimeline() {
        val b = computeTimelineBrief(listOf(r("a", "2026-10-02T02:00:00Z")), emptyList(), 0, now, zone)
        assertTrue(b.nodes.isEmpty())
    }

    @Test
    fun nodeLimitKeepsCurrentAndFuture() {
        val many = (1..9).map { i -> r("$i", "2026-10-01T${(2 + i).toString().padStart(2, '0')}:00:00Z", "事$i") }
        val nodes = computeTimelineBrief(many, emptyList(), 0, now, zone).nodes
        assertEquals(5, nodes.size)
        assertEquals(1, nodes.count { it.current })
        // 超出上限时留的是「眼下最近的一段」：从当前那件往后数 5 个，而不是把一天尾巴上的五件留下。
        // （这条是设计决定，与 Briefing 里「优先留下当前及之后」那句注释一致：
        // 时间线是给主人看接下来要做什么，跳到晚上七点就没有意义了。）
        assertEquals("事1", nodes.first().title)
        assertTrue(nodes.none { it.title == "事9" })
    }

    @Test
    fun setupChecklist() {
        val s = setupSteps(3, 20, onDuty = false)
        assertFalse(setupComplete(s))
        assertEquals(3, s.size)
        assertFalse(s[0].done)
        assertTrue(s[0].detail.contains("3 / 20"))
        val all = setupSteps(20, 20, onDuty = true)
        assertTrue(setupComplete(all))
        assertNotNull(all.first())
        // 还在检查时不算完成
        assertFalse(setupSteps(0, 0, true)[0].done)
    }

    // 提醒双保险的前提（需求 15.6）：闹钟权限与电池优化都归到「允许准时提醒」这一步
    @Test
    fun alarmStep() {
        val noAlarm = setupSteps(20, 20, onDuty = true, alarmsAllowed = false)
        val alarms = noAlarm.first { it.id == "alarms" }
        assertFalse(alarms.done)
        assertTrue(alarms.detail.contains("晚几分钟"))
        // 闹钟给了但省电模式会压住
        val battery = setupSteps(20, 20, onDuty = true, alarmsAllowed = true, batteryOk = false)
        assertFalse(battery.first { it.id == "alarms" }.done)
        assertTrue(battery.first { it.id == "alarms" }.detail.contains("省电模式"))
        // 两项都好：整张清单完成
        assertTrue(setupComplete(setupSteps(20, 20, onDuty = true, alarmsAllowed = true, batteryOk = true)))
    }

    // 简报时段开关（需求 11.6、W7.5）
    @Test
    fun headingFollowsSwitches() {
        val all = setOf("morning", "noon", "evening")
        assertEquals("晨间简报", briefHeading(briefPeriod(7), all))
        // 关掉晨间，早上就不显时段标题
        assertNull(briefHeading(briefPeriod(7), setOf("noon", "evening")))
        // 睡前回顾没有开关，一直显
        assertEquals("睡前回顾", briefHeading(briefPeriod(23), emptySet()))
        assertEquals(listOf(BriefPeriod.Morning, BriefPeriod.Noon, BriefPeriod.Evening), togglablePeriods)
        assertEquals("morning", BriefPeriod.Morning.keyName)
    }
}
