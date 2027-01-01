package com.hearth.core.data.knowledge

import org.junit.Assert.assertEquals
import org.junit.Test

class ReminderMatchTest {
    private val items = listOf("ab12cd34-0000" to "给妈妈打电话", "ef56ab78-0000" to "交物业费", "99aa0000-0000" to "给爸爸打电话")

    @Test fun byId() = assertEquals(ReminderMatch.Result.One("ab12cd34-0000"), ReminderMatch.pick(items, "ab12cd34"))
    @Test fun byTitle() = assertEquals(ReminderMatch.Result.One("ef56ab78-0000"), ReminderMatch.pick(items, "物业费"))
    @Test fun byLooseTitle() = assertEquals(ReminderMatch.Result.One("ab12cd34-0000"), ReminderMatch.pick(items, "明早给妈妈打电话那个提醒"))
    @Test fun manyDoNotDelete() = assertEquals(ReminderMatch.Result.Many(listOf("ab12cd34-0000", "99aa0000-0000")), ReminderMatch.pick(items, "打电话"))
    @Test fun none() = assertEquals(ReminderMatch.Result.None, ReminderMatch.pick(items, "取快递"))
    @Test fun blank() = assertEquals(ReminderMatch.Result.None, ReminderMatch.pick(items, "  "))

    private val matters = listOf("a1b2c3d4-x" to "取快递：菜鸟驿站，取件码 8-3-2046", "c3d4e5f6-x" to "交物业费 860 元", "e5f6a7b8-x" to "预约体检")
    @Test fun matterByLooseWords() {
        assertEquals(ReminderMatch.Result.One("a1b2c3d4-x"), ReminderMatch.pick(matters, "快递已经取了"))
        assertEquals(ReminderMatch.Result.One("c3d4e5f6-x"), ReminderMatch.pick(matters, "物业费交完了"))
        assertEquals(ReminderMatch.Result.One("c3d4e5f6-x"), ReminderMatch.pick(matters, "c3d4e5f6"))
        assertEquals(ReminderMatch.Result.None, ReminderMatch.pick(matters, "")) // 空 id 不能命中第一件
        assertEquals(ReminderMatch.Result.One("e5f6a7b8-x"), ReminderMatch.pick(matters, "体检约好了"))
    }
}
