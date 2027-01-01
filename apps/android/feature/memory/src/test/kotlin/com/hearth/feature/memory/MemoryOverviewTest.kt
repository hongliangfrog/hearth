package com.hearth.feature.memory

import com.hearth.core.model.Memory
import com.hearth.core.model.Visibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryOverviewTest {
    private fun m(id: String, content: String, at: String, tags: List<String> = emptyList(), v: Visibility = Visibility.Private) =
        Memory(id = id, content = content, tags = tags, createdAt = at, updatedAt = at, visibility = v)

    @Test
    fun foldersSortedByCountThenOrder() {
        val list = listOf(
            m("1", "老婆对芒果过敏", "2026-10-01T00:00:00Z"),
            m("2", "孩子在三年级", "2026-10-02T00:00:00Z"),
            m("3", "孩子的班主任姓王", "2026-10-03T00:00:00Z"),
            m("4", "物业电话 123", "2026-10-04T00:00:00Z"),
        )
        val folders = memoryFolders(list)
        // 过敏 → 健康(1)，孩子(2)，居家(1)
        assertEquals("孩子", folders.first().name)
        assertEquals(2, folders.first().count)
        assertEquals("孩子的班主任姓王", folders.first().sample)
        assertTrue(folders.none { it.count == 0 })
    }

    @Test
    fun emptySummaryInvites() {
        val s = knowledgeSummary("frog", emptyList())
        assertEquals("我对frog的了解", s.title)
        assertEquals(0, s.count)
        assertNull(s.updatedAt)
        assertTrue(s.text.contains("请记住"))
    }

    @Test
    fun defaultOwnerNameReadsAsYou() {
        assertEquals("我对你的了解", knowledgeSummary("我", emptyList()).title)
        assertEquals("我对你的了解", knowledgeSummary(" ", emptyList()).title)
    }

    @Test
    fun greetingsAndDuplicatesStayOutOfSummary() {
        val list = listOf(
            m("1", "hi", "2026-10-05T00:00:00Z"),
            m("2", "hello", "2026-10-04T00:00:00Z"),
            m("3", "好的。", "2026-10-03T00:00:00Z"),
            m("4", "不吃辣", "2026-10-02T00:00:00Z"),
            m("5", "不吃辣。", "2026-10-01T00:00:00Z"),
        )
        val s = knowledgeSummary("frog", list)
        assertEquals("不吃辣。", s.text)
        assertEquals("2026-10-02T00:00:00Z", s.updatedAt)
        assertEquals(5, s.count)
        // 全是寒暄时给邀请语，不拼一串 hi
        assertTrue(knowledgeSummary("frog", list.take(3)).text.contains("请记住"))
    }

    @Test
    fun informativeRules() {
        assertTrue(isInformative("不吃辣"))
        assertTrue(isInformative("Wi-Fi 密码在冰箱上"))
        assertTrue(!isInformative("hello!"))
        assertTrue(!isInformative("嗯嗯嗯"))
        assertTrue(!isInformative("ok"))
        assertTrue(!isInformative("testing"))
    }

    @Test
    fun summaryJoinsRecentFirstAndTruncates() {
        val list = listOf(
            m("1", "喜欢喝美式", "2026-09-01T00:00:00Z"),
            m("2", "周三晚上要接孩子。", "2026-10-02T00:00:00Z"),
        )
        val s = knowledgeSummary("frog", list)
        assertEquals("周三晚上要接孩子；喜欢喝美式。", s.text)
        assertEquals("2026-10-02T00:00:00Z", s.updatedAt)

        val long = (1..30).map { m("$it", "这是一条比较长的记忆内容编号$it", "2026-10-0${it % 9 + 1}T00:00:00Z") }
        val t = knowledgeSummary("frog", long, maxChars = 60).text
        assertTrue(t.length <= 62)
        assertTrue(t.endsWith("……"))
    }

    @Test
    fun counts() {
        assertEquals(1, sharedCount(listOf(m("1", "a", "x", v = Visibility.Household), m("2", "b", "x"))))
        assertEquals("空", folderCountText(0))
        assertEquals("3 项", folderCountText(3))
    }
}
