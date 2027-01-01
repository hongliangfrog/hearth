package com.hearth.core.data.brain

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** 要展示或推送的一条候选信息。 */
data class Candidate(
    val key: String,
    /** 反馈学习的归类：同类连续没用就降频，例如 bill / parcel / spending / goal / school / insight:spending_anomaly */
    val category: String,
    val title: String,
    val detail: String? = null,
    val dueMillis: Long? = null,
    val urgent: Boolean = false,
    /** 有出处：来源条目或一小段原文。没有出处的非紧急项不展示。 */
    val sourceRef: String? = null,
    val recId: String? = null,
    val kind: String = "",
    val why: String = "",
)

/**
 * 价值闸（ODA 原则 10）：简报、卡片、推送、建议统一过闸。
 * 规则：可行动、有时效、是新信息、有出处、与你相关、简短、有额度、会学习。过不了的不显示、不推送。
 */
@Singleton
class ValueGate @Inject constructor(private val records: LocalRecords, private val owner: OwnerSettings) {

    /** 同类连续没用达到 3 次（中间没有"有用 / 采纳"）就屏蔽；点过"不再提醒"永久屏蔽。 */
    suspend fun muted(category: String): Boolean {
        val fb = records.list("feedback", limit = 12).filter { it.s("category") == category }
        if (fb.any { it.s("verdict") == "never" }) return true
        var useless = 0
        for (f in fb) {
            when (f.s("verdict")) {
                "useless" -> useless++
                "useful", "acted" -> break
            }
        }
        return useless >= ValueRules.MUTE_AFTER_USELESS
    }

    suspend fun recordFeedback(category: String, verdict: String, targetId: String?) {
        records.put(Rec(UUID.randomUUID().toString(), "feedback", "done", "$category:$verdict", source = "owner", sourceRef = targetId,
            data = JsonObject(mapOf("category" to JsonPrimitive(category), "verdict" to JsonPrimitive(verdict)))))
    }

    /** 简报用：去重、去过期、去屏蔽类、去无出处的非紧急项，紧急优先，最多 7 条。 */
    suspend fun brief(cands: List<Candidate>, nowMillis: Long): List<Candidate> {
        val seen = HashSet<String>()
        val kept = ArrayList<Candidate>()
        for (c in cands.sortedWith(compareByDescending<Candidate> { it.urgent }.thenBy { it.dueMillis ?: Long.MAX_VALUE })) {
            if (!seen.add(c.key)) continue
            if (ValueRules.expired(c.dueMillis, nowMillis) && !c.urgent) continue
            if (c.sourceRef == null && !c.urgent && c.kind != "reminder") continue
            if (muted(c.category)) continue
            kept += c.copy(title = ValueRules.headline(c.title))
            if (kept.size >= ValueRules.MAX_BRIEF_ITEMS) break
        }
        return kept
    }

    /**
     * 今天还能不能再推一条。按主人在设置里定的来（[OwnerSettings]）：暂停期间一条都不推；
     * 免打扰时段只放紧急的；每天上限 = 每日上限按主动程度换算，紧急的另有 3 条余量。
     * 到点提醒走系统闹钟，不经过这里，暂停和免打扰都不影响它。
     */
    suspend fun pushAllowed(nowMillis: Long, urgent: Boolean, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        val p = owner.current()
        val z = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(nowMillis), zone)
        if (p.paused(nowMillis)) return false
        if (p.quiet(z) && !urgent) return false
        val start = z.toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        val sent = records.count("push", sinceCreated = start)
        return sent < p.pushLimit() || urgent && sent < p.pushLimit() + 3
    }

    /** 这条今天推过没有（同一 key 不重复推）。 */
    suspend fun pushedToday(key: String, nowMillis: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        val start = java.time.Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        return records.list("push", sinceCreated = start, limit = 50).any { it.dedupe == key }
    }

    suspend fun markPushed(key: String, category: String) {
        records.put(
            Rec(
                UUID.randomUUID().toString(), "push", "done", key, sourceRef = key, dedupe = key,
                data = JsonObject(mapOf("category" to JsonPrimitive(category))),
            ),
        )
    }
}
