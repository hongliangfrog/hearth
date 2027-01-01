package com.hearth.core.data.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云端报错的文案映射（交付要求：第一次聊天失败就要看得懂下一步做什么）。
 *
 * 用例里的响应体全部来自真机外部的一次实调（只取状态码与错误体，不含 Key）：
 * 百炼欠费返回 400 + `type/code = Arrearage`，DeepSeek 没余额返回 402。
 */
class CloudErrorsTest {
    private val dashscopeArrears =
        """{"error":{"message":"Access denied, please make sure your account is in good standing. """ +
            """For details, see: https://help.aliyun.com/zh/model-studio/error-code#overdue-payment",""" +
            """"type":"Arrearage","param":null,"code":"Arrearage"},"id":"chatcmpl-1"}"""

    @Test
    fun arrearsOnHttp400ReadsAsBillingNotGenericFailure() {
        val msg = CloudErrors.message(400, CloudErrors.detail(dashscopeArrears), "qwen3.8-flash")
        assertTrue("该说清是钱的问题：$msg", msg.contains("欠费") || msg.contains("额度"))
        assertTrue("要给下一步：$msg", msg.contains("充值") && msg.contains("API Key"))
        assertFalse("不该退成看不懂的通用失败：$msg", msg.startsWith("云端模型请求失败"))
    }

    @Test
    fun insufficientBalanceOnHttp402AlsoReadsAsBilling() {
        val body = """{"error":{"message":"Insufficient Balance","type":"unknown_error","code":"invalid_request_error"}}"""
        val msg = CloudErrors.message(402, CloudErrors.detail(body), "deepseek-chat")
        assertTrue(msg, msg.contains("欠费") || msg.contains("额度") || msg.contains("余额"))
    }

    @Test
    fun wrongModelNameNamesTheModel() {
        val body = """{"error":{"code":"model_not_found","message":"The model `qwen9.9-max` does not exist"}}"""
        val msg = CloudErrors.message(400, CloudErrors.detail(body), "qwen9.9-max")
        assertTrue(msg, msg.contains("模型名"))
        assertTrue(msg, msg.contains("qwen9.9-max"))
    }

    @Test
    fun badKeyReadsAsKeyProblem() {
        val body = """{"error":{"message":"Incorrect API key provided","type":"invalid_request_error"}}"""
        val msg = CloudErrors.message(400, CloudErrors.detail(body), "qwen-plus")
        assertTrue(msg, msg.contains("API Key"))
    }

    @Test
    fun statusCodesFallBackWhenBodyIsEmpty() {
        assertEquals("API Key 不对或没有权限（401）：到「设置 → 手机直连云端」重新填一次", CloudErrors.message(401, null))
        assertTrue(CloudErrors.message(403, null).contains("API Key"))
        assertTrue(CloudErrors.message(404, null).contains("404"))
        assertTrue(CloudErrors.message(402, null).contains("余额"))
        assertTrue(CloudErrors.message(429, null).contains("频繁"))
        assertTrue(CloudErrors.message(503, null).contains("稍后"))
        assertTrue(CloudErrors.message(418, null).contains("418"))
    }

    @Test
    fun modelNotPurchasedIsNotAKeyProblem() {
        // 百炼 20261105 实测：账号欠费停用后出厂模型返回 403 AccessDenied.Unpurchased；Key 本身没错，不能叫人去重填 Key
        val body = """{"error":{"message":"Access to model denied. Please make sure you are eligible for using the model.","type":"AccessDenied.Unpurchased","code":"AccessDenied.Unpurchased"}}"""
        val msg = CloudErrors.message(403, CloudErrors.detail(body), "qwen3.8-flash")
        assertTrue(msg, msg.contains("开通") && msg.contains("充值"))
        assertTrue(msg, msg.contains("qwen3.8-flash"))
        assertFalse(msg, msg.startsWith("API Key 不对"))
    }
    @Test
    fun rateLimitTextWinsOverGenericFailure() {
        val body = """{"error":{"message":"Requests rate limit exceeded, please try again later"}}"""
        assertTrue(CloudErrors.message(400, CloudErrors.detail(body)).contains("频繁"))
    }

    @Test
    fun providerOriginalIsAppendedSoItCanBeCopyPasted() {
        val msg = CloudErrors.message(400, CloudErrors.detail(dashscopeArrears), "qwen3.8-flash")
        assertTrue("供应商原文要留着：$msg", msg.contains("Access denied"))
    }

    @Test
    fun detailCollectsCodeTypeAndPlainMessage() {
        assertEquals("挂了 Arrearage", CloudErrors.detail("""{"error":{"message":"挂了","code":"Arrearage"}}"""))
        assertEquals("账号异常 InternalError", CloudErrors.detail("""{"message":"账号异常","code":"InternalError"}"""))
        assertEquals("网关炸了", CloudErrors.detail("""{"error":"网关炸了"}"""))
    }

    @Test
    fun detailSurvivesNonJsonAndBlankBodies() {
        assertNull(CloudErrors.detail(""))
        assertEquals("<html>502 Bad Gateway</html>", CloudErrors.detail("<html>502 Bad Gateway</html>"))
        val long = "x".repeat(500)
        assertEquals(200, CloudErrors.detail(long)?.length)
    }

    @Test
    fun blankDetailIsTreatedAsAbsent() {
        assertEquals(CloudErrors.message(500, null), CloudErrors.message(500, "   "))
    }
}
