package com.hearth.core.data.brain

import com.hearth.core.data.signals.PrivacyGuard
import com.hearth.core.data.signals.SignalFilter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.ZoneId

/**
 * 真实短信复核用的离线跑批（不是回归测试，平时跳过）：主人手机里导出的短信 → 和手机同一套规则
 * （SignalFilter.smsToCapture → 打码 → FraudRules → Extractors）→ 每条的判定写到 REAL_SMS_OUT，由人逐条核对。
 * 真实短信不进仓库：REAL_SMS_IN 指向工作区外的私有目录（JSON 数组，每项 sender / at / text）。
 *
 *   REAL_SMS_IN=/data/tmp/x/all.json REAL_SMS_OUT=/data/tmp/x/out.jsonl ./gradlew :core:data:testDebugUnitTest --tests '*RealSmsAuditTest*'
 */
class RealSmsAuditTest {
    @Test fun audit() {
        val inPath = System.getenv("REAL_SMS_IN")
        val outPath = System.getenv("REAL_SMS_OUT")
        assumeTrue("没有 REAL_SMS_IN，跳过", !inPath.isNullOrBlank() && !outPath.isNullOrBlank())
        val zone = ZoneId.of("Asia/Shanghai")
        val rows = Json.parseToJsonElement(File(inPath!!).readText()) as JsonArray
        File(outPath!!).printWriter().use { w ->
            rows.forEachIndexed { i, e ->
                val o = e as JsonObject
                val sender = o["sender"]?.jsonPrimitive?.contentOrNull
                val text = o["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val at = o["at"]?.jsonPrimitive?.longOrNull ?: 0L
                val kept = SignalFilter.smsToCapture(sender, text)
                val clean = kept?.let { PrivacyGuard.scrubText(it) }
                val fraud = clean?.let { FraudRules.assess(it, sender) }
                val ex = if (clean != null && fraud?.isFraud != true) Extractors.extract(clean, "sms", sender, Instant.ofEpochMilli(at).atZone(zone)) else emptyList()
                w.println(buildJsonObject {
                    put("i", i)
                    put("kept", kept != null)
                    put("fraud", fraud?.isFraud == true)
                    put("fraudWhy", fraud?.reasons?.joinToString("、") ?: "")
                    put("ex", ex.joinToString(" | ") { x ->
                        if (x.kind == "txn") "txn ${x.dir} ${x.amountCents} ${x.merchant ?: ""} ${x.category ?: ""}" else "matter ${x.mkind} ${x.title}"
                    })
                }.toString())
            }
        }
    }
}
