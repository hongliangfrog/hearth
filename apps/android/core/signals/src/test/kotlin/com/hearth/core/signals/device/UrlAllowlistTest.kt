package com.hearth.core.signals.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 深链白名单（R05 W9.2 / 需求 10.1）：放行主人真的会用的那些页面，
 * 挡住常见的伪装写法——大小写、`%2e`、`@`、端口、非 ASCII 域名。
 */
class UrlAllowlistTest {

    private fun allowed(vararg urls: String) = urls.forEach {
        assertTrue("$it 应该放行（理由：${UrlAllowlist.reason(it)}）", UrlAllowlist.isAllowed(it))
    }

    private fun blocked(vararg urls: String) = urls.forEach {
        assertFalse("$it 不该放行", UrlAllowlist.isAllowed(it))
        assertTrue("拒绝要说清原因", UrlAllowlist.reason(it)!!.isNotBlank())
    }

    @Test
    fun `主流支付 银行 政务页面放行`() {
        allowed(
            "https://www.alipay.com/",
            "https://icbc.com.cn/eportal/ui?pageId=1",
            "https://mybank.icbc.com.cn/icbc/perbank/index.jsp",
            "https://www.beijing.gov.cn/fuwu/",
            "https://kyfw.12306.cn/otn/leftTicket/init",
            "https://moa.12368.cn/x",
            "https://www.alipay.com/pay?order=8&amount=12.5",
        )
    }

    @Test
    fun `支付宝与微信官方深链放行`() {
        allowed(
            "alipays://platformapi/startapp?appId=20000067&url=https%3A%2F%2Fabc.com",
            "weixin://dl/business/?t=ABC123",
            "weixin://biz/ww/profile",
        )
    }

    @Test
    fun `大小写与尾部点不影响判断`() {
        allowed("HTTPS://WWW.ALIPAY.COM/Pay", "https://icbc.com.cn./x", "ALIPAYS://platformapi/startapp")
    }

    @Test
    fun `危险与伪造写法一律拒绝`() {
        blocked(
            "javascript:alert(1)",
            "JavaScript:alert(1)//",
            "file:///sdcard/download/bill.html",
            "intent://#Intent;scheme=https;package=com.taobao;end",
            "data:text/html,<script>alert(1)</script>",
            "content://sms/inbox",
            "tel:13800001234",
            "mailto:a@b.com",
            "https://alipay.com@evil.com/",
            "https://evil.com%2eicbc.com.cn/",
            "https://icbc.com.cn.attacker.com/pay",
            "https://attacker.com/?back=https://alipay.com",
            "https://alipay.com:8443/pay",
            "https://alipay\\.com/",
            "https://a lipay.com/",
            "https://支付宝.com/",
            "https://icbc..com.cn/",
            "https://localhost:8080/x",
            "alipays://evil.com/startapp",
            "weixin://dl2/business",
            "",
            "  ",
            "not a url at all",
        )
        assertFalse(UrlAllowlist.isAllowed(null))
        assertTrue(UrlAllowlist.reason(null)!!.contains("空的"))
    }

    @Test
    fun `拒绝的理由要说人话`() {
        assertTrue(UrlAllowlist.reason("http://alipay.com/pay")!!.contains("不在允许范围内"))
        assertTrue(UrlAllowlist.reason("https://evil.com/pay")!!.contains("不在可信域名清单"))
        assertTrue(UrlAllowlist.reason("https://alipay.com@evil.com/")!!.contains("@"))
        assertTrue(UrlAllowlist.reason("https://evil.com%2eicbc.com.cn/")!!.contains("%2e"))
    }

    @Test
    fun `域名解析只用于展示`() {
        assertEquals("www.alipay.com", UrlAllowlist.host("https://WWW.Alipay.com/pay"))
        assertEquals("evil.com", UrlAllowlist.host("https://alipay.com@evil.com/"))
        assertEquals("icbc.com.cn", UrlAllowlist.host("https://icbc.com.cn:8443/"))
        assertEquals("platformapi", UrlAllowlist.host("alipays://platformapi/startapp"))
        assertNull(UrlAllowlist.host("不是链接"))
    }

    @Test
    fun `白名单范围有一句话说明`() {
        assertTrue(UrlAllowlist.EXPLANATION.contains("银行"))
        assertTrue(UrlAllowlist.HTTPS_SUFFIXES.size >= 20)
        assertTrue(UrlAllowlist.HTTPS_SUFFIXES.contains("gov.cn"))
    }
}
