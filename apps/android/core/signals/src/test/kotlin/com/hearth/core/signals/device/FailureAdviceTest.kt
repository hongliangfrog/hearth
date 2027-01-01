package com.hearth.core.signals.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 失败文案（R05 W9.3 / 需求 10.4）：任何一步没做成，回给管家的都必须带「替代办法」。 */
class FailureAdviceTest {

    private val mark = "替代办法："

    @Test
    fun `超时是最常见的一种，必须单独认`() {
        assertEquals(FailureAdvice.TIMEOUT_MS, 30_000L)
        val text = FailureAdvice.timeout("draft", "sms")
        assertTrue(text.contains("30 秒没做完"))
        assertTrue(text.contains(mark))
        assertTrue(text.contains("别重复调用"))
    }

    @Test
    fun `缺权限指向权限中心`() {
        val text = FailureAdvice.advise("「短信」缺少系统权限", "sms", "search")
        assertTrue(text.contains("权限中心"))
        assertTrue(text.startsWith("「sms·search」没做成"))
    }

    @Test
    fun `各类失败都有对应的下一步`() {
        val cases = listOf(
            "手机上没有能处理的 App" to "让主人在手机上自己打开",
            "「支付宝」不在可信域名清单里" to "交给主人",
            "暂时拿不到位置（定位关闭或很久没有定位）" to "改用时间提醒",
            "手机上没有可写的日历账户" to "改用 Hearth 自己的提醒",
            "主人还没选笔记文件夹" to "选好笔记文件夹",
            "主人没有开启「通讯录」" to "打开对应能力",
            "这台手机没有「screen」能力" to "不要把同一步反复交给手机",
            "这个时间已经过去了" to "确认新的时间",
        )
        for ((message, expect) in cases) {
            val text = FailureAdvice.advise(message)
            assertTrue("「$message」的替代办法该提到「$expect」，实得：$text", text.contains(mark) && text.contains(expect))
        }
    }

    @Test
    fun `认不出来的失败也要有兜底`() {
        val text = FailureAdvice.advise("未知的一行错误")
        assertTrue(text.contains(mark))
        assertTrue(text.contains("如实告诉主人"))
    }

    @Test
    fun `已经带替代办法的不重复追加`() {
        val once = FailureAdvice.advise("写入日历失败")
        val twice = FailureAdvice.advise(once, "calendar", "write")
        assertEquals(once, twice)
        assertEquals(1, twice.split(mark).size - 1)
    }

    @Test
    fun `空消息也不返回空`() {
        val text = FailureAdvice.advise("   ")
        assertTrue(text.contains(mark))
        assertTrue(text.contains("手机上这一步没做成"))
    }

    @Test
    fun `原因里已含能力名时不重复包一层`() {
        val text = FailureAdvice.advise("「notify」缺少系统权限", "notify")
        assertTrue(!text.contains("没做成：「notify」"))
        assertTrue(text.startsWith("「notify」缺少系统权限"))
    }
}
