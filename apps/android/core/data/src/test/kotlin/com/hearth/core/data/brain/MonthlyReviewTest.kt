package com.hearth.core.data.brain

import com.hearth.core.model.CardBlockDto
import com.hearth.core.model.CardParser
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime

/** 升级 01 U3：月度回顾的数字由代码算（口径与账本一致），模型那一句过校验，Today 卡能被 App 画出来。 */
class MonthlyReviewTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private fun at(y: Int, m: Int, d: Int, h: Int = 12, min: Int = 0) = ZonedDateTime.of(y, m, d, h, min, 0, 0, zone).toInstant().toEpochMilli()
    private fun out(t: Long, yuan: Int, cat: String = "餐饮") = TxnRow(t, yuan * 100L, "out", "店", cat, "o$t$yuan")
    private fun inc(t: Long, yuan: Int) = TxnRow(t, yuan * 100L, "in", "工资", "收入", "i$t$yuan")
    private fun done(t: Long, mkind: String = "other") = Rec("m$t$mkind", "matter", "done", "事", updatedAt = t, data = JsonObject(mapOf("mkind" to JsonPrimitive(mkind))))

    private val oct = YearMonth.of(2026, 10)
    private fun octStats(txns: List<TxnRow>, matters: List<Rec> = emptyList(), reminders: List<Long> = emptyList()): MonthStats {
        val (from, to) = MonthlyReview.window(oct, zone)
        return MonthlyReview.compute("2026-10", from, to, MonthlyReview.window(oct.minusMonths(1), zone).first, txns, matters, reminders)
    }

    @Test fun `窗口边界：9-30 末和 11-01 零点不算 10 月，10-01 零点算`() {
        val s = octStats(listOf(out(at(2026, 9, 30, 23, 59), 10), out(at(2026, 10, 1, 0, 0), 20), out(at(2026, 11, 1, 0, 0), 40)))
        assertEquals(2000L, s.outCents)
        assertEquals(1, s.outCount)
        assertEquals(1000L, s.prevOutCents) // 9-30 那笔是上月
    }

    @Test fun `收支、笔数、前三类与手算一致，收入不进支出`() {
        val t = at(2026, 10, 10)
        val s = octStats(listOf(out(t, 300, "交通"), out(t, 45), out(t, 28, "交通"), out(t, 12, "购物"), out(t, 5, "其他"), inc(t, 100)))
        assertEquals(39000L, s.outCents); assertEquals(5, s.outCount)
        assertEquals(10000L, s.inCents); assertEquals(1, s.inCount)
        assertEquals(listOf("交通", "餐饮", "购物"), s.topCategories.map { it.category })
        assertEquals(32800L, s.topCategories.first().cents)
    }

    @Test fun `口径对拍：取近 30 天窗口时与 SpendingMath 完全相等`() {
        val now = at(2026, 10, 28)
        val rows = (0 until 40).map { i -> if (i % 7 == 0) inc(now - i * 86_400_000L, 50 + i) else out(now - i * 86_400_000L, 10 + i) }
        val ref = SpendingMath.summarize(rows, now, 30)
        val from = now - 30 * 86_400_000L
        val s = MonthlyReview.compute("近30天", from, now + 1, from - 30 * 86_400_000L, rows, emptyList(), emptyList())
        assertEquals(ref.outCents, s.outCents)
        assertEquals(ref.inCents, s.inCents)
    }

    @Test fun `办完的事排除日记和窗口外，新设提醒按创建时间`() {
        val s = octStats(emptyList(), listOf(done(at(2026, 10, 5)), done(at(2026, 10, 6), "diary"), done(at(2026, 11, 2))), listOf(at(2026, 10, 3), at(2026, 9, 3)))
        assertEquals(1, s.doneMatters)
        assertEquals(1, s.newReminders)
    }

    @Test fun `全空不出卡，规则句各分支不超过 40 字`() {
        val empty = octStats(emptyList())
        assertTrue(empty.isEmpty)
        assertNull(TodayCards.monthReview(MonthlyReviewData(empty, null, "rule"), at(2026, 11, 1, 9), zone))
        val t = at(2026, 10, 10)
        assertEquals("10月没有记账，办完 1 件事", MonthlyReview.ruleSentence(octStats(emptyList(), listOf(done(t)))))
        val more = octStats(listOf(out(at(2026, 9, 10), 100), out(t, 300)), listOf(done(t)))
        assertEquals("10月花了 300 元，比上月多 200%，办完 1 件事", MonthlyReview.ruleSentence(more))
        assertTrue(MonthlyReview.ruleSentence(more).length <= 40)
    }

    @Test fun `模型那一句：合格才用`() {
        val t = at(2026, 10, 10)
        val s = octStats(listOf(out(at(2026, 9, 10), 100), out(t, 300, "交通")), listOf(done(t), done(t + 1)))
        assertEquals("10月交通花了 300 元，比上月多 200%", MonthlyReview.checkSentence("10月交通花了 300 元，比上月多 200%", s))
        assertNull("编了数字", MonthlyReview.checkSentence("10月花了 4300 元", s))
        assertNull("两句话", MonthlyReview.checkSentence("10月花了 300 元。办完 2 件事", s))
        assertNull("客套", MonthlyReview.checkSentence("建议您下月少打车", s))
        assertNull("反问", MonthlyReview.checkSentence("下月还要这么花吗？", s))
        assertNull("太长", MonthlyReview.checkSentence("这".repeat(41), s))
        assertNull(MonthlyReview.checkSentence(null, s))
    }

    @Test fun `家里版（F3）只在数字一致且句子合格时替换句子`() {
        val t = at(2026, 10, 10)
        val s = octStats(listOf(out(t, 300)))
        val local = MonthlyReviewData(s, "10月花了 300 元", "brain")
        assertEquals(local, MonthlyReview.pick(local, null))
        assertEquals(local, MonthlyReview.pick(local, MonthlyReviewData(s.copy(outCents = 1), "10月花了 300 元", "hub")))
        assertEquals("hub", MonthlyReview.pick(local, MonthlyReviewData(s, "10月只花了 300 元", "hub")).origin)
        assertEquals(local, MonthlyReview.pick(local, MonthlyReviewData(s, "10月花了 999 元", "hub")))
    }

    @Test fun `月度卡：1 到 7 日出，数字与统计一致，App 能解析`() {
        val t = at(2026, 10, 10)
        val s = octStats(listOf(out(t, 300, "交通"), out(t, 45), inc(t, 100)), listOf(done(t)), listOf(t))
        val json = TodayCards.monthReview(MonthlyReviewData(s, null, "rule"), at(2026, 11, 1, 9), zone)!!
        val card = CardParser.parseCard(json)
        assertNotNull(card)
        assertEquals("month-review-2026-10", card!!.id)
        assertEquals(MonthlyReview.ruleSentence(s), card.headline)
        val m = card.blocks.first() as CardBlockDto.Metrics
        assertEquals(listOf("¥345", "¥100", "1 件", "1 条"), m.items.map { it.value })
        assertEquals(3, card.evidence.size)
        // 没有数的项不进出处
        val onlyMoney = TodayCards.monthReview(MonthlyReviewData(octStats(listOf(out(t, 300))), null, "rule"), at(2026, 11, 1, 9), zone)!!
        assertEquals(1, CardParser.parseCard(onlyMoney)!!.evidence.size)
        assertTrue(card.evidence.all { it.label.length <= 30 })
        assertEquals("month-review", TodayCards.typeOf(card.id))
        assertNull(TodayCards.monthReview(MonthlyReviewData(s, null, "rule"), at(2026, 11, 8, 9), zone))
    }

    @Test fun `每天最多 5 张，收起的占预算`() {
        assertEquals(5, TodayCurator.dailyBudget(0))
        assertEquals(3, TodayCurator.dailyBudget(2))
        assertEquals(0, TodayCurator.dailyBudget(9))
    }

    @Test fun `记账分类归到固定几类`() {
        assertEquals("交通", Extractors.normalizeCategory("加油", "中石化"))
        assertEquals("餐饮", Extractors.normalizeCategory(null, "测试午饭"))
        assertEquals("餐饮", Extractors.normalizeCategory("餐饮", "随便"))
        assertEquals("其他", Extractors.normalizeCategory("杂项", "某店"))
    }
}
