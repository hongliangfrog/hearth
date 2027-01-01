package com.hearth.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DockLogicTest {
    @Test
    fun questionsGoToChat() {
        assertEquals(DockIntent.Ask, dockIntent("今天天气怎么样？"))
        assertEquals(DockIntent.Ask, dockIntent("物业费交了吗"))
        assertEquals(DockIntent.Ask, dockIntent("怎么办理居住证"))
    }

    @Test
    fun captures() {
        assertEquals(DockIntent.Capture, dockIntent("周五前交研学费 380"))
        assertEquals(DockIntent.Capture, dockIntent("明早 8 点提醒我带伞"))
        assertEquals(DockIntent.Capture, dockIntent(""))
    }

    @Test
    fun longResearchIsDelegated() {
        assertEquals(DockIntent.Delegate, dockIntent("帮我比较一下孩子暑假的三个夏令营，按价格和口碑排序"))
        // 太短的不后台办
        assertEquals(DockIntent.Capture, dockIntent("比较价格"))
    }

    @Test
    fun placeholderPrefersUrgent() {
        assertEquals("逾期的事要推到今晚吗？", dockPlaceholder(2, 3, 10))
        assertTrue(dockPlaceholder(0, 3, 10).contains("3"))
        assertTrue(dockPlaceholder(0, 0, 7).contains("今天"))
        assertTrue(dockPlaceholder(0, 0, 23).contains("明早"))
        assertTrue(dockPlaceholder(0, 0, 14).contains("交代"))
    }

    @Test
    fun unread() {
        assertFalse(hasUnread(0, 0))
        assertTrue(hasUnread(1, 0))
        assertNull(newMessageLabel(0, 0))
        assertEquals("待确认 · 2", newMessageLabel(2, 0))
        assertEquals("新消息", newMessageLabel(0, 1))
        assertEquals("新消息 · 3", newMessageLabel(2, 1))
    }
}
