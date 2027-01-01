package com.hearth.feature.chat

import com.hearth.core.model.ResultCardDto
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/*
 * 结果卡解析（需求 11.3、W8.1）：契约「只增不改」，所以 App 侧必须能容忍
 * 服务端少给字段、给 null、给未来新增的未知字段。
 * Json 配置与 core/network 的 NetworkModule 保持一致。
 */

private val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
    encodeDefaults = true
}

class ResultCardParseTest {

    @Test
    fun fullCardParses() {
        val card = json.decodeFromString(
            ResultCardDto.serializer(),
            """
            {"v":1,
             "done":[{"kind":"reminder","title":"交物业费","subtitle":"明天 09:00","undo":"j1"}],
             "decide":[{"title":"要不要顺路取快递","pendingId":"p1","options":["好","不用"]}],
             "next":[{"text":"周四复查血压","at":"2026-10-15T01:00:00Z"}],
             "issues":["没能确认写入日历"]}
            """.trimIndent(),
        )
        assertEquals("交物业费", card.done[0].title)
        assertEquals("j1", card.done[0].undo)
        assertEquals("p1", card.decide[0].pendingId)
        assertEquals(listOf("好", "不用"), card.decide[0].options)
        assertEquals("2026-10-15T01:00:00Z", card.next[0].at)
        assertEquals(1, card.issues.size)
        assertTrue(!card.isEmpty)
    }

    @Test
    fun missingFieldsFallBackToDefaults() {
        val card = json.decodeFromString(ResultCardDto.serializer(), """{"done":[{"kind":"memory","title":"老婆对芒果过敏"}]}""")
        assertEquals(1, card.done.size)
        assertNull(card.done[0].undo)
        assertNull(card.done[0].subtitle)
        assertTrue(card.decide.isEmpty())
        assertTrue(card.next.isEmpty())
        assertTrue(card.issues.isEmpty())
        // 只有 done 也算有内容
        assertTrue(!card.isEmpty)
    }

    @Test
    fun unknownFieldsAreIgnored() {
        val card = json.decodeFromString(
            ResultCardDto.serializer(),
            """{"v":2,"future":"x","done":[{"kind":"matter","title":"续费","hint":"新字段"}],"unknown":[{"a":1}]}""",
        )
        assertEquals(2, card.v)
        assertEquals("续费", card.done[0].title)
    }

    @Test
    fun emptyObjectIsAnEmptyCard() {
        val card = json.decodeFromString(ResultCardDto.serializer(), "{}")
        assertTrue(card.isEmpty)
        // 空卡不渲染，但 issues 单独存在时仍要显示（如实说明没做成的事）
        assertTrue(json.decodeFromString(ResultCardDto.serializer(), """{"issues":["没连上家里"]}""").isEmpty.not())
    }

    @Test
    fun nullValuesCoerceToDefaults() {
        val card = json.decodeFromString(
            ResultCardDto.serializer(),
            """{"done":null,"decide":null,"next":null,"issues":null,"v":null}""",
        )
        assertTrue(card.isEmpty)
    }

    @Test
    fun decideItemWithoutHandlesHasNoKey() {
        val card = json.decodeFromString(
            ResultCardDto.serializer(),
            """{"decide":[{"title":"只有标题"}]}""",
        )
        assertNull(decideKey(card.decide[0]))
        assertEquals("p:p9", decideKey(ResultCardDto.DecideItem(pendingId = "p9")))
        assertEquals("m:m9", decideKey(ResultCardDto.DecideItem(matterId = "m9")))
    }
}
