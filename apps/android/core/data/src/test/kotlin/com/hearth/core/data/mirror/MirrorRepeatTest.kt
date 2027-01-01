package com.hearth.core.data.mirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/** 重复提醒的本机续排（需求 15.2）：周期算得对，且永远只排“现在之后”的那一次。 */
class MirrorRepeatTest {

    private val zone: ZoneId = ZoneId.of("UTC")
    private val DAY = 86_400_000L

    private fun iso(ms: Long): String = Instant.ofEpochMilli(ms).toString()

    @Test
    fun `每天每周每月每年`() {
        val due = 1_767_225_600_000L // 2026-01-01T00:00:00Z
        assertEquals(due + DAY, MirrorRepeat.nextAfter(iso(due), "daily", zone))
        assertEquals(due + 7 * DAY, MirrorRepeat.nextAfter(iso(due), "weekly", zone))
        assertEquals(iso(due + 31 * DAY), MirrorRepeat.nextAfter(iso(due), "monthly", zone)?.let { iso(it) })
        assertEquals(Instant.parse("2027-01-01T00:00:00Z").toEpochMilli(), MirrorRepeat.nextAfter(iso(due), "yearly", zone))
    }

    @Test
    fun `不重复与认不出的周期都不排`() {
        val due = 1_767_225_600_000L
        assertNull(MirrorRepeat.nextAfter(iso(due), null, zone))
        assertNull(MirrorRepeat.nextAfter(iso(due), "none", zone))
        assertNull(MirrorRepeat.nextAfter(iso(due), "每两周", zone))
        assertNull(MirrorRepeat.nextAfter("后天王上午", "daily", zone))
    }

    @Test
    fun `周期大小写与空格都认`() {
        val due = 1_767_225_600_000L
        assertEquals(due + DAY, MirrorRepeat.nextAfter(iso(due), " Daily ", zone))
    }

    @Test
    fun `错过很多次也要推到未来那一次`() {
        val due = 1_767_225_600_000L // 2026-01-01
        val now = due + 10 * DAY
        assertEquals(due + 11 * DAY, MirrorRepeat.nextUpcoming(iso(due), "daily", now, zone))
        // 没错过时就是紧接的下一次
        assertEquals(due + DAY, MirrorRepeat.nextUpcoming(iso(due), "daily", due, zone))
        // 不重复的没有“下一次”
        assertNull(MirrorRepeat.nextUpcoming(iso(due), "none", now, zone))
    }
}
