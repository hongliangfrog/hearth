package com.hearth.core.data.mirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 与服务端 test/mirror-logic.test.ts 的「固定样例」一组一字不差（docs/R05_PLAN.md W10.1）：
 * 两端算出同一个键，触发记录才能互相去重。改任何一端，这里的断言就会红。
 */
class AlarmKeysTest {

    @Test
    fun `提醒键的三个固定样例`() {
        assertEquals("rem:rem_1:0", AlarmKeys.reminder("rem_1", "1970-01-01T00:00:00.000Z"))
        assertEquals("rem:rem_2:946684800000", AlarmKeys.reminder("rem_2", "2000-01-01T00:00:00.000Z"))
        assertEquals("rem:rem_3:1767225600000", AlarmKeys.reminder("rem_3", "2026-01-01T00:00:00.000Z"))
    }

    @Test
    fun `截止键就是事务加节点`() {
        assertEquals("mat:mat_9:7d", AlarmKeys.deadline("mat_9", "7d"))
        assertEquals("mat:mat_9:1d", AlarmKeys.deadline("mat_9", "1d"))
        assertEquals("mat:mat_9:due", AlarmKeys.deadline("mat_9", "due"))
    }

    @Test
    fun `认不出的时间原样带进键里 不会变成 null 或 nan`() {
        assertEquals("rem:rem_1:后天王上午", AlarmKeys.reminder("rem_1", "后天王上午"))
        assertEquals("rem:rem_1:", AlarmKeys.reminder("rem_1", ""))
    }

    @Test
    fun `重复提醒的每一次到点都是新的键`() {
        val a = AlarmKeys.reminder("rem_1", "2023-11-14T22:13:20.000Z") // 1_700_000_000_000
        val b = AlarmKeys.reminder("rem_1", "2023-11-15T22:13:20.000Z")
        assertEquals("rem:rem_1:1700000000000", a)
        assertNotEquals(a, b)
    }

    @Test
    fun `键尾就是毫秒`() {
        assertEquals(0L, AlarmKeys.parseMillis("1970-01-01T00:00:00.000Z") ?: -1L)
        assertEquals(1_767_225_600_000L, AlarmKeys.parseMillis("2026-01-01T00:00:00.000Z") ?: -1L)
    }

    @Test
    fun `带偏移的时间也能认`() {
        // 同一时刻的两种写法：+08:00 与 Z
        assertEquals(
            AlarmKeys.parseMillis("2026-01-01T08:00:00.000Z"),
            AlarmKeys.parseMillis("2026-01-01T16:00:00+08:00"),
        )
    }

    @Test
    fun `认不出来的时间返回 null`() {
        assertNull(AlarmKeys.parseMillis("后天"))
        assertNull(AlarmKeys.parseMillis("   "))
    }

    @Test
    fun `空格会被容忍`() {
        assertEquals(AlarmKeys.parseMillis("2026-01-01T00:00:00.000Z"), AlarmKeys.parseMillis(" 2026-01-01T00:00:00.000Z "))
    }
}
