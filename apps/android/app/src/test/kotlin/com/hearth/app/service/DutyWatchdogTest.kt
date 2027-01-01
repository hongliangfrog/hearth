package com.hearth.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** E1-10：值班离线哨兵纯逻辑单测（注入时钟，不依赖 Android）。 */
class DutyWatchdogTest {
    private var t = 0L
    private fun dog() = DutyWatchdog { t }

    @Test
    fun liveStartsClean() {
        val d = dog()
        d.onState(true)
        assertNull(d.offlineSince)
        assertFalse(d.isAlertDue())
        assertEquals(0L, d.offlineMs())
    }

    @Test
    fun backoffTimesOnceAndHolds() {
        val d = dog()
        t = 1_000L
        d.onState(false)
        assertEquals(1_000L, d.offlineSince)
        // 反例：持续掉线回调不能重置起点（否则永远到不了 10 分钟）
        t = 5_000L
        d.onState(false)
        assertEquals(1_000L, d.offlineSince)
    }

    @Test
    fun alertFiresAtTenMinutesExactly() {
        val d = dog()
        d.onState(false)
        t = DutyWatchdog.ALERT_MS - 1
        assertFalse(d.isAlertDue()) // 9分59秒不响
        t = DutyWatchdog.ALERT_MS
        assertTrue(d.isAlertDue()) // 满 10 分钟响
    }

    @Test
    fun recoveryClearsAndRetimes() {
        val d = dog()
        d.onState(false)
        t = 9 * 60_000L
        assertFalse(d.isAlertDue())
        d.onState(true) // 第 9 分钟恢复：清零
        assertNull(d.offlineSince)
        t = 11 * 60_000L
        assertFalse(d.isAlertDue()) // 清零后即使总时长超 10 分钟也不误报
        d.onState(false) // 再掉线：从新起点计时
        assertEquals(11 * 60_000L, d.offlineSince)
        t = 21 * 60_000L
        assertTrue(d.isAlertDue())
    }

    @Test
    fun offlineMsNeverNegative() {
        val d = dog()
        d.onState(false)
        t = -5_000L // 时钟回跳的极端情况
        assertEquals(0L, d.offlineMs())
    }
}
