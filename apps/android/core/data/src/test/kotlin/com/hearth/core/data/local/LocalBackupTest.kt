package com.hearth.core.data.local

import com.hearth.core.data.knowledge.Chunk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** V3 6.1：备份文件能识别、记录与资料能原样读回（字段不丢）。 */
class LocalBackupTest {
    @Test fun recognizesBackup() {
        assertTrue(LocalBackup.isBackup(buildJsonObject { put("exportedAt", "2026-10-18T00:00:00Z"); put("records", buildJsonArray {}) }))
        assertTrue(LocalBackup.isBackup(buildJsonObject { put("exportedAt", "x"); put("notes", buildJsonArray {}) })) // 旧版导出
        assertFalse(LocalBackup.isBackup(buildJsonObject { put("records", buildJsonArray {}) }))
        assertFalse(LocalBackup.isBackup(null))
    }

    @Test fun recordRoundTrip() {
        val o = Json.parseToJsonElement(
            """{"id":"f1","kind":"fact","status":"active","title":"护照","body":"","due":1900000000000,"amountCents":null,"source":"owner",
               "data":{"factKind":"证件"},"sourceRef":"你告诉管家的","dedupe":"fact:证件:护照","createdAt":1,"updatedAt":2}""",
        ) as JsonObject
        val r = LocalBackup.recOf(o)!!
        assertEquals("fact", r.kind); assertEquals(1_900_000_000_000L, r.dueMillis); assertNull(r.amountCents)
        assertEquals("fact:证件:护照", r.dedupe); assertEquals("你告诉管家的", r.sourceRef); assertEquals(2L, r.updatedAt)
        assertEquals("证件", (r.data["factKind"] as JsonPrimitive).content)
        assertNull(LocalBackup.recOf(buildJsonObject { put("id", "x") }))
    }

    @Test fun chunkRoundTrip() {
        val c = Chunk("j1", "journal", "日记", "2025-10-18", "private", "去公园", 123)
        assertEquals(c, LocalBackup.chunkOf(LocalBackup.chunkJson(c)))
        assertEquals(LocalBackup.reminderKey("交物业费", 120_000), LocalBackup.reminderKey("交物业费", 179_999))
    }
}
