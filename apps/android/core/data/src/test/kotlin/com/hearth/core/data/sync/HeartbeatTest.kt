package com.hearth.core.data.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class HeartbeatTest {
    private val hour = 60 * 60 * 1000L
    private val now = 100 * hour

    @Test
    fun quietWhenReachable() {
        assertEquals(Heartbeat.Decision.Quiet, Heartbeat.decide(now, reachable = true, lastContactMs = now - hour, alerted = false))
    }

    @Test
    fun lostAfterTwoHoursOnlyOnce() {
        assertEquals(Heartbeat.Decision.Quiet, Heartbeat.decide(now, false, now - hour, false))
        assertEquals(Heartbeat.Decision.Lost(now - 3 * hour), Heartbeat.decide(now, false, now - 3 * hour, false))
        // 已提醒过：不再重复弹
        assertEquals(Heartbeat.Decision.Quiet, Heartbeat.decide(now, false, now - 5 * hour, true))
    }

    @Test
    fun noBaselineNoAlarm() {
        assertEquals(Heartbeat.Decision.Quiet, Heartbeat.decide(now, false, 0, false))
    }

    @Test
    fun recoveredReportsDowntime() {
        assertEquals(Heartbeat.Decision.Recovered(3 * hour), Heartbeat.decide(now, true, now - 3 * hour, true))
    }

    @Test
    fun durationLabels() {
        assertEquals("1 分钟", Heartbeat.durationLabel(10_000))
        assertEquals("3 小时", Heartbeat.durationLabel(3 * hour + 5 * 60_000))
        assertEquals("1 天 2 小时", Heartbeat.durationLabel(26 * hour))
        assertEquals("2 天", Heartbeat.durationLabel(48 * hour))
    }
}
