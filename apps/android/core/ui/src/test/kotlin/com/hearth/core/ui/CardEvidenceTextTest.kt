package com.hearth.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CardEvidenceTextTest {
    @Test fun emptyShowsNothing() {
        assertNull(CardEvidenceText.line(emptyList()))
        assertNull(CardEvidenceText.line(listOf(" ", "")))
    }

    @Test fun dedupesAndCapsAtThree() {
        assertEquals("出处：账本；事项；提醒", CardEvidenceText.line(listOf("账本", "账本", " 事项 ", "提醒", "日记")))
    }
}
