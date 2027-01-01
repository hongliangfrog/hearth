package com.hearth.feature.butler

import com.hearth.core.network.Review
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class AgentHomeTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun rev(id: String, kind: String, at: String, title: String = "标题$id", body: String = "正文$id") =
        Review(id = id, kind = kind, title = title, body = body, createdAt = at)

    @Test
    fun companion() {
        assertEquals("从2026年9月25日起陪伴 frog", companionLine(LocalDate.of(2026, 9, 25), "frog"))
        assertEquals("刚刚认识 frog", companionLine(null, "frog"))
        // 走查：本机默认主人名是「我」，不能写成「起陪伴 我」
        assertEquals("从2026年10月28日起陪伴你", companionLine(LocalDate.of(2026, 10, 28), "我"))
        assertEquals("刚刚认识你", companionLine(null, " "))
        assertEquals("从2026年9月25日起陪伴小明", companionLine(LocalDate.of(2026, 9, 25), "小明"))
        assertEquals(1, companionDays(LocalDate.of(2026, 9, 25), LocalDate.of(2026, 9, 25)))
        assertEquals(13, companionDays(LocalDate.of(2026, 9, 25), LocalDate.of(2026, 10, 7)))
        assertEquals(0, companionDays(null, LocalDate.now()))
    }

    @Test
    fun summaryStripsMarkdown() {
        assertEquals("今天只有一件事", plainSummary("## 今天只有一件事\n\n后面还有", 90))
        assertEquals("早上和晚上各推了一条简报", plainSummary("- **早上和晚上**各推了一条简报", 90).replace("早上和晚上", "早上和晚上"))
        assertEquals("去看看", plainSummary("[去看看](http://x.y)", 90))
        assertEquals("", plainSummary("", 90))
        assertTrue(plainSummary("很长".repeat(100), 20).endsWith("……"))
    }

    @Test
    fun cardsDateBoxAndOrder() {
        val cards = diaryCards(
            listOf(
                rev("a", "daily", "2026-10-05T04:00:00Z"), // 周一 5 日
                rev("b", "weekly", "2026-10-04T04:00:00Z"), // 周日 4 日
                rev("c", "matter", "2026-10-06T04:00:00Z"),
            ),
            zone,
        )
        assertEquals(3, cards.size)
        // 日记（每日 / 每周）优先入选，最终按日期倒序
        assertEquals(listOf("c", "a", "b"), cards.map { it.id })
        val a = cards.first { it.id == "a" }
        assertEquals("周一", a.weekday)
        assertEquals(5, a.day)
        assertEquals("周日", cards.first { it.id == "b" }.weekday)
    }

    @Test
    fun limitKeepsDiaryKindsFirst() {
        val many = (1..6).map { rev("m$it", "matter", "2026-10-0${it}T04:00:00Z") } +
            listOf(rev("d1", "daily", "2026-09-01T04:00:00Z"))
        val cards = diaryCards(many, zone, limit = 3)
        assertEquals(3, cards.size)
        assertTrue(cards.any { it.id == "d1" })
    }

    @Test
    fun names() {
        assertEquals("Hearth", assistantDisplayName("  "))
        assertEquals("小芽", assistantDisplayName(" 小芽 "))
        assertEquals("温暖", styleLabel("warm"))
        assertEquals("简约", styleLabel("other"))
    }
}
