package com.hearth.core.data.signals

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * X4 三边对拍（手机一端）：contracts/privacy/{rules,cases}.json 的副本在 ai_app/contracts/privacy/。
 * hearthd：packages/privacy/test/parity.test.ts；ai_faminy_llm：tests/test_hearth_rules_parity.py。
 */
class PrivacyGuardParityTest {
    private fun repoFile(relative: String): File? {
        var dir: File? = File("").absoluteFile
        repeat(8) {
            val d = dir ?: return null
            File(d, relative).takeIf { it.isFile }?.let { return it }
            dir = d.parentFile
        }
        return null
    }

    private fun load(name: String): JsonObject {
        val f = repoFile("contracts/privacy/$name")
        assumeTrue("找不到 contracts/privacy/$name，跳过对拍", f != null)
        return Json.parseToJsonElement(f!!.readText()).jsonObject
    }

    @Test
    fun `规则与 rules json 逐条一致（id、级别、正则、顺序）`() {
        val rules = load("rules.json")["rules"]!!.jsonArray.map { it.jsonObject }
        assertEquals(rules.map { it.s("id") }, PrivacyGuard.SPECS.map { it.id })
        rules.zip(PrivacyGuard.SPECS).forEach { (r, s) ->
            assertEquals("${s.id}.level", r.s("level"), s.level)
            assertEquals("${s.id}.pattern", r.s("pattern"), s.pattern)
            assertEquals("${s.id}.flags", r.s("flags") == "gi", s.ignoreCase)
            assertEquals("${s.id}.cloud_pattern", r.s("cloud_pattern"), s.cloudPattern)
        }
    }

    @Test
    fun `cases json 每条样例的级别、命中、打码、出云结果一致`() {
        val cases = load("cases.json")["cases"]!!.jsonArray.map { it.jsonObject }
        assertTrue("样例至少 40 条", cases.size >= 40)
        val wrong = mutableListOf<String>()
        for (c in cases) {
            val text = c.s("text")!!
            val e = c["expect"]!!.jsonObject
            val (level, hits) = PrivacyGuard.classify(text)
            if (level != e.s("level")) wrong += "${c.s("id")}.level=$level"
            if (hits != e["hits"]!!.jsonArray.map { it.jsonPrimitive.content }) wrong += "${c.s("id")}.hits=$hits"
            if (PrivacyGuard.scrubText(text) != e.s("scrubbed")) wrong += "${c.s("id")}.scrubbed"
            if (PrivacyGuard.forCloud(text) != e.s("cloud")) wrong += "${c.s("id")}.cloud=${PrivacyGuard.forCloud(text)}"
        }
        assertEquals("与 cases.json 不一致：$wrong", emptyList<String>(), wrong)
    }

    @Test
    fun `出云记号能原样换回，打电话和导航拿到完整信息`() {
        val cm = PrivacyGuard.CloudMask()
        val src = "给李四13800005678、王五13900005678打电话，再导航到幸福路88号3栋"
        val out = PrivacyGuard.forCloud(src, cm)
        assertEquals("给李四[手机尾号5678]、王五[手机尾号5678#2]打电话，再导航到幸福路[门牌已隐藏]", out)
        assertEquals(src, cm.unmask(out))
        // 模型在工具参数里引用记号
        assertEquals("""{"phone":"13900005678"}""", cm.unmask("""{"phone":"[手机尾号5678#2]"}"""))
        assertEquals(mapOf("cn_mobile" to 2, "address" to 1), cm.counted)
    }

    @Test
    fun `流式反打码：记号被切在两段之间也能换回`() {
        val cm = PrivacyGuard.CloudMask()
        PrivacyGuard.forCloud("电话13812345678", cm)
        val u = PrivacyGuard.StreamUnmasker(cm)
        val parts = listOf("好的，我会打给", "[手机尾", "号5678]", "，稍后提醒你。[注意")
        val out = parts.joinToString("") { u.feed(it) } + u.flush()
        assertEquals("好的，我会打给13812345678，稍后提醒你。[注意", out)
    }

    private fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
    @Suppress("unused") private val keep: JsonArray? = null
}
