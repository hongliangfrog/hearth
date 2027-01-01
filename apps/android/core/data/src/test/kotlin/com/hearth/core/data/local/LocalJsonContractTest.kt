package com.hearth.core.data.local

import com.hearth.core.data.brain.BackgroundPolicy
import com.hearth.core.data.brain.Matters
import com.hearth.core.data.brain.OwnerPrefs
import com.hearth.core.data.brain.OwnerPrefsRules
import com.hearth.core.data.brain.OwnerSettings
import com.hearth.core.data.brain.Rec
import com.hearth.core.model.CapabilitiesResponse
import com.hearth.core.model.CapabilityState
import com.hearth.core.model.CapabilityView
import com.hearth.core.model.Fact
import com.hearth.core.model.FactDomain
import com.hearth.core.model.JournalEntry
import com.hearth.core.model.Settings
import com.hearth.core.network.PortraitBody
import com.hearth.core.network.Review
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * D14 回归：本机后端拼的 JSON 必须能被 App 页面用同一套配置解析（与 NetworkModule.json() 一致）。
 * 以前这些接口没接上，页面拿到空结构「静默显示空」；这里逐个结构解一遍，字段对不上就失败。
 */
class LocalJsonContractTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; coerceInputValues = true; encodeDefaults = true }
    private val day = 86_400_000L
    private val now = 1_792_000_000_000L

    private fun fact(kind: String, title: String, source: String = "owner", due: Long? = null) =
        Rec("f-$title", "fact", "active", title, source = source, dueMillis = due, data = JsonObject(mapOf("factKind" to JsonPrimitive(kind))), createdAt = now - day)

    @Test fun `档案按分类归到六域`() {
        assertEquals("assets", LocalJson.domainOf("证件", "护照 2030-05-01 到期"))
        assertEquals("assets", LocalJson.domainOf("保单", "车险"))
        assertEquals("health", LocalJson.domainOf("孩子", "女儿对花生过敏"))
        assertEquals("people", LocalJson.domainOf("孩子", "班主任是王老师"))
        assertEquals("money", LocalJson.domainOf("账户", "工资卡在招行"))
        assertEquals("home", LocalJson.domainOf("其他", "小区东门快递柜"))
        assertEquals("home", LocalJson.domainOf(null, "随便一句"))
    }

    @Test fun `档案详情能被 Fact 解析，带关联事务与核对状态`() {
        val f = fact("证件", "护照 2030-05-01 到期", due = now + 100 * day)
        val m = Rec("m1", "matter", "open", "到期：护照", dueMillis = now + 99 * day, sourceRef = f.id)
        val parsed = json.decodeFromString(Fact.serializer(), LocalJson.factJson(f, listOf(m)).toString())
        assertEquals("asset_doc", parsed.kind)
        assertFalse(parsed.needsConfirm)
        assertEquals(1, parsed.matters.size)
        assertNotNull(parsed.dueAt)
        assertEquals("证件", (parsed.attrs["分类"] as JsonPrimitive).content)
        // 账本页按前 19 位解析成本地时间：必须是本地日期，不能是 UTC 的前一天
        val sh = java.time.ZoneId.of("Asia/Shanghai")
        val mid = java.time.LocalDate.of(2026, 11, 10).atStartOfDay(sh).toInstant().toEpochMilli()
        assertEquals("2026-11-10T00:00:00+08:00", LocalJson.localIso(mid, sh))
        // 管家自己从短信里记的：要主人核对
        val agent = json.decodeFromString(Fact.serializer(), LocalJson.factJson(fact("保单", "车险", source = "sms")).toString())
        assertTrue(agent.needsConfirm)
    }

    @Test fun `六域完整度：顺序固定、比例与最近到期`() {
        val facts = listOf(fact("证件", "护照", due = now + 10 * day), fact("证件", "驾照", source = "sms", due = now + 5 * day), fact("健康", "过敏"))
        val domains = LocalJson.factDomains(facts, listOf(Rec("m", "matter", "open", "交物业费", dueMillis = now + day)), now)
            .map { json.decodeFromString(FactDomain.serializer(), it.toString()) }
        assertEquals(listOf("money", "schedule", "assets", "health", "people", "home"), domains.map { it.domain })
        val assets = domains.first { it.domain == "assets" }
        assertEquals(2, assets.total); assertEquals(1, assets.complete); assertEquals(0.5, assets.ratio!!, 1e-9)
        assertEquals("驾照", assets.next!!.title)
        assertEquals(1, domains.first { it.domain == "schedule" }.total)
        assertNull(domains.first { it.domain == "money" }.ratio)
        assertNull(domains.first { it.domain == "money" }.summary)
    }

    @Test fun `钱域带流水摘要：记过账不再显示还没有条目`() {
        val rows = listOf(
            com.hearth.core.data.brain.TxnRow(now - day, 30000, "out", "中石化", "交通", "t1"),
            com.hearth.core.data.brain.TxnRow(now - 2 * day, 2650, "out", "便利店", "餐饮", "t2"),
            com.hearth.core.data.brain.TxnRow(now - 3 * day, 500000, "in", "工资", "收入", "t3"),
        )
        val month = com.hearth.core.data.brain.SpendingMath.summarize(rows, now, 30)
        val s = LocalJson.moneySummary(month, rows.size)
        assertEquals("30 天支出 326.50 元", s)
        val money = LocalJson.factDomains(emptyList(), emptyList(), now, s)
            .map { json.decodeFromString(FactDomain.serializer(), it.toString()) }
        assertEquals(s, money.first { it.domain == "money" }.summary)
        assertNull(money.first { it.domain == "assets" }.summary) // 只挂在钱域
        // 只有很久以前的流水
        val old = listOf(com.hearth.core.data.brain.TxnRow(now - 90 * day, 100, "out", "x", "其他", "t9"))
        assertEquals("共 1 笔流水", LocalJson.moneySummary(com.hearth.core.data.brain.SpendingMath.summarize(old, now, 30), 1))
        assertNull(LocalJson.moneySummary(com.hearth.core.data.brain.SpendingMath.summarize(emptyList(), now, 30), 0))
    }

    @Test fun `能力授权：没权限、已打开、可打开三态`() {
        val specs = buildJsonArray {
            add(buildJsonObject { put("id", "calendar"); put("title", "日历"); put("description", "读日程"); put("kind", "sense"); put("permitted", true) })
            add(buildJsonObject { put("id", "sms"); put("title", "短信"); put("description", "读短信"); put("kind", "sense"); put("permitted", false) })
            add(buildJsonObject { put("id", "screen"); put("title", "屏幕"); put("description", "看屏幕"); put("kind", "sense"); put("permitted", true) })
        }
        val r = json.decodeFromString(CapabilitiesResponse.serializer(), LocalJson.capabilities(specs, setOf("calendar", "sms")).toString())
        assertEquals(listOf(CapabilityState.Enabled, CapabilityState.NeedsPermission, CapabilityState.Available), r.capabilities.map { it.state })
        val one = json.decodeFromString(CapabilityView.serializer(), LocalJson.capabilityView(specs[2] as JsonObject, setOf("screen")).toString())
        assertEquals(CapabilityState.Enabled, one.state)
    }

    @Test fun `复盘、管家日志、画像能被页面解析`() {
        val rv = Rec("review-day-x", "review", "done", "今日复盘", "办完 1 件", data = JsonObject(mapOf("rkind" to JsonPrimitive("monthly"), "period" to JsonPrimitive("2026-10"))))
        assertEquals("monthly", json.decodeFromString(Review.serializer(), LocalJson.reviewJson(rv).toString()).kind)
        val a = Rec("a1", "audit", "done", "提醒：交物业费", data = JsonObject(mapOf("tool" to JsonPrimitive("reminder_create"), "origin" to JsonPrimitive("user"))))
        val j = json.decodeFromString(JournalEntry.serializer(), LocalJson.journalJson(a, "useful").toString())
        assertEquals("你自己", j.source); assertEquals("useful", j.verdict)
        assertNull(json.decodeFromString(JournalEntry.serializer(), LocalJson.journalJson(a, null).toString()).verdict)
        val p = LocalJson.portrait(buildJsonArray { add(buildJsonObject { put("field", "作息"); put("value", "早睡") }) })
        assertEquals("早睡", json.decodeFromString(PortraitBody.serializer(), p.toString()).fields.single().value)
    }

    @Test fun `设置：名字与偏好能存能读，Settings 能解析`() {
        val p = OwnerPrefs(name = "小管", style = "warm", since = "2026-10-01", dailyLimit = 3, proactivity = "quiet")
        val back = OwnerSettings.fromJson(OwnerSettings.toJson(p))
        assertEquals(p, back)
        val s = json.decodeFromString(Settings.serializer(), OwnerSettings.settingsJson(p).toString())
        assertEquals("小管", s.persona.name); assertEquals("2026-10-01", s.persona.since); assertEquals(3, s.butlerPrefs.dailyLimit)
        assertEquals(2, p.pushLimit())
        assertEquals(5, p.copy(proactivity = "active").pushLimit())
    }

    @Test fun `免打扰时段：跨午夜与同日窗口`() {
        assertTrue(OwnerPrefsRules.inWindow(LocalTime.of(23, 0), "22:30", "07:00"))
        assertTrue(OwnerPrefsRules.inWindow(LocalTime.of(6, 59), "22:30", "07:00"))
        assertFalse(OwnerPrefsRules.inWindow(LocalTime.of(7, 0), "22:30", "07:00"))
        assertTrue(OwnerPrefsRules.inWindow(LocalTime.of(13, 0), "12:00", "14:00"))
        assertFalse(OwnerPrefsRules.inWindow(LocalTime.of(15, 0), "12:00", "14:00"))
        assertTrue(OwnerPrefsRules.inWindow(LocalTime.of(23, 0), "乱写", "也乱写")) // 写错按默认
    }

    @Test fun `暂停：分钟、今天、永久、恢复`() {
        val z = ZonedDateTime.of(2026, 10, 18, 9, 0, 0, 0, ZoneId.of("Asia/Shanghai"))
        assertEquals("2026-10-18T02:00:00Z", OwnerPrefsRules.pauseUntil(JsonPrimitive(60), z, null))
        assertEquals("2026-10-18T16:00:00Z", OwnerPrefsRules.pauseUntil(JsonPrimitive("today"), z, null))
        assertEquals("forever", OwnerPrefsRules.pauseUntil(JsonPrimitive("forever"), z, null))
        assertNull(OwnerPrefsRules.pauseUntil(JsonNull, z, "forever"))
        val p = OwnerPrefs(pausedUntil = "2026-10-18T02:00:00Z")
        assertTrue(p.paused(z.toInstant().toEpochMilli()))
        assertFalse(p.paused(z.plusHours(2).toInstant().toEpochMilli()))
    }

    @Test fun `后台任务：云端不看电量，本机重任务要充电`() {
        assertTrue(BackgroundPolicy.ok(cloud = true, powerOk = false, charging = false, heavy = true))
        assertTrue(BackgroundPolicy.ok(cloud = false, powerOk = true, charging = false, heavy = false))
        assertFalse(BackgroundPolicy.ok(cloud = false, powerOk = true, charging = false, heavy = true))
        assertTrue(BackgroundPolicy.ok(cloud = false, powerOk = true, charging = true, heavy = true))
        assertFalse(BackgroundPolicy.ok(cloud = false, powerOk = false, charging = true, heavy = false))
    }

    @Test fun `事务办完的复盘一句话`() {
        val m = Rec("m", "matter", "open", "交物业费", dueMillis = now + 3 * day, sourceRef = "短信", createdAt = now - 2 * day)
        assertEquals("从记下到办完用了 2 天，比截止早 3 天。来源：短信。", Matters.matterReviewText(m, now))
        assertTrue(Matters.matterReviewText(m.copy(dueMillis = now - 2 * day), now).contains("晚了 2 天"))
        assertTrue(Matters.matterReviewText(m.copy(createdAt = now, dueMillis = null, sourceRef = null), now).startsWith("当天就办完了"))
    }

    @Suppress("unused")
    private val keep: JsonArray = JsonArray(emptyList())
}
