package com.hearth.core.data.signals

import com.hearth.core.data.stream.HearthStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** 与服务端 packages/privacy/test/guard.test.ts 使用同一组样例（docs/LEAP.md L5.11）。 */
class PrivacyGuardTest {
    @Test
    fun `身份证号按校验位识别并打码`() {
        // 11010519491231002X 是 GB 11643 标准示例号码
        val r = PrivacyGuard.scrub("我的身份证是11010519491231002X，请核对")
        assertEquals("我的身份证是110*************2X，请核对", r.text)
        assertEquals(listOf("cn_id_card"), r.masked)
        // 校验位错误的 18 位数字不打码（订单号等）
        assertEquals("订单 110105194912310021", PrivacyGuard.scrubText("订单 110105194912310021"))
    }

    @Test
    fun `银行卡号按 Luhn 识别只保留末四位`() {
        assertTrue(PrivacyGuard.isValidLuhn("6222 0212 3456 7894"))
        assertEquals("卡号 ************7894 已绑定", PrivacyGuard.scrubText("卡号 6222 0212 3456 7894 已绑定"))
        assertFalse(PrivacyGuard.isValidLuhn("6222021234567890"))
    }

    @Test
    fun `密码与密钥赋值隐藏值`() {
        assertEquals("wifi 密码：[已隐藏]", PrivacyGuard.scrubText("wifi 密码：abc12345"))
        assertEquals("key [密钥已隐藏] end", PrivacyGuard.scrubText("key sk-abcdefghijklmnopqrstuvwx end"))
    }

    @Test
    fun `手机号和地址不在端侧打码`() {
        val text = "快递员 13812345678 已放到幸福路 88 号 3 栋"
        assertEquals(text, PrivacyGuard.scrubText(text))
    }

    @Test
    fun `重连退避指数增长且有上限`() {
        val fixed = object : Random() {
            override fun nextBits(bitCount: Int) = 0
            override fun nextDouble() = 0.5 // 抖动为 0
        }
        assertEquals(1_000L, HearthStream.backoffMs(1, fixed))
        assertEquals(2_000L, HearthStream.backoffMs(2, fixed))
        assertEquals(8_000L, HearthStream.backoffMs(4, fixed))
        assertEquals(300_000L, HearthStream.backoffMs(30, fixed))
    }
}
