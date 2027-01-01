package com.hearth.core.data.brain

import com.hearth.core.data.knowledge.Chunk
import com.hearth.core.model.CardBlockDto
import com.hearth.core.model.CardParser
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** V3 3.8–3.10：规则卡有数据才出、数字由代码算、能被 App 的 CardParser 画出来；改写校验与排序硬规则。 */
class TodayCardsTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val day = 86_400_000L
    /** 2026-10-18 星期日 09:00 */
    private val now = ZonedDateTime.of(2026, 10, 18, 9, 0, 0, 0, zone).toInstant().toEpochMilli()

    private fun parse(c: JsonObject) = CardParser.parseCard(c)!!
    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull

    private fun txn(daysAgo: Int, yuan: Int, cat: String = "餐饮") = TxnRow(now - daysAgo * day, yuan * 100L, "out", "店$daysAgo", cat, "t$daysAgo-$yuan")

    @Test fun `花销趋势：笔数不够不出，够了出柱状和对比，数字由代码算`() {
        assertNull(TodayCards.spendTrend(listOf(txn(1, 10), txn(2, 10)), now, zone))
        val rows = (0 until 10).map { txn(it, 50) } + (31 until 36).map { txn(it, 40) }
        val c = TodayCards.spendTrend(rows, now, zone)!!
        val card = parse(c)
        assertEquals("近 30 天花了 500 元，比前 30 天多 150%", card.headline)
        val trend = card.blocks.first() as CardBlockDto.Trend
        assertEquals(14, trend.points.size)
        assertEquals(50.0, trend.points.last(), 1e-9)
        val cmp = card.blocks[1] as CardBlockDto.Compare
        assertEquals("¥500", cmp.leftValue); assertEquals("¥200", cmp.rightValue); assertEquals("up", cmp.direction)
        assertEquals("orange", card.tone)
    }

    @Test fun `证件倒计时：90 天内才出，天数正确，最急的决定颜色`() {
        fun f(t: String, d: Int) = Rec("f$t", "fact", "active", t, dueMillis = now + d * day, data = JsonObject(mapOf("factKind" to JsonPrimitive("证件"))))
        assertNull(TodayCards.docCountdown(listOf(f("护照", 200)), now, zone))
        val card = parse(TodayCards.docCountdown(listOf(f("护照", 23), f("驾照", 5), f("车险", 400)), now, zone)!!)
        assertEquals("2 份证件或保单快到期，最近的是驾照（5 天）", card.headline)
        assertEquals(listOf(5, 23), card.blocks.map { (it as CardBlockDto.Countdown).days })
        assertEquals("red", card.tone)
        val one = parse(TodayCards.docCountdown(listOf(f("护照", -3)), now, zone)!!)
        assertEquals("护照已经过期 3 天了", one.headline)
    }

    @Test fun `计划进度：有日期画时间轴，没日期画清单；全做完不出`() {
        val withDates = Rec("p1", "plan", "active", "学会游泳", data = buildJsonObject {
            put("milestones", buildJsonArray {
                add(buildJsonObject { put("title", "买泳镜"); put("due", "2026-10-10"); put("done", true) })
                add(buildJsonObject { put("title", "第一次下水"); put("due", "2026-10-20"); put("done", false) })
                add(buildJsonObject { put("title", "游 25 米"); put("due", "2026-11-10"); put("done", false) })
            })
        })
        val ms = { p: Rec -> p.arr("milestones").map { e ->
            val o = e as JsonObject
            Planner.Milestone(o.s("title")!!, java.time.LocalDate.parse(o.s("due")!!).atStartOfDay(zone).toInstant().toEpochMilli(), o.s("done") == "true")
        } }
        val card = parse(TodayCards.goalProgress(listOf(withDates), ms, now, zone)!!)
        assertTrue(card.headline, card.headline.startsWith("学会游泳：完成 1/3 步，下一步：第一次下水"))
        val p = card.blocks[0] as CardBlockDto.Progress
        assertEquals(1.0, p.value, 0.0); assertEquals(3.0, p.target, 0.0)
        val tl = card.blocks[1] as CardBlockDto.Timeline
        assertEquals(listOf("past", "now", "next"), tl.items.map { it.state })
        val allDone = { _: Rec -> listOf(Planner.Milestone("a", null, true)) }
        assertNull(TodayCards.goalProgress(listOf(withDates), allDone, now, zone))
        val noDates = { _: Rec -> listOf(Planner.Milestone("a", null, true), Planner.Milestone("b", null, false)) }
        assertTrue(parse(TodayCards.goalProgress(listOf(withDates), noDates, now, zone)!!).blocks[1] is CardBlockDto.Checklist)
    }

    @Test fun `快递：取件码进标签，今天到期标为临近`() {
        val m = Rec("m1", "matter", "open", "菜鸟驿站取件", "取件码 8-3-2046，请今天18:00前取件", dueMillis = now + 9 * 3_600_000L, sourceRef = "短信",
            data = JsonObject(mapOf("mkind" to JsonPrimitive("parcel"))))
        val card = parse(TodayCards.parcels(listOf(m), now, zone)!!)
        val row = (card.blocks.single() as CardBlockDto.Rows).rows.single()
        assertEquals("8-3-2046", row.label)
        assertEquals("soon", row.chip!!.urgency)
        assertEquals("今天 18:00", row.chip!!.text)
        assertEquals("673921", TodayCards.pickupCode("您有一个快递待取，凭 673921 取件"))
        assertEquals("有个快递待取，取件码 8-3-2046，今天 18:00前", card.headline)
        assertEquals("幸福小区东门驿站", TodayCards.parcelPlace("取快递：幸福小区东门驿站，取件码 8-3-2046"))
        assertEquals("护照", TodayCards.shortName("护照有效期至2026年11月10日"))
        assertEquals("驾照", TodayCards.shortName("驾照2026年10月23日到期"))
        assertEquals("车险", TodayCards.shortName("车险 平安"))
        assertNull(TodayCards.parcels(listOf(m.copy(status = "done")), now, zone))
    }

    @Test fun `周复盘：只在周日周一、复盘是新的才出`() {
        val r = Rec("review-week-x", "review", "done", "每周复盘", "本周办完 3 件事。\n\n这周节奏不错，下周先把物业费交了。", updatedAt = now - 3_600_000L, data = JsonObject(mapOf("rkind" to JsonPrimitive("weekly"))))
        val card = parse(TodayCards.weekReview(r, 3, 1, now, zone)!!)
        assertEquals("这周办完 3 件事，比上周多 2 件", card.headline)
        assertTrue(card.blocks.any { it is CardBlockDto.Note })
        assertNull(TodayCards.weekReview(r, 3, 1, now + 2 * day, zone)) // 周二
        assertNull(TodayCards.weekReview(r.copy(updatedAt = now - 5 * day), 3, 1, now, zone))
    }

    @Test fun `那年今日：取往年同一天里最近的一年，摘完整句子`() {
        fun j(date: String, t: String) = Chunk("c$date$t", "journal", "日记", date, "private", t, 0)
        val card = parse(TodayCards.memoryLane(listOf(j("2024-10-18", "很早的一天。"), j("2025-10-18", "今天带女儿去公园。她第一次自己骑车，摔了两次也没哭。"), j("2025-10-19", "别的日子")), now, zone)!!)
        assertEquals("1 年前的今天，你写过这些", card.headline)
        val mem = card.blocks.single() as CardBlockDto.Memory
        assertTrue(mem.text.startsWith("今天带女儿去公园"))
        assertEquals("2025年10月18日", mem.date)
        assertNull(TodayCards.memoryLane(listOf(j("2026-10-18", "今年的")), now, zone))
        assertEquals("一二三四五。", TodayCards.excerpt("一二三四五。"))
        assertTrue(TodayCards.excerpt("啊".repeat(200))!!.endsWith("…"))
    }

    @Test fun `改写校验：不许编数字、不许超长、不许客套`() {
        val input = buildJsonObject { put("type", "doc-countdown"); put("headline", "护照还有 23 天到期"); put("facts", "到期日 2030年5月1日；23 天") }
        fun out(h: String, d: String? = null) = buildJsonObject { put("headline", h); d?.let { put("detail", it) } }
        assertEquals("护照 23 天后到期，记得续办" to null, TodayCurator.checkRewrite(input, out("护照 23 天后到期，记得续办")))
        assertNull(TodayCurator.checkRewrite(input, out("护照 30 天后到期")))            // 编了数字
        assertNull(TodayCurator.checkRewrite(input, out("护照快到期了", "建议您尽快办理")))  // 客套
        assertNull(TodayCurator.checkRewrite(input, out("护".repeat(41))))                  // 超长
        assertNull(TodayCurator.checkRewrite(input, out("护照要不要续办？")))               // 反问
        assertNull(TodayCurator.checkRewrite(input, null))
        assertNotNull(TodayCurator.checkRewrite(input, out("护照 2030 年 5 月 1 日到期，还有 23 天")))
    }

    @Test fun `排序硬规则：急事必选置顶、同类最多 2 张、改写只在原文未变时生效`() {
        fun c(id: String, topic: String, p: Double, h: String = id) = buildJsonObject { put("id", id); put("topic", topic); put("headline", h); put("priority", p) }
        val cands = listOf(c("memory-lane-x", "memory-lane", 0.3), c("parcel-x", "parcel", 0.92), c("i1", "insight", 0.5), c("i2", "insight", 0.6), c("i3", "insight", 0.7), c("spend-trend-x", "spend-trend", 0.45, "近 30 天花了 500 元"))
        val cache = buildJsonObject {
            put("order", buildJsonArray { add(JsonPrimitive("memory-lane-x")); add(JsonPrimitive("spend-trend-x")) })
            put("polish", buildJsonObject {
                putJsonObject("spend-trend-x") { put("src", "近 30 天花了 500 元"); put("headline", "这 30 天花了 500 元") }
                putJsonObject("i1") { put("src", "旧标题"); put("headline", "不该用") }
            })
        }
        val out = TodayCurator.apply(cands, cache, 4)
        assertEquals(listOf("parcel-x", "memory-lane-x", "spend-trend-x", "i3"), out.map { it.s("id") })
        assertEquals("这 30 天花了 500 元", out[2].s("headline"))
        val all = TodayCurator.apply(cands, null, 6)
        assertEquals(2, all.count { it.s("topic") == "insight" })
        assertEquals("parcel-x", all.first().s("id"))
        assertEquals("i1", TodayCurator.apply(cands.filter { it.s("id") == "i1" }, cache, 6).single().s("headline")) // 原文变了：不用改写
    }

    @Test fun `编辑缓存：今天没编过、出现新卡且过了 30 分钟才重编`() {
        val day = "2026-10-18"
        val cache = Rec(TodayCurator.CACHE_ID, "setting", "active", "x", updatedAt = now - 3_600_000L,
            data = buildJsonObject { put("day", day); put("seen", buildJsonArray { add(JsonPrimitive("a")) }) })
        assertTrue(TodayCurator.needsCurate(null, day, listOf("a"), now))
        assertTrue(TodayCurator.needsCurate(cache.copy(data = buildJsonObject { put("day", "2026-10-17") }), day, listOf("a"), now))
        assertFalse(TodayCurator.needsCurate(cache, day, listOf("a"), now))
        assertTrue(TodayCurator.needsCurate(cache, day, listOf("a", "b"), now))
        assertFalse(TodayCurator.needsCurate(cache.copy(updatedAt = now - 60_000L), day, listOf("a", "b"), now))
        assertEquals("报名游泳课程", TodayCards.clip("报名游泳课程并购买泳衣、泳镜等基础装备", 12))
    }

    @Test fun `改写输入里带上块里的数字`() {
        val c = TodayCards.docCountdown(listOf(Rec("f", "fact", "active", "护照", dueMillis = now + 23 * day)), now, zone)!!
        val facts = TodayCurator.blockFacts(c)
        assertTrue(facts, facts.contains("23 天"))
        assertTrue(facts, facts.contains("2026年11月10日"))
        assertFalse(TodayCards.TYPES.isEmpty())
        assertEquals("parcel", TodayCards.typeOf("parcel-2026-10-18"))
        assertEquals("insight", TodayCards.typeOf("random-uuid"))
    }

    @Suppress("unused")
    private val keep = JsonArray(emptyList())
}
