package com.hearth.feature.memory

import com.hearth.core.model.Fact
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LedgerPureTest {
    private fun f(
        kind: String,
        title: String = "t",
        id: String = "f1",
        attrs: JsonObject = JsonObject(emptyMap()),
        dueAt: String? = null,
        updatedAt: String = "2026-10-01T00:00:00Z",
    ) = Fact(id = id, kind = kind, title = title, attrs = attrs, dueAt = dueAt, updatedAt = updatedAt, createdAt = updatedAt)

    @Test
    fun domainKinds() {
        assertEquals(listOf("money"), factKindsOf("money"))
        assertEquals(listOf("person", "commitment"), factKindsOf("people"))
        // 反例：schedule 域 kinds 为空（日程由事务承载），任何事实都不匹配
        assertTrue(factKindsOf("schedule").isEmpty())
        assertFalse(factMatchesDomain(f("money", id = "x"), "schedule"))
        assertTrue(factMatchesDomain(f("commitment"), "people"))
        // 反例：未知域不匹配
        assertFalse(factMatchesDomain(f("money"), "nope"))
    }

    @Test
    fun ratioHandlesNullAndOutOfRange() {
        assertEquals(0f, ratioOf(null), 0f)
        assertEquals(0.5f, ratioOf(0.5), 0f)
        // 反例：越界折回、NaN 视作 0
        assertEquals(1f, ratioOf(1.7), 0f)
        assertEquals(0f, ratioOf(-0.2), 0f)
        assertEquals(0f, ratioOf(Double.NaN), 0f)
    }

    @Test
    fun dueLabelDays() {
        val at = isoToMillis("2026-10-11T04:00:00")!!
        assertEquals("还有 20 天到期", dueLabel("2026-10-31T04:00:00+08:00", at))
        assertEquals("明天到期", dueLabel("2026-10-12T05:00:00", at))
        assertEquals("今天到期", dueLabel("2026-10-11T20:00:00", at))
        assertEquals("已过期 3 天", dueLabel("2026-10-08T04:00:00", at))
        // 反例：null 与非 ISO 值都不崩
        assertNull(dueLabel(null, at))
        assertNull(dueLabel("明天", at))
    }

    @Test
    fun dateInputValidation() {
        assertEquals("2027-05-01T00:00:00+08:00", dateInputToIso("2027-05-01"))
        assertEquals("2027-05-01T00:00:00+08:00", dateInputToIso("  2027-05-01 "))
        // 反例：格式不对、非法日历日、越界月份
        assertNull(dateInputToIso("2027-5-1"))
        assertNull(dateInputToIso("2026-02-30"))
        assertNull(dateInputToIso("2026-13-01"))
        assertNull(dateInputToIso(""))
    }

    @Test
    fun isoDayFallsBackToRaw() {
        assertEquals("2026-10-11", isoDay("2026-10-11T04:00:00Z").take(10))
        // 反例：解析失败原样返回
        assertEquals("明天", isoDay("明天"))
    }

    @Test
    fun attrsRowsSkipsInternalAndBlank() {
        val fact = f(
            "money",
            attrs = JsonObject(
                mapOf(
                    "counterparty" to JsonPrimitive("房东"),
                    "accountTail" to JsonPrimitive("6789"),
                    "source" to JsonPrimitive("sms"),
                    "conflictWith" to JsonPrimitive("f0"),
                    "abnormal" to JsonPrimitive(false),
                    "empty" to JsonPrimitive("  "),
                    "nested" to buildJsonArray { },
                ),
            ),
        )
        val rows = attrsRows(fact)
        assertEquals(listOf("对方", "账号尾号", "异常"), rows.map { it.label })
        assertEquals("房东", rows[0].value)
        assertEquals("否", rows[2].value)
        // 反例：表里没有的键原样显示；空值/对象不展示
        val unknown = f("money", attrs = JsonObject(mapOf("weirdKey" to JsonPrimitive("v"))))
        assertEquals(listOf("weirdKey"), attrsRows(unknown).map { it.label })
            // R14 真机走查补：与专卡重复的顶层字段不外漏，ISO 时间戳截成日期
        val dup = f("commitment", attrs = buildJsonObject {
            put("dueAt", JsonPrimitive("2026-10-16T09:00:00Z"))
            put("amountCents", JsonPrimitive(2500))
            put("confidence", JsonPrimitive(0.6))
            put("expiresAt", JsonPrimitive("2027-03-31"))
        })
        val dupRows = attrsRows(dup)
        assertEquals(listOf("有效期至"), dupRows.map { it.label })
        assertEquals("2027-03-31", dupRows[0].value)
}

    @Test
    fun kindAndDomainLabels() {
        assertEquals("证件资产", kindLabel("asset_doc"))
        // 反例：未知种类不显示内部名
        assertEquals("其他", kindLabel("quantum"))
        assertEquals("人与承诺", domainTitle("people"))
        assertEquals("nope", domainTitle("nope"))
    }

    @Test
    fun moneyFormatsCents() {
        // 只断数字部分：货币符号随 JVM 区域数据变化
        assertTrue(moneyText(12850).contains("128.50"))
        assertTrue(moneyText(0).contains("0.00"))
    }

    @Test
    fun sortsDueFirstThenRecent() {
        val a = f("asset_doc", id = "a", dueAt = "2026-12-01T00:00:00Z")
        val b = f("asset_doc", id = "b", dueAt = "2026-11-01T00:00:00Z")
        val c = f("asset_doc", id = "c", dueAt = "明天", updatedAt = "2026-10-09T00:00:00Z")
        val d = f("asset_doc", id = "d", updatedAt = "2026-10-05T00:00:00Z")
        val e = f("asset_doc", id = "e", updatedAt = "2026-10-06T00:00:00Z")
        val sorted = sortFactsByDue(listOf(a, c, d, b, e)).map { it.id }
        // 可解析到期在前（b 早于 a）；dueAt 非 ISO（c）与无到期（d/e）按更新时间倒序
        assertEquals(listOf("b", "a", "c", "e", "d"), sorted)
    }

    @Test
    fun domainSortFollowsLedgerOrder() {
        val ds = listOf(fd("home"), fd("assets"), fd("zzz"), fd("money"))
        assertEquals(listOf("money", "assets", "home", "zzz"), sortDomains(ds).map { it.domain })
    }

    private fun fd(domain: String) = com.hearth.core.model.FactDomain(domain = domain, title = domainTitle(domain))

    @Test
    fun moneyWithOnlySpendingOpensFinance() {
        val spendOnly = fd("money").copy(summary = "30 天支出 300 元")
        assertTrue(opensFinance(spendOnly))
        assertFalse(opensFinance(spendOnly.copy(total = 2)))   // 有档案 → 进列表
        assertFalse(opensFinance(fd("money")))                 // 什么都没有 → 列表里的邀请语
        assertFalse(opensFinance(fd("assets").copy(summary = "x")))
        assertFalse(opensFinance(null))
    }
}
