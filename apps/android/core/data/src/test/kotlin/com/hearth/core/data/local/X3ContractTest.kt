package com.hearth.core.data.local

import com.hearth.core.data.brain.Rec
import com.hearth.core.data.knowledge.Chunk
import com.hearth.core.data.knowledge.LocalReminder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/**
 * 契约 X3（手机一端）：X3Payloads 生成的载荷和 ai_app/contracts/system/x3/examples 的示例逐字段比对（键集合相同、JSON 类型相同）。
 * hearthd 一端：apps/hearthd/test/x3-contract.test.ts（同一批示例喂给生产 zod schema 和真实接口）。
 */
class X3ContractTest {
    private fun repoFile(relative: String): File? {
        var dir: File? = File("").absoluteFile
        repeat(8) {
            val d = dir ?: return null
            File(d, relative).takeIf { it.isFile }?.let { return it }
            dir = d.parentFile
        }
        return null
    }

    private fun example(name: String): JsonObject {
        val f = repoFile("contracts/system/x3/examples/$name")
        assumeTrue("找不到契约副本 $name，跳过", f != null)
        return Json.parseToJsonElement(f!!.readText()).jsonObject
    }

    private fun schemaProps(name: String, def: String? = null): Set<String> {
        val f = repoFile("contracts/system/x3/$name")!!
        val s = Json.parseToJsonElement(f.readText()).jsonObject
        val o = if (def != null) s["definitions"]!!.jsonObject[def]!!.jsonObject else s
        return o["properties"]!!.jsonObject.keys
    }

    private fun kind(e: JsonElement): String = when (e) {
        is JsonNull -> "null"
        is JsonObject -> "object"
        is JsonArray -> "array"
        is JsonPrimitive -> if (e.isString) "string" else if (e.content == "true" || e.content == "false") "boolean" else "number"
    }

    /** 示例与实际：键集合相同、每个键的 JSON 类型相同（null 和任意类型兼容）；数组按第一个元素递归。 */
    private fun sameShape(expected: JsonElement, actual: JsonElement, path: String = "$", out: MutableList<String> = mutableListOf()): List<String> {
        if (expected is JsonNull || actual is JsonNull) return out
        if (kind(expected) != kind(actual)) { out += "$path：示例 ${kind(expected)}，实际 ${kind(actual)}"; return out }
        if (expected is JsonObject && actual is JsonObject) {
            if (expected.keys != actual.keys) out += "$path：键不同，示例 ${expected.keys - actual.keys}，实际多 ${actual.keys - expected.keys}"
            expected.keys.intersect(actual.keys).forEach { sameShape(expected[it]!!, actual[it]!!, "$path.$it", out) }
        }
        if (expected is JsonArray && actual is JsonArray && expected.isNotEmpty() && actual.isNotEmpty()) sameShape(expected[0], actual[0], "$path[0]", out)
        return out
    }

    private val device = "dev-1a2b3c"
    private val rec = Rec(id = "r-7f3a", kind = "matter", title = "给妈打电话", dueMillis = 1761523200000, createdAt = 1761480000000, updatedAt = 1761480000000)
    private val chunk = Chunk("note-1a", "journal", "国庆", "2026-10-02", "private", "国庆第二天去了千岛湖", 1761480000000)
    private val audit = X3Payloads.Audit(1761480000000, "qwen3.8-flash", "cloud", listOf("reminder_create"), 6, 5321, mapOf("cn_mobile" to 1), 2310, true)

    @Test
    fun `副本推送载荷和契约示例结构一致`() {
        val ex = example("valid-replica-push.request--mixed.json")
        val ops = listOf(
            X3Payloads.op("rec", rec.id, rec.updatedAt, device, X3Payloads.recRow(rec)),
            X3Payloads.op("chunk", chunk.id, chunk.createdAt, device, X3Payloads.chunkRow(chunk)),
            X3Payloads.op("audit", "a-0001", audit.atMillis, device, X3Payloads.auditRow(audit)),
            X3Payloads.op("rec", "r-old", 1761480000004, device, null),
        )
        val mine = X3Payloads.push(device, ops, listOf(rec.id), listOf(chunk.id))
        assertEquals(emptyList<String>(), sameShape(ex, mine))
        // 每条 op 和示例里对应位置的 op 逐个比（rec / chunk / audit / delete 四种）
        ex["ops"]!!.jsonArray.zip(mine["ops"]!!.jsonArray).forEachIndexed { i, (e, m) -> assertEquals("ops[$i]", emptyList<String>(), sameShape(e, m)) }
        assertTrue(mine["ops"]!!.jsonArray[0].jsonObject["hlc"]!!.jsonPrimitive.content.matches(Regex("^\\d{13}-\\d{5}-.+$")))
    }

    @Test
    fun `副本行的字段正好是契约允许的（additionalProperties false）`() {
        assertEquals(schemaProps("replica-push.request.schema.json", "rec"), X3Payloads.recRow(rec).keys)
        assertEquals(schemaProps("replica-push.request.schema.json", "chunk"), X3Payloads.chunkRow(chunk).keys)
        assertEquals(schemaProps("replica-push.request.schema.json", "audit"), X3Payloads.auditRow(audit).keys)
        val rem = X3Payloads.reminderRec(LocalReminder("42", "给妈打电话", 1761523200000, "daily", "带上药", "active", 1761480000000, 1761480000500))
        assertEquals(schemaProps("replica-push.request.schema.json", "rec"), X3Payloads.recRow(rem).keys)
        assertEquals("rem:42", rem.id)
        assertEquals(1761480000500, rem.updatedAt)
    }

    @Test
    fun `审计摘要不含任何正文，工具名和规则名不合规的丢掉`() {
        val row = X3Payloads.auditRow(audit.copy(tools = listOf("reminder_create", "坏名字", "Bad"), masked = mapOf("cn_mobile" to 2, "x" to 1)))
        assertEquals(listOf("reminder_create"), row["tools"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(setOf("cn_mobile"), row["masked"]!!.jsonObject.keys)
        assertEquals(emptyList<String>(), sameShape(example("valid-replica-push.request--mixed.json")["ops"]!!.jsonArray[2].jsonObject["row"]!!, row))
    }

    @Test
    fun `备份密文、元数据、密钥托管载荷和契约示例结构一致`() {
        val meta = X3Payloads.backupMeta("AAECAwQFBgcICQoL", Instant.parse("2026-10-26T12:00:00Z"), 20480, "d".repeat(64), device)
        assertEquals(emptyList<String>(), sameShape(example("valid-backup-meta--basic.json"), meta))
        assertEquals(emptyList<String>(), sameShape(example("valid-backup-blob.request--basic.json"), X3Payloads.backupBlob(meta, "q83vASNFZ4mrze8BI0VniQ==")))
        assertEquals(emptyList<String>(), sameShape(example("valid-backup-key--basic.json"), X3Payloads.backupKey("A".repeat(43) + "=", Instant.parse("2026-10-26T12:00:00Z"))))
    }

    @Test
    fun `me 响应：示例里的能力协商字段手机读得出来`() {
        val c = example("valid-me.response--basic.json")["contracts"]!!.jsonObject
        assertTrue(c["replica"] != null && c["backup"] != null)
    }
}
