package com.hearth.core.data.local

import com.hearth.core.data.brain.LocalRecords
import com.hearth.core.data.brain.Rec
import com.hearth.core.data.knowledge.Chunk
import com.hearth.core.data.knowledge.LocalKnowledge
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 换机备份与恢复（V3 6.1 / D12）。不新增按钮：
 * - 导出：设置里原有的「导出我的数据」，内容扩成完整备份（记录、提醒、全部资料、对话）；
 * - 恢复：在新手机上把导出的文件「分享给 Hearth」（原有的分享入口），自动识别成备份并恢复。
 * 已有的条目不覆盖（按 id / 去重键 / 标题+时间判断），重复恢复不会出重复。
 */
@Singleton
class LocalBackup @Inject constructor(private val records: LocalRecords, private val knowledge: LocalKnowledge) {

    suspend fun chunksJson(): JsonArray = JsonArray(knowledge.everything().map(::chunkJson))

    data class Report(val records: Int, val reminders: Int, val chunks: Int, val skipped: Int)

    /** 恢复：只加不改。提醒由调用方用 [addReminder] 写入（要走本机提醒那条路，才会排上闹钟）。 */
    suspend fun restore(root: JsonObject, existingReminders: Set<String>, addReminder: suspend (title: String, dueMillis: Long, repeat: String, note: String?) -> Unit): Report {
        var nr = 0; var nm = 0; var nc = 0; var skip = 0
        for (e in (root["records"] as? JsonArray).orEmpty()) {
            val r = recOf(e as? JsonObject ?: continue) ?: continue
            if (r.id == com.hearth.core.data.brain.OwnerSettings.ID && records.get(r.id) != null) { skip++; continue }
            if (records.get(r.id) != null) { skip++; continue }
            if (records.put(r)) nr++ else skip++
        }
        val now = System.currentTimeMillis()
        for (e in (root["reminders"] as? JsonArray).orEmpty()) {
            val o = e as? JsonObject ?: continue
            val title = o.s("title") ?: continue
            val due = o.s("dueAt")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: continue
            if (o.s("status") != "active" || due < now) { skip++; continue }
            if (reminderKey(title, due) in existingReminders) { skip++; continue }
            addReminder(title, due, o.s("repeat") ?: "none", o.s("note")); nm++
        }
        for (e in (root["chunks"] as? JsonArray).orEmpty()) {
            val c = chunkOf(e as? JsonObject ?: continue) ?: continue
            if (knowledge.put(c)) nc++ else skip++
        }
        // 旧版导出只有 notes（记忆）
        if (root["chunks"] == null) for (e in (root["notes"] as? JsonArray).orEmpty()) {
            val o = e as? JsonObject ?: continue
            val text = o.s("content") ?: continue
            val c = Chunk(o.s("id") ?: "note:${java.util.UUID.randomUUID()}", "note", "笔记", (o.s("createdAt") ?: "").take(10), "private", text,
                o.s("createdAt")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: now)
            if (knowledge.put(c)) nc++ else skip++
        }
        knowledge.refreshStats()
        return Report(nr, nm, nc, skip)
    }

    companion object {
        const val VERSION = 2

        fun isBackup(root: JsonObject?): Boolean = root != null && root["exportedAt"] != null && (root["records"] is JsonArray || root["notes"] is JsonArray)

        fun reminderKey(title: String, dueMillis: Long) = "$title@${dueMillis / 60_000}"

        fun chunkJson(c: Chunk): JsonObject = buildJsonObject {
            put("id", c.id); put("source", c.source); put("title", c.title); put("date", c.date); put("sensitivity", c.sensitivity)
            put("text", c.text); put("createdAt", c.createdAt)
        }

        fun chunkOf(o: JsonObject): Chunk? {
            val id = o.s("id") ?: return null
            val text = o.s("text") ?: return null
            return Chunk(id, o.s("source") ?: "note", o.s("title").orEmpty(), o.s("date").orEmpty(), o.s("sensitivity") ?: "private", text, o.l("createdAt") ?: 0L)
        }

        fun recOf(o: JsonObject): Rec? {
            val id = o.s("id") ?: return null
            val kind = o.s("kind") ?: return null
            val created = o.l("createdAt") ?: System.currentTimeMillis()
            return Rec(
                id, kind, o.s("status") ?: "open", o.s("title").orEmpty(), o.s("body").orEmpty(), o.l("due"), o.l("amountCents"),
                o.s("source") ?: "agent", o.s("sourceRef"), o.s("dedupe"), o["data"] as? JsonObject ?: JsonObject(emptyMap()),
                created, o.l("updatedAt") ?: created,
            )
        }

        private fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.contentOrNull
        private fun JsonObject.l(k: String): Long? = (this[k] as? JsonPrimitive)?.longOrNull
        @Suppress("unused") private val keep: JsonElement? = null
    }
}
