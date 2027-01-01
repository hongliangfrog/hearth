package com.hearth.core.data.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 钱的维度（生活打磨 P1）：周期扣费和大额单笔的识别（纯函数，数字由代码算）。 */
class SpendingPatternsTest {
    private val day = 86_400_000L
    private val now = 1_800_000_000_000L
    private fun out(daysAgo: Long, cents: Long, merchant: String, cat: String = "其他") =
        TxnRow(now - daysAgo * day, cents, "out", merchant, cat, "$merchant:$daysAgo")

    @Test fun `上个月整月和花得最多的商户`() {
        val rows = listOf(out(5, 3600, "美团", "餐饮"), out(6, 4000, "美团", "餐饮"), out(8, 12000, "宜家", "居家"), out(40, 5000, "美团", "餐饮"), out(70, 999, "京东"))
        // 一段固定的日子：4 到 39 天前（含两头）；前面同样长的一段（40 到 75 天前）是 40 天前和 70 天前那两笔
        val s = SpendingMath.summarizeRange(rows, now - 39 * day, now - 4 * day)
        assertEquals(19600, s.outCents)
        assertEquals(5999, s.prevOutCents)
        assertEquals(listOf("居家", "餐饮"), s.byCategory.map { it.category })
        val top = SpendingMath.topMerchants(rows, now - 39 * day, now - 4 * day)
        assertEquals("宜家", top.first().category)
        assertEquals(2, top.first { it.category == "美团" }.count)
    }

    @Test fun `按月会员和按年保费都能认出来`() {
        val rows = listOf(
            out(65, 2500, "腾讯视频", "娱乐"), out(35, 2500, "腾讯视频", "娱乐"), out(5, 2500, "腾讯视频", "娱乐"),
            out(370, 360_000, "中国人寿"), out(3, 360_000, "中国人寿"),
            out(40, 1200, "App Store"), out(10, 1200, "App Store"),
        )
        val r = SpendingMath.recurring(rows, now).associateBy { it.merchant }
        assertEquals("month", r.getValue("腾讯视频").period)
        assertEquals(3, r.getValue("腾讯视频").count)
        assertEquals("year", r.getValue("中国人寿").period)
        assertEquals(30_000L, r.getValue("中国人寿").monthlyCents)
        assertTrue("App Store" in r)
        // 下次扣费约在上次之后 30 天
        assertEquals(now - 5 * day + 30 * day, r.getValue("腾讯视频").nextMillis)
    }

    @Test fun `天天吃饭打车、金额乱跳、已经停了的都不算订阅`() {
        val rows = listOf(
            out(60, 2500, "美团", "餐饮"), out(30, 2500, "美团", "餐饮"), out(1, 2500, "美团", "餐饮"),
            out(60, 1000, "某店"), out(30, 5000, "某店"), out(1, 9000, "某店"),
            out(120, 1800, "爱奇艺", "娱乐"), out(90, 1800, "爱奇艺", "娱乐"), out(60, 1800, "爱奇艺", "娱乐"),
            out(40, 500, "支出"), out(10, 500, "支出"),
            out(20, 3000, "某健身房"), out(13, 3000, "某健身房"),
        )
        assertTrue(SpendingMath.recurring(rows, now).isEmpty())
    }

    @Test fun `大额单笔：比这一类平时大很多才提醒`() {
        val rows = listOf(
            out(30, 30_000, "京东", "购物"), out(20, 25_000, "京东", "购物"), out(10, 40_000, "京东", "购物"),
            out(0, 299_900, "京东", "购物"),  // 3000 元 ≥ 中位数 300 元 × 5 → 提醒
            out(1, 120_000, "淘宝", "购物"),  // 1200 元 < 1500 元 → 不提醒
            out(0, 350_000, "某某数码"),      // 新类别、≥ 3000 元 → 提醒
            out(0, 90_000, "某某医院", "医疗"), // < 1000 元 → 不提醒
        )
        val big = SpendingMath.largeCharges(rows, now).map { it.merchant }.toSet()
        assertEquals(setOf("京东", "某某数码"), big)
    }
}
