package com.hearth.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** V3 3.7：八种新内容块能解析；缺关键字段、数值不合法、未知类型都跳过不崩，旧块不受影响。 */
class RichBlockParseTest {
    private fun card(blocks: String) = CardParser.parseCard(Json.parseToJsonElement("""{"id":"c","headline":"h","blocks":[$blocks]}""") as JsonObject)!!

    @Test fun parsesAllEight() {
        val c = card(
            """
            {"type":"progress","caption":"计划","value":2,"target":5,"unit":"步"},
            {"type":"trend","caption":"花销","points":[1,2,3.5],"labels":["10月1日","10月3日"],"unit":"元","style":"bar"},
            {"type":"countdown","title":"护照","days":-3,"at":"2026-10-15"},
            {"type":"checklist","items":[{"text":"泳镜","done":true},{"text":"泳帽"}]},
            {"type":"timeline","items":[{"time":"09:00","title":"开会","state":"past"},{"time":"14:00","title":"取快递"}]},
            {"type":"memory","date":"2025年10月18日","text":"去公园","source":"日记"},
            {"type":"thumb","uri":"content://media/1","caption":"单据"},
            {"type":"compare","caption":"花销","left":{"label":"本月","value":"¥500"},"right":{"label":"上月","value":"¥200"},"delta":"多 300 元","direction":"up"}
            """,
        )
        assertEquals(8, c.blocks.size)
        val p = c.blocks[0] as CardBlockDto.Progress
        assertEquals(2.0, p.value, 0.0)
        assertEquals("bar", (c.blocks[1] as CardBlockDto.Trend).style)
        assertEquals(-3, (c.blocks[2] as CardBlockDto.Countdown).days)
        assertEquals(listOf(true, false), (c.blocks[3] as CardBlockDto.Checklist).items.map { it.done })
        assertEquals("next", (c.blocks[4] as CardBlockDto.Timeline).items[1].state)
        assertTrue(c.blocks[5] is CardBlockDto.Memory)
        assertTrue(c.blocks[6] is CardBlockDto.Thumb)
        assertEquals("up", (c.blocks[7] as CardBlockDto.Compare).direction)
    }

    @Test fun skipsBadData() {
        val c = card(
            """
            {"type":"progress","value":2,"target":0},
            {"type":"progress","value":"abc","target":5},
            {"type":"trend","points":[1]},
            {"type":"countdown","days":3},
            {"type":"checklist","items":[]},
            {"type":"timeline","items":[{"time":"9:00"}]},
            {"type":"memory","text":"  "},
            {"type":"thumb","uri":"http://evil/x.png"},
            {"type":"compare","left":{"label":"a"},"right":{"label":"b","value":"1"}},
            {"type":"hologram","x":1},
            {"type":"note","text":"旧块照常"}
            """,
        )
        assertEquals(1, c.blocks.size)
        assertTrue(c.blocks.single() is CardBlockDto.Note)
    }

    @Test fun trendKeepsLast30Points() {
        val pts = (1..45).joinToString(",")
        val t = card("""{"type":"trend","points":[$pts]}""").blocks.single() as CardBlockDto.Trend
        assertEquals(30, t.points.size)
        assertEquals(45.0, t.points.last(), 0.0)
    }
}
