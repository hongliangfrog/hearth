package com.hearth.feature.butler

import org.junit.Assert.assertEquals
import org.junit.Test

/** E1-11：送达健康纯函数单测。 */
class DeliveryHealthTest {
    private fun rows(p95: Long?, n: Int, ea: Boolean = true, bw: Boolean = true, od: Boolean = true) =
        deliveryHealth(p95, n, ea, bw, od).associateBy { it.label }

    @Test
    fun noSamplesShowsHonestPlaceholder() {
        assertEquals("还没有数据（收到几条提醒后才有）", rows(null, 5)["通知送达"]?.value)
        // 反例：p95 有数但样本数为 0，同样不能装 Healthy
        assertEquals("还没有数据（收到几条提醒后才有）", rows(123L, 0)["通知送达"]?.value)
        assertEquals(null, rows(null, 0)["通知送达"]?.ok)
    }

    @Test
    fun tenSecondsIsTheBar() {
        val ok = rows(10_000, 20)["通知送达"]!!
        assertEquals("一般 10 秒内送到", ok.value); assertEquals(true, ok.ok)
        val slow = rows(10_001, 20)["通知送达"]!!
        assertEquals("偏慢，有时要 10.001 秒", slow.value); assertEquals(false, slow.ok)
        assertEquals("一般 8.5 秒内送到", rows(8_500, 20)["通知送达"]?.value)
        assertEquals("一般 500 毫秒内送到", rows(500, 20)["通知送达"]?.value)
    }

    @Test
    fun permissionsTellWhereToGo() {
        val r = rows(null, 0, ea = false, bw = false, od = false)
        assertEquals("未允许，去设置", r["精确闹钟"]?.value); assertEquals(false, r["精确闹钟"]?.ok)
        assertEquals("未加入，省电可能杀值班", r["电池白名单"]?.value); assertEquals(false, r["电池白名单"]?.ok)
        assertEquals("未开启", r["管家值班"]?.value); assertEquals(false, r["管家值班"]?.ok)
    }

    @Test
    fun alwaysFourRowsInOrder() {
        val list = deliveryHealth(1L, 1, true, true, true)
        assertEquals(listOf("通知送达", "精确闹钟", "电池白名单", "管家值班"), list.map { it.label })
    }
}
