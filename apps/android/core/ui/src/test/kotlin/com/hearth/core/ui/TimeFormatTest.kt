package com.hearth.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime

class TimeFormatTest {
    // 固定“现在”：上海时间 2026-09-28 周一 10:00
    private val now = Instant.parse("2026-09-28T02:00:00Z")
    private val fmt = TimeFormat("Asia/Shanghai") { now }

    @Test
    fun `按家庭时区显示时间`() {
        assertEquals("09:00", fmt.time("2026-10-01T01:00:00Z"))
    }

    @Test
    fun `相对日期`() {
        assertEquals("今天 18:00", fmt.dueLabel("2026-09-28T10:00:00Z"))
        assertEquals("明天 09:00", fmt.dueLabel("2026-09-29T01:00:00Z"))
        assertEquals("后天 09:00", fmt.dueLabel("2026-09-30T01:00:00Z"))
        assertEquals("10月9日 09:00", fmt.dueLabel("2026-10-09T01:00:00Z"))
        assertEquals("2027年1月1日 09:00", fmt.dueLabel("2027-01-01T01:00:00Z"))
    }

    @Test
    fun `跨时区：UTC 前一天晚上在上海已是第二天`() {
        assertEquals("明天 07:00", fmt.dueLabel("2026-09-28T23:00:00Z"))
    }

    @Test
    fun `过期判断`() {
        assertTrue(fmt.isOverdue("2026-09-28T01:00:00Z"))
        assertFalse(fmt.isOverdue("2026-09-28T03:00:00Z"))
    }

    @Test
    fun `问候语`() {
        assertEquals("早上好", fmt.greeting())
    }

    @Test
    fun `发给服务端的本地时间格式`() {
        assertEquals("2026-10-01 09:05", fmt.toServerLocal(LocalDateTime.of(2026, 10, 1, 9, 5)))
    }

    @Test
    fun `无法解析的时间返回空串`() {
        assertEquals("", fmt.dueLabel("not-a-time"))
    }
}
