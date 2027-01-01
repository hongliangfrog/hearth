package com.hearth.core.data.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 离线一句话建提醒（docs/R05_PLAN.md W11.3，Property 7）。
 *
 * 样例逐条来自 packages/butler/test/quick-reminder.test.ts：
 * 同一批原话、同一个「现在」（2026-10-01 周四 10:00 北京时间）、同一个时区，
 * 手机 Kotlin 与服务端 TS 必须给出同样的 (标题, 时刻, 重复)。
 * 服务端改了规则而这里没跟着改，测试就会红 —— 这是刻意的设计。
 */
class QuickReminderParserTest {

    private fun parse(text: String) =
        QuickReminderParser.parse(text, QuickReminderGolden.now, QuickReminderGolden.zone)

    @Test
    fun 中文数字与服务端一致() {
        for ((input, expected) in QuickReminderGolden.numbers) {
            assertEquals("$input 应当读成 $expected", expected, QuickReminderParser.cnNumber(input), 0.0)
        }
        assertTrueNaN(QuickReminderParser.cnNumber("百"))
    }

    private fun assertTrueNaN(v: Double) = org.junit.Assert.assertTrue("认不出来就该是 NaN", v.isNaN())

    @Test
    fun 黄金表逐条对得上() {
        for (c in QuickReminderGolden.cases) {
            val r = parse(c.text)
            if (c.title == null) {
                assertNull("「${c.text}」不该建成提醒", r)
                continue
            }
            assertEquals("「${c.text}」的标题", c.title, r?.title)
            assertEquals("「${c.text}」的时刻", c.localTime, r?.localText)
            assertEquals("「${c.text}」的重复", c.repeat, r?.repeat)
        }
    }

    @Test
    fun 触发词缺一个都不建() {
        assertNull(parse("明早8点交研学费"))
        assertNull(parse("帮我看看今天的天气"))
    }

    @Test
    fun 太长的一句话不当提醒() {
        val long = "提醒我" + "做一件很长很长的事".repeat(30)
        assertNull(parse(long))
    }

    @Test
    fun 标题里的语气词被去掉() {
        val r = parse("记得帮我下午三点半去开会")
        // 「帮我」被剥后，「去」也会被 ^(要|去|该|得|在|的|把) 再剥一层 —— 服务端同序，
        // 两边都是「开会」。另外一句不带方位词的，标题就是「取快递」。
        assertEquals("开会", r?.title)
        assertEquals("取快递", parse("记得帮我下午三点半取快递")?.title)
    }

    @Test
    fun 已过去的月日顺延到明年() {
        // 现在是 2026-10-01：「9月20号」指的是下一个 9 月 20 日，不是「已经过了」。
        // 与服务端同一条（packages/butler/test/quick-reminder.test.ts 的「已过去的月日顺延到明年」），
        // 没给时刻就默认早上 9 点。
        val r = parse("9月20号提醒我交房租")
        assertEquals("交房租", r?.title)
        assertEquals("2027-09-20 09:00", r?.localText)
    }

    @Test
    fun 半小时与二十分钟都按绝对时长算() {
        val half = parse("半小时后叫我关火")!!
        val twenty = parse("提醒我20分钟后收衣服")!!
        val minutes = java.time.Duration.between(QuickReminderGolden.now, half.dueAt).toMinutes()
        assertEquals(30L, minutes)
        assertEquals(20L, java.time.Duration.between(QuickReminderGolden.now, twenty.dueAt).toMinutes())
    }

    @Test
    fun 走查原话带电话号码也走快路径() {
        // 20261027 周二 09:30 说的：要建成明早 8 点的提醒，号码留在标题里（打电话要用；出云时 CloudMask 打码）
        val now = java.time.ZonedDateTime.of(2026, 10, 27, 9, 30, 0, 0, QuickReminderGolden.zone)
        val r = QuickReminderParser.parse("明天早上8点提醒我测试给妈打电话，号码13812345678", now, QuickReminderGolden.zone)
        org.junit.Assert.assertNotNull("应当走快路径建成提醒", r)
        assertEquals("2026-10-28 08:00", r!!.localText)
        org.junit.Assert.assertTrue(r.title, r.title.contains("给妈打电话") && r.title.contains("13812345678"))
    }
}
