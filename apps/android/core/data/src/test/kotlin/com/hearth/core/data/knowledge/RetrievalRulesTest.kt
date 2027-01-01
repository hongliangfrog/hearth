package com.hearth.core.data.knowledge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class RetrievalRulesTest {
    private val today = LocalDate.of(2026, 10, 17)

    @Test fun `国庆指今年 10 月 1 到 7 日`() {
        val r = TimeExpr.parse("国庆我们去哪了", today)!!
        assertEquals(LocalDate.of(2026, 10, 1), r.from)
        assertEquals(LocalDate.of(2026, 10, 8), r.to)
    }

    @Test fun `认不出的时间说法返回 null`() {
        assertNull(TimeExpr.parse("你好吗", today))
    }

    @Test fun `摘取保留清单后半段并标注删节`() {
        val text = (listOf("无关开头 " + "x".repeat(300), "近期准备实践的动作：") + (1..6).map { "$it. 动作第${it}项 " + "y".repeat(40) } + listOf("尾部无关 " + "z".repeat(300))).joinToString("\n")
        val out = LocalTools.excerpt(text, Keywords.terms("近期准备实践的动作"), 600)
        assertTrue(out.contains("6. 动作第6项"))
        assertTrue(out.endsWith("（本段有删节）"))
        assertEquals(text.lines().joinToString("\n"), LocalTools.excerpt(text, emptyList(), 100_000))
    }

    @Test fun `关键词去虚词并产生二元组`() {
        val t = Keywords.terms("我们去哪里吃了火锅")
        assertTrue("火锅" in t)
        assertTrue("我们" !in t)
    }

    @Test fun `关键词打分 命中多的更高`() {
        val t = Keywords.terms("物业费 缴费")
        assertTrue(Keywords.score(t, "今天缴了物业费") > Keywords.score(t, "今天天气不错"))
        assertNotNull(t)
    }

    @org.junit.Test fun `表格只留和问题对得上的行，列举题不动`() {
        val t = listOf("| # | 发现 | 可执行点 |", "|---|---|---|", "| 1 | **纳瓦尔**：每天早上先想今天最重要的一件事 | 晨间固定动作 |",
            "| 2 | 碎片时间小动作重复练习（易筋经） | 间隙做 |", "| 3 | AI 产出速度大于消化速度 | 留出消化期 |")
        val q = "纳瓦尔的建议是什么，我打算怎么落地"
        val out = LocalTools.focusTable(t, Keywords.terms(q), q)
        org.junit.Assert.assertTrue(out.any { it.contains("纳瓦尔") })
        org.junit.Assert.assertTrue(out.none { it.contains("易筋经") || it.contains("消化期") })
        org.junit.Assert.assertTrue(out.last().contains("已略"))
        org.junit.Assert.assertEquals(t, LocalTools.focusTable(t, Keywords.terms("10月7日我有哪些发现"), "10月7日我有哪些发现"))
    }

    @Test fun semanticAnchorReplacesTail() {
        val top = listOf("a", "b", "c", "d", "e", "f", "g", "h")
        // 语义锚点 x 不在 RRF 前 8：替换最后一个非锚点段，其余顺序不动
        assertEquals(listOf("a", "b", "c", "d", "e", "f", "g", "x"), LocalKnowledge.semanticAnchors(top, listOf("a", "x"), 8))
        // 已经在里面：不动
        assertEquals(top, LocalKnowledge.semanticAnchors(top, listOf("c"), 8))
        // k 太小（不够放锚点之外的）：不动
        assertEquals(listOf("a", "b"), LocalKnowledge.semanticAnchors(listOf("a", "b"), listOf("x", "y", "z"), 2))
    }

    @Test fun `经过类问题按天分散、只收相关段、按日期排`() {
        val date = mapOf("a" to "2026-08-02", "b" to "2026-08-02", "c" to "2026-08-02", "d" to "2026-08-08", "e" to "2026-07-23", "f" to "2026-09-11", "g" to "2026-09-24")
        val matched = mapOf("a" to 3, "b" to 2, "c" to 2, "d" to 1, "e" to 0, "f" to 1, "g" to 0)
        val cos = mapOf("a" to 0.6, "b" to 0.55, "c" to 0.5, "d" to 0.5, "e" to 0.58, "f" to 0.44, "g" to 0.3)
        val out = LocalKnowledge.evolvePick(listOf("a", "b", "c", "d", "e", "f", "g"), { date.getValue(it) }, { matched.getValue(it) }, cos, 2)
        // c：同一天已有两段；f：cos 0.44 < 0.45；g：不相关。e 关键词没命中但 cos ≥ 0.55，收
        org.junit.Assert.assertEquals(listOf("e", "a", "b", "d"), out)
        org.junit.Assert.assertTrue(LocalKnowledge.EVOLVE.containsMatchIn("力量训练的量是怎么涨上来的"))
        org.junit.Assert.assertTrue(LocalKnowledge.EVOLVE.containsMatchIn("我打篮球都有哪几次记录"))
        org.junit.Assert.assertFalse(LocalKnowledge.EVOLVE.containsMatchIn("我去年体检查出什么问题了"))
    }
}
