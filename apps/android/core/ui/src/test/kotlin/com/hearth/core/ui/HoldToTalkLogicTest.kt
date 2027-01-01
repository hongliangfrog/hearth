package com.hearth.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 按住说话的判定（需求 11.5、W7.3）：纯函数，不依赖 Compose。 */
class HoldToTalkLogicTest {

    @Test
    fun quickTapIsNotSpeech() {
        assertEquals(HoldOutcome.Tap, classifyHold(pressedMs = 80, dragUpPx = 0f, stolen = false, started = false))
    }

    @Test
    fun holdStartsAndSends() {
        assertEquals(HoldOutcome.Send, classifyHold(pressedMs = 900, dragUpPx = 4f, stolen = false, started = true))
    }

    @Test
    fun neverStartedMeansTapEvenIfLong() {
        // 起不来识别（没服务）时不假装“说完了”
        assertEquals(HoldOutcome.Tap, classifyHold(pressedMs = 1200, dragUpPx = 0f, stolen = false, started = false))
    }

    @Test
    fun swipeUpPastLineCancels() {
        assertFalse(isCancelArmed(60f))
        assertTrue(isCancelArmed(120f))
        assertEquals(HoldOutcome.Cancel, classifyHold(pressedMs = 900, dragUpPx = 120f, stolen = false, started = true))
        // 没越过取消线的下滑（往下滑）不算取消
        assertEquals(HoldOutcome.Send, classifyHold(pressedMs = 900, dragUpPx = -40f, stolen = false, started = true))
    }

    @Test
    fun exactlyOnTheLineIsNotArmed() {
        assertFalse(isCancelArmed(CANCEL_DRAG_DP))
        assertTrue(isCancelArmed(CANCEL_DRAG_DP + 0.5f))
    }

    @Test
    fun stolenGestureCancelsWhenStarted() {
        assertEquals(HoldOutcome.Cancel, classifyHold(pressedMs = 900, dragUpPx = 0f, stolen = true, started = true))
        // 还没起识别就被抢走：当成普通点击
        assertEquals(HoldOutcome.Tap, classifyHold(pressedMs = 900, dragUpPx = 0f, stolen = true, started = false))
    }

    @Test
    fun holdThresholdIsTheDefault() {
        assertEquals(HoldOutcome.Tap, classifyHold(pressedMs = HOLD_MIN_MS - 1, dragUpPx = 0f, stolen = false, started = true))
        assertEquals(HoldOutcome.Send, classifyHold(pressedMs = HOLD_MIN_MS, dragUpPx = 0f, stolen = false, started = true))
    }

    @Test
    fun errorCodesAreHuman() {
        assertTrue(speechErrorText(SPEECH_ERROR_NO_MATCH).contains("没听清"))
        assertTrue(speechErrorText(SPEECH_ERROR_NETWORK).contains("网络"))
        assertTrue(speechErrorText(SPEECH_ERROR_NO_PERMISSION).contains("麦克风"))
        // 未知码也要有话说，不能空串
        assertTrue(speechErrorText(999).isNotEmpty())
    }
}
