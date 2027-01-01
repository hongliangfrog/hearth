package com.hearth.core.data

import com.hearth.core.data.signals.SignalFilter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalFilterTest {
    @Test
    fun `验证码永远丢弃`() {
        assertFalse(SignalFilter.acceptSms("1069012345", "【招商银行】您的验证码为 482913，5分钟内有效"))
        assertFalse(SignalFilter.acceptNotification("cmb.pb", "动态密码 123456，请勿泄露"))
        assertFalse(SignalFilter.acceptSms("95588", "Your verification code is 889900"))
    }

    @Test
    fun `服务类短信采集，个人短信不采集`() {
        assertTrue(SignalFilter.acceptSms("1069012345", "【菜鸟驿站】您的包裹已到站，取件码 3-2-1045"))
        assertTrue(SignalFilter.acceptSms("95555", "您尾号5678的信用卡本期账单 1,234.56 元，还款日 10月08日"))
        assertFalse(SignalFilter.acceptSms("+8613800001111", "今晚回家吃饭吗"))
    }

    @Test
    fun `聊天类 App 不采集，白名单 App 采集`() {
        assertFalse(SignalFilter.acceptNotification("com.tencent.mm", "【工商银行】消费 45.80 元"))
        // 微信只收微信支付自己的交易通知
        assertTrue(SignalFilter.acceptNotification("com.tencent.mm", "微信支付 微信支付凭证 ¥25.00 美团外卖"))
        assertTrue(SignalFilter.acceptNotification("com.tencent.mm", "微信收款助手 收款到账¥35.00"))
        assertFalse(SignalFilter.acceptNotification("com.tencent.mm", "张三 收款到账 ¥35.00 你看下"))
        assertFalse(SignalFilter.acceptNotification("com.tencent.mm", "微信支付 支付验证码 123456"))
        assertTrue(SignalFilter.acceptNotification("com.icbc", "您尾号5678卡消费人民币45.80元"))
        assertFalse(SignalFilter.acceptNotification("com.example.game", "体力已恢复"))
        assertTrue(SignalFilter.acceptNotification("com.example.school", "明天家长会", extraAllowed = setOf("com.example.school")))
    }
}
