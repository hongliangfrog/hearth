package com.hearth.core.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ToolPresentationsTest {
    @Test
    fun `识别不同引擎的工具名前缀`() {
        val expected = ToolPresentations.of("memory_save")
        assertEquals(expected, ToolPresentations.of("mcp__hearth__memory_save")) // DeepSeek Harness
        assertEquals(expected, ToolPresentations.of("mcp_hearth_memory_save")) // Hermes
    }

    @Test
    fun `未注册的工具使用通用样式`() {
        assertEquals("处理完成", ToolPresentations.of("some_new_tool").done)
    }
}
