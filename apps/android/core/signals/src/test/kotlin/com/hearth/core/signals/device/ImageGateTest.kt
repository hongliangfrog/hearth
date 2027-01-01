package com.hearth.core.signals.device

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** E2b-06 初筛规则 + E2b-11 参数钳位：纯函数单测。 */
class ImageGateTest {
    @Test
    fun enoughTextUploads() {
        assertTrue(ImageGate.shouldUpload(20, emptySet()))
        assertTrue(ImageGate.shouldUpload(25, setOf("Person"))) // 文字足够时人像标签不拦（如合影里的证件照翻拍）
    }

    @Test
    fun documentLabelsUpload() {
        for (label in listOf("Document", "Paper", "Receipt", "Screenshot")) {
            assertTrue(label, ImageGate.shouldUpload(0, setOf(label)))
        }
    }

    @Test
    fun personPhotoBlocked() {
        assertFalse(ImageGate.shouldUpload(0, setOf("Person")))
        assertFalse(ImageGate.shouldUpload(19, setOf("Selfie", "Smile")))
        assertFalse(ImageGate.shouldUpload(5, setOf("Face")))
    }

    @Test
    fun uncertainBlocked() {
        // 反例：文字不够、标签不命中 → 宁可不传
        assertFalse(ImageGate.shouldUpload(19, emptySet()))
        assertFalse(ImageGate.shouldUpload(3, setOf("Cat", "Tree")))
    }

    @Test
    fun analyzeLimitsClamp() {
        assertTrue(MediaCapability.analyzeLimits(null, null) == (3 to 5))
        assertTrue(MediaCapability.analyzeLimits(0, 99) == (1 to 5))
        assertTrue(MediaCapability.analyzeLimits(365, -1) == (30 to 1))
        assertTrue(MediaCapability.analyzeLimits(7, 2) == (7 to 2))
    }
}
