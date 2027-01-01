package com.hearth.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTableTest {
    private val sample = listOf(
        "| 邮箱通道 | 状态 |",
        "| --- | --- |",
        "| Microsoft 365 / Outlook | 未授权（auth_required） |",
        "| 网易 163 邮箱 | 未授权（auth_required） |",
        "| Apple Mail | 不支持 |",
        "",
        "后面的正文",
    )

    @Test
    fun parsesTheScreenshotTable() {
        val (t, used) = parseTableAt(sample, 0)!!
        assertEquals(listOf("邮箱通道", "状态"), t.header)
        assertEquals(3, t.rows.size)
        assertEquals("Apple Mail", t.rows[2][0])
        // 表头 + 分隔 + 3 行；空行和正文不被吞
        assertEquals(5, used)
    }

    @Test
    fun alignments() {
        val (t, _) = parseTableAt(listOf("| a | b | c |", "| :--- | :---: | ---: |", "| 1 | 2 | 3 |"), 0)!!
        assertEquals(listOf(MdTable.Align.Start, MdTable.Align.Center, MdTable.Align.End), t.aligns)
    }

    @Test
    fun shortRowsArePadded_longRowsTrimmed() {
        val (t, _) = parseTableAt(listOf("| a | b |", "| --- | --- |", "| 1 |", "| 1 | 2 | 3 |"), 0)!!
        assertEquals(listOf("1", ""), t.rows[0])
        assertEquals(listOf("1", "2"), t.rows[1])
    }

    @Test
    fun withoutSeparatorIsNotATable() {
        assertNull(parseTableAt(listOf("| a | b |", "| 1 | 2 |"), 0))
        assertNull(parseTableAt(listOf("这是一段带 | 竖线的话", "下一行"), 0))
    }

    @Test
    fun mismatchedColumnsIsNotATable() {
        assertNull(parseTableAt(listOf("| a | b |", "| --- | --- | --- |"), 0))
    }

    @Test
    fun escapedPipeStaysInCell() {
        assertEquals(listOf("a|b", "c"), splitRow("| a\\|b | c |"))
    }

    @Test
    fun separatorDetection() {
        assertTrue(isTableSeparator("| --- | --- |"))
        assertTrue(isTableSeparator("|:--:|--:|"))
        assertFalse(isTableSeparator("| a | b |"))
        assertFalse(isTableSeparator("- - -"))
        assertNotNull(parseTableAt(sample, 0))
    }
}
