package com.hearth.core.data.brain

import com.hearth.core.data.signals.PrivacyGuard
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 钱的维度（生活打磨 P1）：常见银行 / 支付短信和通知的格式样例集（resources/corpus/money_sms.jsonl）。
 * 样例按各家公开的短信格式改写，号码、姓名、余额都是编的；真机接上后用真实短信抽样复核。
 * 和 Ingestor 一样先打码再抽取。验收：入账（方向 + 金额）准确率 ≥ 95%；验证码、失败、预授权、营销、
 * 信用卡还款（钱已经在消费时记过）一条都不能记成收支。
 */
class MoneySmsCorpusTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = ZonedDateTime.of(2026, 10, 28, 12, 31, 0, 0, zone)

    private data class Case(val id: String, val sender: String, val text: String, val expect: String, val dir: String?, val cents: Long?, val category: String?, val merchant: String?)

    private fun cases(file: String = "corpus/money_sms.jsonl"): List<Case> {
        val raw = javaClass.classLoader!!.getResource(file)!!.readText()
        return raw.lines().filter { it.isNotBlank() }.map { l ->
            val o = Json.parseToJsonElement(l) as JsonObject
            fun s(k: String) = o[k]?.jsonPrimitive?.contentOrNull
            Case(s("id")!!, s("sender")!!, s("text")!!, s("expect")!!, s("dir"), o["cents"]?.jsonPrimitive?.longOrNull, s("category"), s("merchant"))
        }
    }

    private fun run(c: Case): List<Extraction> = Extractors.extract(PrivacyGuard.scrubText(c.text), "sms", c.sender, now)

    @Test fun `银行和支付短信样例集`() = check("corpus/money_sms.jsonl", "money corpus")

    /** 留出集：调规则时没看过的格式（其他银行、京东 / 云闪付 / 美团）。只调规则不改它；通过线相同。 */
    @Test fun `银行和支付短信留出集`() = check("corpus/money_sms_holdout.jsonl", "money holdout")

    /** 第二份留出集：第一份留出集暴露问题、改了规则之后才第一次跑它（防止对着留出集调规则）。 */
    @Test fun `银行和支付短信留出集二`() = check("corpus/money_sms_holdout2.jsonl", "money holdout2")

    /** 真机 20261029 复核 90 天真实短信发现的形态（脱敏改写）：缴费回执、运营商验证密码、券到期 / 续费补贴 / 超套提醒这类不是账单。 */
    @Test fun `真实短信形态`() = check("corpus/money_sms_real.jsonl", "money real shapes")

    private fun check(file: String, label: String) {
        val all = cases(file)
        val bad = mutableListOf<String>()
        var txnOk = 0
        var txnN = 0
        var catOk = 0
        var catN = 0
        for (c in all) {
            val r = run(c)
            val txns = r.filter { it.kind == "txn" }
            when (c.expect) {
                "txn" -> {
                    txnN++
                    val t = txns.singleOrNull()
                    if (t != null && t.dir == c.dir && t.amountCents == c.cents) txnOk++ else bad += "${c.id}: 期望 ${c.dir} ${c.cents}，实际 ${txns.map { "${it.dir} ${it.amountCents}" }}"
                    if (c.category != null) { catN++; if (t?.category == c.category) catOk++ else bad += "${c.id}: 分类期望 ${c.category}，实际 ${t?.category}" }
                    if (c.merchant != null && t?.merchant != c.merchant) bad += "${c.id}: 商户期望 ${c.merchant}，实际 ${t?.merchant}"
                    if (r.any { it.mkind == "bill" }) bad += "${c.id}: 已经付了的钱不该再生成缴费待办"
                }
                "bill" -> {
                    val b = r.filter { it.mkind == "bill" }
                    if (b.size != 1 || txns.isNotEmpty()) bad += "${c.id}: 期望 1 条缴费待办、0 条收支，实际 待办 ${b.size}、收支 ${txns.size}"
                    else if (c.cents != null && b[0].amountCents != c.cents) bad += "${c.id}: 待办金额期望 ${c.cents}，实际 ${b[0].amountCents}"
                }
                "parcel" -> if (r.none { it.mkind == "parcel" } || txns.isNotEmpty()) bad += "${c.id}: 期望取快递待办、不记收支，实际 ${r.map { it.kind + "/" + it.mkind }}"
                "none" -> if (txns.isNotEmpty() || r.any { it.mkind == "bill" }) bad += "${c.id}: 不该记收支或待办，实际 ${r.map { "${it.kind}/${it.mkind} ${it.amountCents}" }}"
            }
        }
        val acc = txnOk.toDouble() / txnN
        println("$label: 入账 $txnOk/$txnN（${"%.0f".format(acc * 100)}%），分类 $catOk/$catN，问题 ${bad.size} 条")
        bad.forEach { println("  - $it") }
        assertTrue("入账准确率 ${"%.0f".format(acc * 100)}% < 95%", acc >= 0.95)
        val wrongNone = bad.count { it.contains("不该记收支") }
        assertTrue("验证码 / 失败 / 预授权 / 营销 / 还款被记成收支：$wrongNone 条", wrongNone == 0)
        assertTrue("分类 $catOk/$catN 低于 90%", catOk >= catN * 0.9)
        assertTrue("其他问题：\n" + bad.joinToString("\n"), bad.isEmpty())
    }
}
