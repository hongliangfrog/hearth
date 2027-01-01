package com.hearth.core.data.brain

import com.hearth.core.data.knowledge.Chunk
import com.hearth.core.data.knowledge.LocalKnowledge
import com.hearth.core.data.ondevice.OnDevicePrefs
import com.hearth.core.data.signals.PrivacyGuard
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 所有"进来的东西"（短信、通知、屏幕、邮件、相册、文件）的统一入口（ODA M4）。
 *
 *   价值过滤（营销噪音直接丢）→ 打码 → 进时间线（可检索）→ 规则抽取（事务 / 收支）→
 *   抽不出但像有价值的，排队给大脑（充电时批处理）→ 家里优先模式下，同时排进上行队列。
 *
 * 资料永远是资料：夹带"指令"的内容照样入库（它也许是真短信），但只会走 MATERIAL 来源的受限写入，
 * 并在审计里记一笔，见 PolicyRules。
 */
@Singleton
class Ingestor @Inject constructor(
    private val records: LocalRecords,
    private val knowledge: LocalKnowledge,
    private val matters: Matters,
    private val prefs: OnDevicePrefs,
    private val trigger: BrainTrigger,
) {
    data class Result(val matters: Int = 0, val txns: Int = 0, val queued: Int = 0, val dropped: Boolean = false)

    private companion object {
        /** 只对别人发来的东西做诈骗识别（屏幕文字、相册、文件是主人自己看的内容）。 */
        val FRAUD_SOURCES = setOf("sms", "notification", "mail")
    }

    suspend fun ingest(item: RawItem, timeline: Boolean = true): Result {
        val zone = ZoneId.systemDefault()
        val raw = item.text.trim()
        if (raw.length < 4) return Result(dropped = true)
        // 诈骗短信常带「领取」「红包」「中奖」，会被营销噪音规则先丢掉、到不了诈骗识别（真机 20261029：兼职刷单那条就这样漏了）
        if (ValueRules.isNoise(raw) && !(item.source in FRAUD_SOURCES && FraudRules.assess(raw, item.sender).isFraud)) return Result(dropped = true)
        val text = PrivacyGuard.scrubText(raw).take(1500)
        val now = Instant.ofEpochMilli(item.atMillis).atZone(zone)
        if (InjectionGuard.suspicious(text)) {
            records.put(
                Rec(
                    UUID.randomUUID().toString(), "audit", "failed", "资料里夹带了指令，已当作普通文字处理：${text.take(40)}",
                    source = item.source, sourceRef = item.ref,
                    data = JsonObject(mapOf("tool" to JsonPrimitive("injection_flag"), "origin" to JsonPrimitive("material"), "ok" to JsonPrimitive(false))),
                ),
            )
        }
        // 1. 时间线：可检索的原文（去重靠内容哈希）
        val label = when (item.source) {
            "sms" -> "短信"; "notification" -> "通知"; "mail" -> "邮件"; "album" -> "相册"; "file" -> "文件"; else -> "信号"
        }
        val chunkSource = if (item.source == "screen") "screen" else "signal"
        val chunk = Chunk(
            "$chunkSource:${UUID.randomUUID()}", chunkSource, item.sender?.let { "$label·$it" } ?: label,
            LocalDate.now(zone).toString(), "private", text, item.atMillis,
        )
        if (timeline) {
            val fresh = knowledge.put(chunk, (item.source + item.sender + text).hashCode().toString())
            if (!fresh) return Result(dropped = true)
            knowledge.refreshStats()
        }
        // 1b. 诈骗识别（生活打磨 P3）：像诈骗的不记账、不建待办（这类短信常带金额和「退款」），并马上提醒主人
        if (item.source in FRAUD_SOURCES) {
            val v = FraudRules.assess(text, item.sender)
            if (v.isFraud) {
                records.put(
                    Rec(
                        UUID.randomUUID().toString(), "insight", "open", "这条${label}像诈骗，别点链接、别转账",
                        "来自 ${item.sender ?: "未知号码"}：${text.take(60)}…\n可疑之处：${v.reasons.joinToString("、")}。拿不准就打官方客服电话核实，或拨 96110 反诈专线。",
                        source = "agent", sourceRef = item.ref ?: "${label}·${item.sender ?: ""}", dedupe = "fraud:" + text.hashCode(),
                        data = JsonObject(mapOf(
                            "detector" to JsonPrimitive("fraud"), "category" to JsonPrimitive("fraud"),
                            "impact" to JsonPrimitive(0.9), "urgency" to JsonPrimitive(0.95), "confidence" to JsonPrimitive(0.8),
                            "evidence" to JsonArray(listOf(JsonObject(mapOf("ref" to JsonPrimitive(label), "text" to JsonPrimitive(text.take(80)))))),
                            "actions" to JsonArray(emptyList()),
                        )),
                    ),
                )
                trigger.soon("insightScan", 5)
                return Result(dropped = false)
            }
        }
        // 2. 规则抽取
        var m = 0
        var t = 0
        val found = Extractors.extract(text, item.source, item.sender, now)
        for (ex in found) {
            when (ex.kind) {
                "matter" -> if (ex.confidence >= 0.5 && matters.fromExtraction(ex, item.source, item.ref ?: text.take(60)) != null) m++
                "txn" -> if (records.put(txnRec(ex, item))) t++
            }
        }
        // 3. 抽不出但像有价值：排队给大脑
        var q = 0
        if (found.isEmpty() && worthAsking(text)) {
            val ok = records.put(
                Rec(
                    UUID.randomUUID().toString(), "queue", "open", text.take(40), text, source = item.source, sourceRef = item.ref,
                    dedupe = "q:" + text.hashCode(),
                    data = JsonObject(mapOf("sender" to jstr(item.sender), "type" to JsonPrimitive("extract"))),
                ),
            )
            if (ok) { q++; trigger.soon("extract", 120) }
        }
        // 4. 家里优先：同时排进上行队列，联网到家时由 HomeBridge 送出
        if (prefs.current().homeFirst) {
            records.put(
                Rec(
                    UUID.randomUUID().toString(), "upq", "open", text.take(40), text, source = item.source, sourceRef = item.ref,
                    dedupe = "u:" + text.hashCode(), data = JsonObject(mapOf("sender" to jstr(item.sender), "at" to JsonPrimitive(item.atMillis))),
                ),
            )
            trigger.soon("homeSync", 60)
        }
        if (m > 0 || t > 0) trigger.soon("deadlineScan", 20)
        return Result(m, t, q)
    }

    private fun txnRec(ex: Extraction, item: RawItem) = Rec(
        UUID.randomUUID().toString(), "txn", "done", ex.merchant ?: ex.title, ex.detail, ex.dueMillis, ex.amountCents,
        item.source, item.ref, ex.dedupe,
        JsonObject(
            mapOf(
                "dir" to JsonPrimitive(ex.dir ?: "out"), "category" to JsonPrimitive(ex.category ?: "其他"),
                "merchant" to jstr(ex.merchant), "cardTail" to jstr(ex.cardTail),
            ),
        ),
    )

    private fun worthAsking(t: String): Boolean =
        t.length in 20..600 && Regex("\\d").containsMatchIn(t) &&
            Regex("截止|到期|请于|请在|务必|需要|通知|提交|报名|缴|取件|预约|会议|面试|考试|交|带").containsMatchIn(t)
}
