package com.hearth.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R06 B-6：卡片 DTO 解析对拍。正例（contracts/cards/examples 下非 invalid- 开头的 json）必须全部解析成功
 * 且 headline 非空、块与按钮按类型/种别落地；反例（invalid- 开头）只要求「不崩」——校验与拒绝是服务端的事。
 *
 * 工作目录用 Gradle 单测默认的模块目录（core/model），examples 在仓库根 contracts 目录下，
 * 相对路径上溯四级到 contracts 下的 cards/examples；找不到就把 user.dir 打出来定位。
 */
class CardParseTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun examplesDir(): File {
        val abs = File("../../../../contracts/cards/examples").absoluteFile
        assertTrue("找不到样例目录：cwd=${File(".").absolutePath} 解析到 ${abs.path}", abs.isDirectory)
        return abs
    }

    private fun parseFile(f: File): JsonObject? = json.parseToJsonElement(f.readText()) as? JsonObject

    @Test
    fun positivesAllParseAndKeepStructure() {
        val dir = examplesDir()
        val positives = dir.listFiles { f -> f.extension == "json" && !f.name.startsWith("invalid-") }
            ?.sortedBy { it.name }
            .orEmpty()
        assertTrue("正例目录为空", positives.isNotEmpty())
        for (f in positives) {
            val card = CardParser.parseCard(parseFile(f))
            assertNotNull("正例应解析成功：${f.name}", card)
            if (card == null) continue
            assertTrue("headline 应非空：${f.name}", card.headline.isNotBlank())
            assertTrue("正例应至少一个块：${f.name}", card.blocks.isNotEmpty())
            assertTrue("正例应至少一个按钮：${f.name}", card.actions.isNotEmpty())
        }
    }

    @Test
    fun negativesDoNotCrash() {
        val dir = examplesDir()
        val negatives = dir.listFiles { f -> f.name.startsWith("invalid-") }?.sortedBy { it.name }.orEmpty()
        assertTrue("反例目录为空", negatives.isNotEmpty())
        for (f in negatives) {
            // 不抛异常即为通过；解出 null 或残缺对象都允许
            CardParser.parseCard(parseFile(f))
        }
    }

    @Test
    fun dispatchesBlocksAndActionsByType() {
        val card = CardParser.parseCard(parseFile(File(examplesDir(), "multi-block-chat.json")))
        assertNotNull(card)
        if (card == null) return
        assertTrue(card.blocks[0] is CardBlockDto.Rows)
        assertTrue(card.blocks.any { it is CardBlockDto.Metrics })
        assertTrue(card.blocks.any { it is CardBlockDto.Note })
        assertTrue(card.actions.any { it.doIt is CardActionDoDto.Deep })
        assertTrue(card.actions.any { it.doIt is CardActionDoDto.Ask })
        val rows = card.blocks.filterIsInstance<CardBlockDto.Rows>().first().rows
        assertNotNull(rows.first().chip)
    }

    @Test
    fun skipsUnknownBlockTypeAndActionKind() {
        val obj = json.parseToJsonElement(
            """
            {
              "id": "crd_x", "topic": "t", "headline": "h",
              "tag": {"period": "today", "label": "今天", "icon": "clock"},
              "blocks": [{"type": "rows", "rows": [{"label": "a", "text": "b"}]}, {"type": "mystery", "x": 1}],
              "actions": [{"label": "问", "style": "primary", "do": {"kind": "ask", "prompt": "p"}},
                          {"label": "怪", "style": "secondary", "do": {"kind": "teleport"}}]
            }
            """.trimIndent(),
        ) as JsonObject
        val card = CardParser.parseCard(obj)
        assertNotNull(card)
        if (card == null) return
        assertEquals(1, card.blocks.size) // mystery 被跳过
        assertEquals(1, card.actions.size) // teleport 被跳过
    }
}
