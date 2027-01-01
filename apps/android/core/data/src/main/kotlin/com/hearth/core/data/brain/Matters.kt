package com.hearth.core.data.brain

import com.hearth.core.data.knowledge.LocalAlarmScheduler
import com.hearth.core.data.knowledge.LocalTools
import com.hearth.core.data.repository.ReminderRepository
import com.hearth.core.model.ReminderStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * 事务（要跟进的事）：快递、缴费、预约、学校通知，以及你和管家一起拆出来的步骤。
 * 一件事从出现到办完，经过的催办阶段 stage 在这里推进（截止前 3 天 → 前 1 天 → 当天 → 逾期），
 * 每个阶段只提醒一次，所以不会反复打扰。
 */
@Singleton
class Matters @Inject constructor(
    private val records: LocalRecords,
    private val tools: Provider<LocalTools>,
    private val alarms: LocalAlarmScheduler,
    private val reminders: ReminderRepository,
) {
    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    /** 把抽取结果落成一件事；同一来源重复出现只保留一条。返回新建的事务（已存在返回 null）。 */
    suspend fun fromExtraction(ex: Extraction, source: String, ref: String?, withReminder: Boolean = true): Rec? {
        val rec = Rec(
            id = UUID.randomUUID().toString(), kind = "matter", status = "open", title = ex.title, body = ex.detail,
            dueMillis = ex.dueMillis, amountCents = ex.amountCents, source = source, sourceRef = ref, dedupe = ex.dedupe,
            data = JsonObject(
                mapOf(
                    "mkind" to JsonPrimitive(ex.mkind), "stage" to JsonPrimitive(0),
                    "confidence" to JsonPrimitive(ex.confidence), "category" to jstr(ex.category),
                ),
            ),
        )
        if (!records.put(rec)) return null
        if (withReminder) ensureReminder(rec)
        return rec
    }

    suspend fun add(
        title: String,
        dueMillis: Long?,
        mkind: String = "other",
        detail: String = "",
        source: String = "agent",
        ref: String? = null,
        goalId: String? = null,
        steps: List<String> = emptyList(),
        amountCents: Long? = null,
    ): Rec {
        val data = buildMap<String, kotlinx.serialization.json.JsonElement> {
            put("mkind", JsonPrimitive(mkind)); put("stage", JsonPrimitive(0))
            goalId?.let { put("goalId", JsonPrimitive(it)) }
            if (steps.isNotEmpty()) put("steps", JsonArray(steps.map { s -> buildJsonObject { put("title", s); put("done", false) } }))
        }
        val rec = Rec(UUID.randomUUID().toString(), "matter", "open", title.take(120), detail, dueMillis, amountCents, source, ref, null, JsonObject(data))
        records.upsert(rec)
        if (dueMillis != null) ensureReminder(rec)
        return rec
    }

    /** 给有截止时间的事务排一个到点提醒（截止前一天 9 点，不够就提前 2 小时）。已排过的不重复。 */
    suspend fun ensureReminder(m: Rec): String? {
        if (m.s("reminderId") != null) return m.s("reminderId")
        val due = m.dueMillis ?: return null
        val zone = ZoneId.systemDefault()
        val at = DateHints.reminderTime(due, System.currentTimeMillis(), zone) ?: return null
        val local = Instant.ofEpochMilli(at).atZone(zone).toLocalDateTime().format(fmt)
        val r = tools.get().createReminder(m.title, local, zone)
        if (!r.ok) return null
        val rid = (r.undo?.get("id") as? JsonPrimitive)?.content ?: return null
        records.update(m.id) { it.withData("reminderId" to JsonPrimitive(rid)) }
        return rid
    }

    suspend fun setStatus(id: String, status: String): Rec? {
        val before = records.get(id)
        val next = records.update(id) { it.copy(status = status) } ?: return null
        // 一件事办完，复盘页「事务」里记一笔：用了几天、是否按时（规则版，不调模型）
        if (status == "done" && before?.status == "open" && next.s("mkind") != "diary") {
            records.upsert(Rec("review-matter-$id", "review", "done", "办完：${next.title.take(30)}", Matters.matterReviewText(next, System.currentTimeMillis()), source = "agent",
                data = JsonObject(mapOf("period" to JsonPrimitive(java.time.LocalDate.now().toString()), "rkind" to JsonPrimitive("matter"), "matterId" to JsonPrimitive(id)))))
        }
        if (status != "open") next.s("reminderId")?.let { rid ->
            runCatching { reminders.setStatus(rid, ReminderStatus.Cancelled) }
            alarms.cancel(rid)
        }
        return next
    }

    /** 稍后：截止顺延，催办阶段回到 0，原提醒作废并重排。 */
    suspend fun snooze(id: String, untilMillis: Long): Rec? {
        val cur = records.get(id) ?: return null
        cur.s("reminderId")?.let { rid ->
            runCatching { reminders.setStatus(rid, ReminderStatus.Cancelled) }
            alarms.cancel(rid)
        }
        val next = records.update(id) {
            it.copy(dueMillis = untilMillis, status = "open").withData("stage" to JsonPrimitive(0), "reminderId" to kotlinx.serialization.json.JsonNull)
        } ?: return null
        ensureReminder(next)
        return next
    }

    suspend fun setStage(id: String, stage: Int) {
        records.update(id) { it.withData("stage" to JsonPrimitive(stage)) }
    }

    suspend fun setStep(id: String, index: Int, done: Boolean): Rec? = records.update(id) { m ->
        val steps = m.arr("steps").mapIndexed { i, e ->
            if (i == index && e is JsonObject) JsonObject(e + ("done" to JsonPrimitive(done))) else e
        }
        m.withData("steps" to JsonArray(steps))
    }

    suspend fun open(limit: Int = 100): List<Rec> = records.list("matter", status = "open", limit = limit, order = "COALESCE(due, 9999999999999) ASC")

    companion object {
        /** 一件事办完的复盘一句话：用了几天、比截止早/晚多少、从哪来的。纯函数，可单测。 */
        fun matterReviewText(m: Rec, doneAt: Long): String {
            val days = ((doneAt - m.createdAt) / 86_400_000L).toInt()
            val took = if (days <= 0) "当天就办完了" else "从记下到办完用了 $days 天"
            val due = m.dueMillis?.let { d ->
                val diff = ((d - doneAt) / 86_400_000L).toInt()
                when {
                    doneAt <= d && diff >= 1 -> "，比截止早 $diff 天"
                    doneAt <= d -> "，赶在截止前办完"
                    else -> "，比截止晚了 ${((doneAt - d) / 86_400_000L).toInt().coerceAtLeast(1)} 天"
                }
            }.orEmpty()
            val from = m.sourceRef?.takeIf { it.isNotBlank() && it.length <= 40 }?.let { "。来源：$it" }.orEmpty()
            return "$took$due$from。"
        }

        /** 催办阶段：0 没到 → 1 前 3 天 → 2 前 1 天 → 3 当天 → 4 逾期。纯函数，可单测。 */
        /**
         * 催办阶段：0 不催 / 1 / 2 推送 / 3 紧急推送 / 4 已过期。
         * 证件、保单、车险这类到期（mkind = expiry）要提前办，按 60 / 30 / 7 天催；其余按 3 / 1 / 当天。
         */
        fun stageFor(dueMillis: Long, nowMillis: Long, zone: ZoneId = ZoneId.systemDefault(), mkind: String = ""): Int {
            if (nowMillis > dueMillis) return 4
            val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
            val dueDay = Instant.ofEpochMilli(dueMillis).atZone(zone).toLocalDate()
            val days = java.time.temporal.ChronoUnit.DAYS.between(today, dueDay)
            if (mkind == EXPIRY) return when {
                days <= 7 -> 3
                days <= 30 -> 2
                days <= 60 -> 1
                else -> 0
            }
            return when {
                days <= 0 -> 3
                days <= 1 -> 2
                days <= 3 -> 1
                else -> 0
            }
        }

        fun stageText(stage: Int, mkind: String = ""): String = if (mkind == EXPIRY) when (stage) {
            1 -> "两个月内到期"
            2 -> "一个月内到期，该准备续办了"
            3 -> "一周内到期"
            4 -> "已过期"
            else -> ""
        } else when (stage) {
            1 -> "还有几天"
            2 -> "明天截止"
            3 -> "今天截止"
            4 -> "已逾期"
            else -> ""
        }

        /** 证件、保单、车辆年检这类「到期」事项。 */
        const val EXPIRY = "expiry"
    }
}
