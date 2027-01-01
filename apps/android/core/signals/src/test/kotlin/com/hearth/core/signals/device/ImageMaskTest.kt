package com.hearth.core.signals.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** E2b-07 打码判定：与服务端 packages/core/src/tier.ts 同口径，纯函数单测。 */
class ImageMaskTest {
    private fun block(text: String) = OcrBlock(text, 10, 20, 210, 44)

    @Test
    fun longNumbersHit() {
        assertTrue(ImageMask.isSensitive("卡号 6222021234567890123"))   // 19 位
        assertTrue(ImageMask.isSensitive("6217000012345678"))            // 16 位
        assertTrue(ImageMask.isSensitive("身份证号 110101199003074521")) // 18 位（17+数字）
        assertTrue(ImageMask.isSensitive("尾号校验 1234567890123456"))
    }

    @Test
    fun idWithXHits() {
        assertTrue(ImageMask.isSensitive("11010119900307452X"))
    }

    @Test
    fun sensitiveWordsHit() {
        for (w in listOf("验证码", "校验码", "动态码", "支付密码")) {
            assertTrue(w, ImageMask.isSensitive("$w 8888"))
        }
    }

    @Test
    fun normalTextSurvives() {
        // 反例：短数字、日期、金额不能误伤
        assertFalse(ImageMask.isSensitive("今天 128.5 元"))
        assertFalse(ImageMask.isSensitive("2026-10-11 15:30 提醒"))
        assertFalse(ImageMask.isSensitive("12345678901234")) // 14 位，不达线
        assertFalse(ImageMask.isSensitive("订单已完成，感谢光临"))
    }

    @Test
    fun regionsOnlyReturnHits() {
        val blocks = listOf(block("订单号 20261011"), block("6222021234567890"), block("支付密码修改成功"))
        val regions = ImageMask.maskRegions(blocks)
        assertEquals(2, regions.size)
        assertEquals("6222021234567890", regions[0].text)
        assertEquals("支付密码修改成功", regions[1].text)
    }
}
