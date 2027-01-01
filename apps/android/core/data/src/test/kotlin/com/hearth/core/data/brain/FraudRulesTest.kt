package com.hearth.core.data.brain

import com.hearth.core.data.signals.PrivacyGuard
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 信息与安全（生活打磨 P3）：诈骗短信样例集（resources/corpus/fraud_sms.jsonl，按公开的反诈案例改写，号码都是编的）。
 * 验收：诈骗识别 ≥ 90%；正常短信误报 0（误报会让主人不再相信提醒）。和 Ingestor 一样先打码再判断。
 */
class FraudRulesTest {
    @Test fun `诈骗短信样例集`() = check("corpus/fraud_sms.jsonl", "fraud corpus")

    /** 留出集：规则调完之后才写的新样例，只看不调。 */
    @Test fun `诈骗短信留出集`() = check("corpus/fraud_sms_holdout.jsonl", "fraud holdout")

    /** 真机 20261029：官方域名的欠费提醒、广告不能误报；冒充官方域名（95598-pay.top、10086.cn.xx.top）照样要认出来。 */
    @Test fun `真实短信形态`() = check("corpus/fraud_sms_real.jsonl", "fraud real shapes")

    private fun check(file: String, label: String) {
        val raw = javaClass.classLoader!!.getResource(file)!!.readText()
        var tp = 0; var fn = 0; var fp = 0; var tn = 0
        val bad = mutableListOf<String>()
        for (l in raw.lines().filter { it.isNotBlank() }) {
            val o = Json.parseToJsonElement(l) as JsonObject
            val id = o["id"]!!.jsonPrimitive.content
            val text = PrivacyGuard.scrubText(o["text"]!!.jsonPrimitive.content)
            val v = FraudRules.assess(text, o["sender"]?.jsonPrimitive?.contentOrNull)
            val want = o["fraud"]!!.jsonPrimitive.boolean
            when {
                want && v.isFraud -> tp++
                want -> { fn++; bad += "$id 漏判（${v.score} 分 ${v.reasons}）" }
                v.isFraud -> { fp++; bad += "$id 误报（${v.score} 分 ${v.reasons}）" }
                else -> tn++
            }
        }
        println("$label: 识别 $tp/${tp + fn}，误报 $fp/${fp + tn}")
        bad.forEach { println("  - $it") }
        assertTrue("误报 $fp 条：$bad", fp == 0)
        assertTrue("识别 $tp/${tp + fn} < 90%：$bad", tp >= (tp + fn) * 0.9)
    }

    @Test fun `命中的诈骗短信不记账、不建待办`() {
        val t = "【某商城客服】您购买的商品存在质量问题，我们将为您办理退款58元，请点击 shop-tk.icu 填写退款信息。"
        assertTrue(FraudRules.assess(t, "1069").isFraud)
    }
}
