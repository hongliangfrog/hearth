package com.hearth.core.data.brain

import com.hearth.core.data.knowledge.LocalAlarmScheduler
import com.hearth.core.data.knowledge.LocalKnowledge
import com.hearth.core.data.repository.ReminderRepository
import com.hearth.core.model.ReminderStatus
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 审计与撤销（ODA M2-3 / M5-12）：管家做的每一件事都记一笔——谁让做的、做了什么、能不能撤销。
 * 「管家做了什么」页读这里；撤销按 undo 里的 op 执行，撤不了的如实说。
 */
@Singleton
class Audit @Inject constructor(
    private val records: LocalRecords,
    private val knowledge: LocalKnowledge,
    private val alarms: LocalAlarmScheduler,
    private val reminders: ReminderRepository,
) {
    suspend fun log(
        tool: String,
        origin: Origin,
        summary: String,
        ok: Boolean,
        undo: JsonObject? = null,
        source: String? = null,
    ): String {
        val id = UUID.randomUUID().toString()
        val data = buildMap<String, kotlinx.serialization.json.JsonElement> {
            put("tool", JsonPrimitive(tool))
            put("origin", JsonPrimitive(origin.name.lowercase()))
            put("ok", JsonPrimitive(ok))
            if (undo != null) put("undo", undo)
        }
        records.upsert(
            Rec(
                id, "audit", if (ok) "done" else "failed", summary.take(200),
                source = "agent", sourceRef = source, data = JsonObject(data),
            ),
        )
        return id
    }

    suspend fun recent(days: Int): List<Rec> {
        val since = System.currentTimeMillis() - days * 86_400_000L
        return records.list("audit", sinceCreated = since, limit = 300, order = "created_at DESC")
    }

    /** 执行撤销。返回 (是否成功, 说明)。 */
    suspend fun undo(auditId: String): Pair<Boolean, String> {
        val a = records.get(auditId) ?: return false to "没有这条记录"
        if (a.status == "undone") return false to "已经撤销过了"
        val op = (a.data["undo"] as? JsonObject) ?: return false to "这一步无法自动撤销"
        val kind = (op["op"] as? JsonPrimitive)?.content
        val target = (op["id"] as? JsonPrimitive)?.content
        val ok = when (kind) {
            "delete_rec" -> target?.let { records.delete(it); true } ?: false
            "set_status" -> target?.let { t ->
                val st = (op["status"] as? JsonPrimitive)?.content ?: "open"
                records.update(t) { it.copy(status = st) } != null
            } ?: false
            "cancel_reminder" -> target?.let { t ->
                reminders.setStatus(t, ReminderStatus.Cancelled)
                alarms.cancel(t)
                true
            } ?: false
            "delete_chunk" -> target?.let { knowledge.deleteId(it); knowledge.refreshStats(); true } ?: false
            else -> false
        }
        if (!ok) return false to "撤销没有成功"
        records.update(auditId) { it.copy(status = "undone") }
        return true to "已撤销：${a.title}"
    }
}
