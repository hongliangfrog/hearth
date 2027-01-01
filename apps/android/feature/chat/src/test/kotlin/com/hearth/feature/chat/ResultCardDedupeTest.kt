package com.hearth.feature.chat

import com.hearth.core.model.ActionCard
import com.hearth.core.model.ResultCardDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/*
 * 结果卡与动作卡的去重（需求 11.3、W8.4）。
 * 关键不变量：结果卡是主展示位，动作卡里同 id 的行被隐藏，但**下标必须保持原样**——
 * ViewModel 的撤销/确认状态是按原始下标回写的。
 */

class ResultCardDedupeTest {

    private fun done(title: String, kind: String = "reminder", undo: String? = null) =
        ResultCardDto.DoneItem(kind = kind, title = title, undo = undo)

    @Test
    fun sameUndoIdOnlyKeptOnceInsideCard() {
        val card = ResultCardDto(done = listOf(done("取快递", undo = "j1"), done("取快递", undo = "j1"), done("交水费", undo = "j2")))
        val out = dedupeDone(card, emptyList()).card
        assertEquals(listOf("j1", "j2"), out.done.map { it.undo })
    }

    @Test
    fun sameTitleWithoutUndoIsStillDeduped() {
        val card = ResultCardDto(done = listOf(done("记住了芒果过敏", kind = "memory"), done("记住了芒果过敏", kind = "memory")))
        assertEquals(1, dedupeDone(card, emptyList()).card.done.size)
    }

    @Test
    fun actionCardsOverlapIsReported() {
        val card = ResultCardDto(
            done = listOf(done("交物业费", undo = "j1")),
            decide = listOf(ResultCardDto.DecideItem(title = "要不要买花", pendingId = "p1")),
        )
        val actions = listOf(
            ActionCard(kind = "reminder", title = "交物业费", undo = "j1"),
            ActionCard(kind = "pending", title = "要不要买花", pendingId = "p1"),
            ActionCard(kind = "matter", title = "另一件事", undo = "j9"),
        )
        val res = dedupeDone(card, actions)
        assertEquals(setOf("u:j1", "p:p1"), res.hiddenActions)
        assertEquals(1, res.card.done.size)
        assertEquals(1, res.card.decide.size)
    }

    @Test
    fun keepVisibleActionsPreservesOriginalIndexes() {
        val actions = listOf(
            ActionCard(kind = "reminder", title = "A", undo = "j1"),
            ActionCard(kind = "matter", title = "B", undo = "j2"),
            ActionCard(kind = "pending", title = "C", pendingId = "p3"),
        )
        val visible = keepVisibleActions(actions, { actionKey(it) }, setOf("u:j1"))
        // 隐藏的是第 0 项；剩下的仍是原来的 1、2 号位
        assertEquals(listOf(1, 2), visible.map { it.first })
        assertEquals(listOf("B", "C"), visible.map { it.second.title })
    }

    @Test
    fun cardsWithoutKeyAreNeverHidden() {
        val actions = listOf(ActionCard(kind = "goal", title = "没有可操作键"))
        val visible = keepVisibleActions(actions, { actionKey(it) }, setOf("u:j1", "p:p1"))
        assertEquals(listOf(0), visible.map { it.first })
    }

    @Test
    fun renderRule() {
        assertFalse(shouldRender(null))
        assertFalse(shouldRender(ResultCardDto()))
        assertTrue(shouldRender(ResultCardDto(issues = listOf("没连上家里"))))
        assertTrue(shouldRender(ResultCardDto(next = listOf(ResultCardDto.NextItem(text = "周四复查")))))
    }

    @Test
    fun memoryRowTakesAtMostTwoTitles() {
        val actions = listOf(
            ActionCard(kind = "memory", title = "芒果过敏"),
            ActionCard(kind = "memory", title = "芒果过敏"),
            ActionCard(kind = "memory", title = "女儿周六钢琴课"),
            ActionCard(kind = "reminder", title = "不该出现的"),
        )
        val card = ResultCardDto(done = listOf(done("老婆不吃香菜", kind = "memory")))
        val row = memoryUpdates(actions, card)
        assertEquals(2, row.size)
        assertTrue(row.contains("芒果过敏"))
        assertFalse(row.contains("不该出现的"))
    }

    @Test
    fun memoryRowSurvivesWithoutCard() {
        assertEquals(emptyList<String>(), memoryUpdates(emptyList(), null))
        assertEquals(
            listOf("老婆不吃香菜"),
            memoryUpdates(emptyList(), ResultCardDto(done = listOf(done("老婆不吃香菜", kind = "memory")))),
        )
    }
}
