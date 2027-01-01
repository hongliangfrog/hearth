package com.hearth.core.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeakerTextTest {
    @Test
    fun stripsMarkdown() {
        val md = "## 明天\n- **08:00 交研学费 ¥380**\n- 取快递（[菜鸟](https://x.y)）"
        assertEquals("明天\n08:00 交研学费 人民币380\n取快递（菜鸟）", plainForSpeech(md))
    }

    @Test
    fun dropsCodeBlocks() {
        assertEquals("看这里", plainForSpeech("看这里\n```\nrm -rf /\n```"))
    }

    @Test
    fun chunksLongTextBySentence() {
        val text = "第一句。第二句。第三句。"
        assertEquals(listOf("第一句。", "第二句。", "第三句。"), text.chunkedBySentence(5))
        assertEquals(listOf(text), text.chunkedBySentence(100))
    }
}
