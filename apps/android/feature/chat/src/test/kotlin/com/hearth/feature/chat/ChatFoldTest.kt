package com.hearth.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatFoldTest {
    @Test
    fun shortNeverFolds() {
        assertFalse(shouldFold("好的，已经记下了。", streaming = false))
    }

    @Test
    fun streamingNeverFolds() {
        assertFalse(shouldFold("字".repeat(2000), streaming = true))
    }

    @Test
    fun longTextFolds() {
        assertTrue(shouldFold("字".repeat(FOLD_MAX_CHARS + 1), streaming = false))
        assertFalse(shouldFold("字".repeat(FOLD_MAX_CHARS), streaming = false))
    }

    @Test
    fun manyLinesFold() {
        val text = (1..20).joinToString("\n") { "第$it 行" }
        assertTrue(shouldFold(text, streaming = false))
        val p = foldedPreview(text)
        assertTrue(p.lines().size <= FOLD_MAX_LINES)
        assertTrue(p.startsWith("第1 行"))
    }

    @Test
    fun previewNeverLongerThanLimit() {
        val text = (1..5).joinToString("\n") { "字".repeat(200) }
        assertTrue(foldedPreview(text).length <= FOLD_MAX_CHARS + 2)
    }

    @Test
    fun shortTextPreviewIsUnchanged() {
        assertEquals("你好\n再见", foldedPreview("你好\n再见"))
    }

    @Test
    fun previewAvoidsCuttingInsideTable() {
        val head = (1..9).joinToString("\n") { "说明$it" }
        val table = "| 通道 | 状态 |\n| --- | --- |\n| A | 未授权 |\n| B | 未授权 |\n| C | 不支持 |"
        val p = foldedPreview("$head\n$table\n结论")
        // 表格被截断在中间时，预览回退到表格之前
        assertFalse(p.contains("| A | 未授权 |") && !p.contains("| C | 不支持 |"))
    }

    @Test
    fun detectsTables() {
        assertTrue(hasTable("| a | b |\n| --- | --- |\n| 1 | 2 |"))
        assertFalse(hasTable("没有表格，只有 | 一个竖线"))
    }

    // ---------------- 已思考折叠条（需求 11.2、W7.1） ----------------

    @Test
    fun noToolMeansNoSummary() {
        assertEquals("", toolSummary(emptyList()))
    }

    @Test
    fun enginePrefixesAreStripped() {
        assertEquals(
            "查了日程、建了提醒",
            toolSummary(listOf("mcp__hearth__reminder_list", "mcp_hearth_reminder_create")),
        )
    }

    @Test
    fun repeatedCallsAreMerged() {
        assertEquals("建了提醒", toolSummary(listOf("reminder_create", "reminder_create", "hearth_reminder_create")))
    }

    @Test
    fun unknownToolsFallBackToPlainWords() {
        assertEquals("做了些整理", toolSummary(listOf("some_brand_new_tool")))
        assertEquals("用了手机", toolSummary(listOf("device_alarm_set")))
        // 认识的 + 不认识的：只显认识的那句，不撒谎
        assertEquals("建了提醒", toolSummary(listOf("reminder_create", "some_brand_new_tool")))
    }

    @Test
    fun longTailIsCountedNotListed() {
        val s = toolSummary(
            listOf(
                "reminder_create", "memory_save", "matter_create", "calendar_query", "weather_query", "web_fetch",
            ),
        )
        assertTrue(s.startsWith("建了提醒、记住了新东西、接下一件事、查了日历"))
        assertTrue(s.endsWith("等 6 项"))
    }
}
