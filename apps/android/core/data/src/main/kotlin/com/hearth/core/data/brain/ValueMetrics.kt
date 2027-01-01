package com.hearth.core.data.brain

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

/** 北极星指标（ODA_TODO_V2「价值北极星」）。数字全由代码按记录统计，不让模型估。 */
data class ValueSnapshot(
    /** V1 近 30 天错过截止的事（逾期未办 + 办晚了） */
    val v1Missed: Int,
    val v1Total: Int,
    /** V2 日记行动率：日记里提到的"要做的事"，最终办成的比例；分母为 0 时 null */
    val v2Rate: Double?,
    val v2Total: Int,
    /** V3 无用信息占比：被点"没用 / 不再提醒"的反馈占全部反馈 */
    val v3Ratio: Double?,
    val feedbackTotal: Int,
    val pushesToday: Int,
    val pendingCount: Int,
    val baselineV1: Double?,
    val baselineV2: Double?,
) {
    fun v1Rate(): Double? = if (v1Total == 0) null else v1Missed.toDouble() / v1Total
}

/** 一周里管家替主人做成的事（[ValueMetrics.week]）。 */
data class WeekValue(
    val autoTxns: Int,
    val autoTxnCents: Long,
    val capturedMatters: Int,
    val mattersDone: Int,
    val remindersFired: Int,
    val fraudWarned: Int,
    val chargeAlerts: Int,
    val factsSaved: Int,
) {
    val total: Int get() = autoTxns + capturedMatters + remindersFired + fraudWarned + chargeAlerts + factsSaved

    /** 一句话：「这周替你：…」。没有的项不写；什么都没有时如实说。纯函数。 */
    fun line(): String {
        val parts = buildList {
            if (autoTxns > 0) add("从短信自动记账 $autoTxns 笔（支出 ${SpendingMath.yuan(autoTxnCents)} 元）")
            if (capturedMatters > 0) add("记下 $capturedMatters 件要办的事")
            if (remindersFired > 0) add("按时提醒 $remindersFired 次")
            if (factsSaved > 0) add("存进档案 $factsSaved 条")
            if (chargeAlerts > 0) add("提醒扣费和大额支出 $chargeAlerts 次")
            if (fraudWarned > 0) add("拦下 $fraudWarned 条像诈骗的消息")
        }
        val done = if (mattersDone > 0) "你办完了 $mattersDone 件事。" else ""
        return if (parts.isEmpty()) "这周它没替你做什么事（没有新的短信、提醒或待办）。$done" else "这周替你：" + parts.joinToString("，") + "。$done"
    }
}

@Singleton
class ValueMetrics @Inject constructor(private val records: LocalRecords) {
    suspend fun snapshot(nowMillis: Long = System.currentTimeMillis()): ValueSnapshot {
        val since = nowMillis - 30 * 86_400_000L
        val ms = records.list("matter", null, 1000, sinceCreated = since).filter { it.s("mkind") != "diary" && it.dueMillis != null && it.dueMillis!! < nowMillis }
        val missed = ms.count { m ->
            (m.status == "open" && nowMillis - m.dueMillis!! > 86_400_000L) || (m.status == "done" && m.updatedAt > m.dueMillis!! + 3_600_000L)
        }
        val diary = records.list("matter", null, 1000, sinceCreated = since).filter { it.s("mkind") == "diary" }
        val acted = diary.count { it.status == "done" }
        val fb = records.list("feedback", null, 1000, sinceCreated = since)
        val bad = fb.count { it.s("verdict") == "useless" || it.s("verdict") == "never" }
        val good = fb.count { it.s("verdict") == "useful" || it.s("verdict") == "acted" }
        val dayStart = nowMillis - nowMillis % 86_400_000L
        return ValueSnapshot(
            v1Missed = missed, v1Total = ms.size,
            v2Rate = if (diary.isEmpty()) null else acted.toDouble() / diary.size, v2Total = diary.size,
            v3Ratio = if (bad + good == 0) null else bad.toDouble() / (bad + good), feedbackTotal = bad + good,
            pushesToday = records.count("push", sinceCreated = dayStart),
            pendingCount = records.count("pending", "pending"),
            baselineV1 = baseline("v1"), baselineV2 = baseline("v2"),
        )
    }

    /**
     * 「这周它替你做了什么」（生活打磨：价值看得见）：只数管家自己做成的事，数字全由代码按记录统计。
     * remindersFired 由调用方从本机提醒表数（本类只读记录表）。
     */
    suspend fun week(nowMillis: Long = System.currentTimeMillis(), remindersFired: Int = 0): WeekValue {
        val since = nowMillis - 7 * 86_400_000L
        val auto = setOf("sms", "notification", "mail", "album", "file", "screen")
        val txns = records.list("txn", null, 2000, sinceCreated = since).filter { it.source in auto }
        val matters = records.list("matter", null, 1000, sinceCreated = since).filter { it.s("mkind") != "diary" }
        val insights = records.list("insight", null, 500, sinceCreated = since)
        val facts = records.list("fact", "active", 500, sinceCreated = since)
        return WeekValue(
            autoTxns = txns.size,
            autoTxnCents = txns.filter { it.s("dir") != "in" }.sumOf { it.amountCents ?: 0L },
            capturedMatters = matters.count { it.source in auto || it.source == "agent" },
            mattersDone = records.list("matter", "done", 500).count { it.updatedAt >= since && it.s("mkind") != "diary" },
            remindersFired = remindersFired,
            fraudWarned = insights.count { it.s("detector") == "fraud" },
            chargeAlerts = insights.count { it.s("detector") in setOf("large_charge", "renewal_soon", "subscriptions") },
            factsSaved = facts.size,
        )
    }

    fun egressBlocked(): Int = com.hearth.core.network.EgressGuard.blocked.size

    suspend fun baseline(key: String): Double? = records.byDedupe("baseline", "baseline:$key")?.s("value")?.toDoubleOrNull()

    /** 基线只写一次（第一次测到的值），之后用来对比"用了管家以后有没有变好"。 */
    suspend fun setBaseline(key: String, value: Double, note: String) {
        records.put(
            Rec(
                "baseline-$key", "baseline", "done", "$key=$value", note, dedupe = "baseline:$key",
                data = JsonObject(mapOf("value" to JsonPrimitive(value.toString()))),
            ),
        )
    }

    /** 每天记一笔快照，周复盘画趋势。 */
    suspend fun saveDaily(s: ValueSnapshot) {
        val day = java.time.LocalDate.now().toString()
        records.put(
            Rec(
                "metric-$day", "baseline", "done", "daily:$day", dedupe = "daily:$day",
                data = JsonObject(
                    mapOf(
                        "v1Missed" to JsonPrimitive(s.v1Missed), "v1Total" to JsonPrimitive(s.v1Total),
                        "v2Rate" to JsonPrimitive(s.v2Rate?.toString() ?: ""), "v3Ratio" to JsonPrimitive(s.v3Ratio?.toString() ?: ""),
                        "value" to JsonPrimitive(""),
                    ),
                ),
            ),
        )
    }
}
