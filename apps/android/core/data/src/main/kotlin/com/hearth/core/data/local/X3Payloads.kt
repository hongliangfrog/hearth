package com.hearth.core.data.local

import com.hearth.core.data.brain.Rec
import com.hearth.core.data.brain.jnum
import com.hearth.core.data.knowledge.Chunk
import com.hearth.core.data.knowledge.LocalReminder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant

/**
 * 手机 ↔ 家里 Hearth 的载荷（契约 X3：contracts/x3/），全是纯函数，JVM 单测（X3ContractTest）逐字段和契约示例比对。
 *
 * 副本的行格式与「导出我的数据」的备份格式相同（rec 的驼峰字段），一份格式两处用。
 * HLC = "<13 位毫秒>-<5 位计数>-<设备 id>"：手机是主本，用行的 updatedAt 作时间，同一行越新 HLC 越大。
 */
object X3Payloads {
    fun hlc(ms: Long, deviceId: String, counter: Int = 0): String = "%013d-%05d-%s".format(ms, counter, deviceId)

    fun recRow(r: Rec): JsonObject = JsonObject(
        mapOf(
            "id" to JsonPrimitive(r.id), "kind" to JsonPrimitive(r.kind), "status" to JsonPrimitive(r.status),
            "title" to JsonPrimitive(r.title), "body" to JsonPrimitive(r.body), "due" to jnum(r.dueMillis),
            "amountCents" to jnum(r.amountCents), "source" to JsonPrimitive(r.source), "data" to r.data,
            "sourceRef" to (r.sourceRef?.let(::JsonPrimitive) ?: JsonNull),
            "dedupe" to (r.dedupe?.let(::JsonPrimitive) ?: JsonNull),
            "createdAt" to JsonPrimitive(r.createdAt), "updatedAt" to JsonPrimitive(r.updatedAt),
        ),
    )

    /** 本机提醒在副本里也是一条 rec（kind = reminder，id 加 rem: 前缀），家里和训练导出按同一种行处理。 */
    fun reminderRec(r: LocalReminder): Rec = Rec(
        id = "rem:${r.id}", kind = "reminder", status = r.status, title = r.title, body = r.note.orEmpty(),
        dueMillis = r.dueMillis, source = "owner",
        data = JsonObject(mapOf("repeat" to JsonPrimitive(r.repeat))),
        createdAt = r.createdAt, updatedAt = maxOf(r.updatedAt, r.createdAt),
    )

    fun chunkRow(c: Chunk): JsonObject = LocalBackup.chunkJson(c)

    fun op(tbl: String, pk: String, updatedAt: Long, deviceId: String, row: JsonObject?): JsonObject = buildJsonObject {
        put("opId", "$deviceId:$tbl:$pk:$updatedAt")
        put("hlc", hlc(updatedAt, deviceId))
        put("tbl", tbl)
        put("pk", pk)
        put("kind", if (row == null) "delete" else "upsert")
        put("row", row ?: JsonNull)
    }

    fun push(deviceId: String, ops: List<JsonObject>, liveRec: List<String>? = null, liveChunk: List<String>? = null): JsonObject = buildJsonObject {
        put("deviceId", deviceId)
        put("ops", JsonArray(ops))
        if (liveRec != null || liveChunk != null) {
            put("live", buildJsonObject {
                liveRec?.let { put("rec", JsonArray(it.map(::JsonPrimitive))) }
                liveChunk?.let { put("chunk", JsonArray(it.map(::JsonPrimitive))) }
            })
        }
    }

    /** 一次大模型调用的摘要：只有计数和规则 ID，不能有任何正文（契约 replica-row-audit，additionalProperties: false）。 */
    data class Audit(
        val atMillis: Long, val model: String, val zone: String, val tools: List<String>,
        val messages: Int, val chars: Int, val masked: Map<String, Int>, val latencyMs: Long, val ok: Boolean,
    )

    fun auditRow(a: Audit): JsonObject = buildJsonObject {
        put("at", Instant.ofEpochMilli(a.atMillis).toString())
        put("model", a.model.take(80))
        put("zone", a.zone)
        put("tools", JsonArray(a.tools.filter { TOOL.matches(it) }.distinct().take(40).map(::JsonPrimitive)))
        put("messages", a.messages)
        put("chars", a.chars)
        put("masked", JsonObject(a.masked.filterKeys { RULE.matches(it) }.mapValues { JsonPrimitive(it.value) }))
        put("latencyMs", a.latencyMs)
        put("ok", a.ok)
    }

    fun auditToJson(a: Audit): String = auditRow(a).toString()

    fun backupMeta(ivB64: String, createdAt: Instant, plainBytes: Int, sha256OfCipher: String, deviceId: String): JsonObject = buildJsonObject {
        put("v", 1)
        put("alg", "A256GCM")
        put("ivB64", ivB64)
        put("createdAt", createdAt.toString())
        put("plainBytes", plainBytes)
        put("sha256OfCipher", sha256OfCipher)
        put("deviceId", deviceId)
    }

    fun backupBlob(meta: JsonObject, cipherB64: String): JsonObject = buildJsonObject { put("meta", meta); put("cipherB64", cipherB64) }

    fun backupKey(keyB64: String, createdAt: Instant): JsonObject = buildJsonObject {
        put("alg", "A256GCM"); put("keyB64", keyB64); put("createdAt", createdAt.toString())
    }

    private val TOOL = Regex("^[a-z][a-z0-9_]{1,60}$")
    private val RULE = Regex("^[a-z_]{2,40}$")
}
