package com.hearth.feature.today

import com.hearth.core.model.CalendarEvent
import com.hearth.core.model.PendingAction
import com.hearth.core.model.PendingStatus
import com.hearth.core.model.Reminder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** 今日信息分类（需求 11.1、W7.4）：四类判定与过滤都是纯函数。 */
class InfoClassTest {

    private val now: Instant = Instant.parse("2026-10-07T02:00:00Z")

    private fun item(
        id: String = "x",
        kind: String = "reminder",
        title: String = "交物业费",
        body: String? = null,
        phase: String? = null,
        waitingOn: String? = null,
        overdue: Boolean = false,
    ) = InfoItem(id = id, kind = kind, title = title, body = body, phase = phase, waitingOn = waitingOn, overdue = overdue)

    @Test
    fun pendingIsAlwaysAction() {
        assertEquals(InfoClass.NeedAction, informationClass(item(kind = "pending", title = "请回复确认续费")))
    }

    @Test
    fun waitingMatterIsWaitingOthers() {
        assertEquals(InfoClass.WaitingOthers, informationClass(item(kind = "matter", title = "社保续办", phase = "waiting")))
        assertEquals(InfoClass.WaitingOthers, informationClass(item(kind = "matter", title = "社保续办", waitingOn = "人社局")))
    }

    @Test
    fun replyWordsMeanNeedReply() {
        assertEquals(InfoClass.NeedReply, informationClass(item(title = "回复班主任的消息")))
        assertEquals(InfoClass.NeedReply, informationClass(item(title = "交材料", body = "记得回我一声")))
    }

    @Test
    fun waitPhrasesMeanWaitingOthersEvenForReminders() {
        assertEquals(InfoClass.WaitingOthers, informationClass(item(title = "保险理赔", body = "还在等对方回话")))
    }

    @Test
    fun plainReminderIsFyiAndOverdueIsAction() {
        assertEquals(InfoClass.Fyi, informationClass(item(title = "带伞")))
        assertEquals(InfoClass.NeedAction, informationClass(item(title = "带伞", overdue = true)))
    }

    @Test
    fun vagueWaitIsNotMistakenForWaitingOthers() {
        // “等物业交费”不是等别人回话，别自作聪明
        assertEquals(InfoClass.Fyi, informationClass(item(title = "等物业交费")))
    }

    @Test
    fun todayItemsCoversThreeSources() {
        val pending = listOf(PendingAction(id = "a1", tool = "reminder_create", preview = "建提醒", reason = "明天 09:00", status = PendingStatus.Pending, createdAt = "", expiresAt = ""))
        val reminders = listOf(Reminder(id = "r1", title = "回电妈妈", dueAt = "2026-10-06T01:00:00Z"))
        val events = listOf(CalendarEvent(eventId = "e1", title = "接孩子", startAt = "2026-10-07T09:00:00Z", endAt = "2026-10-07T09:30:00Z"))
        val items = todayInfoItems(pending, reminders, events, now)
        assertEquals(setOf("p:a1", "r:r1", "e:e1"), items.map { it.id }.toSet())
        val byId = items.associateBy { it.id }
        assertEquals(InfoClass.NeedAction, informationClass(byId.getValue("p:a1")))
        assertEquals(InfoClass.NeedReply, informationClass(byId.getValue("r:r1")))
        assertEquals(InfoClass.Fyi, informationClass(byId.getValue("e:e1")))
    }

    @Test
    fun badTimestampIsNotOverdue() {
        val reminders = listOf(Reminder(id = "r9", title = "看牙", dueAt = "不是时间"))
        val items = todayInfoItems(emptyList(), reminders, emptyList(), now)
        assertEquals(InfoClass.Fyi, informationClass(items.first()))
    }

    @Test
    fun filterAndCounts() {
        val items = listOf(
            item("a", kind = "pending"),
            item("b", title = "回复班主任"),
            item("c", title = "带伞", overdue = true),
            item("d", title = "接孩子", kind = "event"),
            item("e", title = "看牙", kind = "event"),
        )
        val counts = infoCounts(items)
        assertEquals(2, counts[InfoClass.Fyi])
        assertEquals(2, counts[InfoClass.NeedAction])
        assertEquals(1, counts[InfoClass.NeedReply])

        // 不选 = 全显；选一类 = 只剩那一类
        assertEquals(items.size, visibleIds(items, null).size)
        assertEquals(setOf("b"), visibleIds(items, InfoClass.NeedReply))
        assertEquals(setOf("a", "c"), visibleIds(items, InfoClass.NeedAction))
        assertTrue(visibleIds(items, InfoClass.WaitingOthers).isEmpty())
    }

    @Test
    fun chipsAreOrderedAndSkipEmptyClasses() {
        val chips = infoChips(listOf(item("b", title = "回复班主任"), item("a", kind = "pending")))
        assertEquals(listOf(InfoClass.NeedReply to 1, InfoClass.NeedAction to 1), chips)
        assertTrue(infoChips(emptyList()).isEmpty())
    }
}
