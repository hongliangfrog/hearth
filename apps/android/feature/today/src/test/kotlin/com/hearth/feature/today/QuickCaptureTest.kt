package com.hearth.feature.today

import com.hearth.core.model.CaptureResult
import com.hearth.core.model.CapturedMatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickCaptureTest {
    @Test
    fun questionsGoToChat() {
        assertTrue(looksLikeQuestion("这周钱花哪了？"))
        assertTrue(looksLikeQuestion("明天有安排吗"))
        assertTrue(looksLikeQuestion("多少钱"))
        assertFalse(looksLikeQuestion("周五前交研学费 380"))
        assertFalse(looksLikeQuestion("给妈妈买降压药"))
    }

    @Test
    fun captureMessages() {
        assertEquals("记了一笔账", captureMessage(CaptureResult(kind = "payment")))
        assertEquals("收到，管家在整理：交研学费", captureMessage(CaptureResult("todo", CapturedMatter("m", "交研学费"))))
        assertEquals("收到，管家在整理", captureMessage(CaptureResult("todo")))
        // R003：一句话建提醒
        val time = com.hearth.core.ui.TimeFormat("Asia/Shanghai") { java.time.Instant.parse("2026-10-01T02:00:00Z") }
        assertEquals(
            "好的，明天 08:00 提醒你：交研学费",
            captureMessage(CaptureResult("reminder", CapturedMatter("r", "交研学费"), dueAt = "2026-10-02T00:00:00Z"), time),
        )
        assertEquals(
            "好的，提醒你：倒垃圾（每周）",
            captureMessage(CaptureResult("reminder", CapturedMatter("r", "倒垃圾"), repeat = "weekly")),
        )
    }
}
