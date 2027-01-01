package com.hearth.core.data.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * 云端模型的报错翻成人话（交付要求：装上第一次聊天就要看得懂下一步做什么）。
 *
 * 只看状态码不够用：同一个问题各家放在不同的码上——百炼欠费是 400 + `code:"Arrearage"`，
 * DeepSeek 余额不足是 402，Key 打错可能是 401，也可能是 400 + `invalid_api_key`。
 * 所以先按响应正文里的关键词定性，再退回状态码。
 *
 * 对话页与「测试连接」共用这一份，免得同一件事在两个地方说成两套。
 */
internal object CloudErrors {
    /** 钱的问题：除了充值 / 换 Key，别的都不用试 */
    private val BILLING = listOf(
        "arrearage", "arrear", "overdue", "insufficient balance", "insufficient quota",
        "exceeded quota", "quota exceeded", "余额不足", "欠费",
    )

    /** Key 或权限 */
    private val AUTH = listOf(
        "incorrect api key", "invalid api key", "invalid_api_key", "api_key", "no api key",
        "authentication", "unauthorized", "invalid token", "permission",
    )

    /** 模型名对不上（这个账号用不了它，或者写错了） */
    private val MODEL = listOf(
        "model_not_found", "does not exist", "unknown model", "invalid model", "no such model",
        "模型不存在", "not available for this account", "access denied. you have not enabled",
    )

    /**
     * 账号没开通这个模型（百炼 403 `AccessDenied.Unpurchased`，欠费停用后也是这句）。Key 本身是对的，
     * 以前落到 403 →「API Key 不对，重新填一次」：出厂包的人根本没填过 Key，照着做也没用（20261105 实测）。
     */
    private val MODEL_ACCESS = listOf("unpurchased", "not eligible", "eligible for using the model", "access to model denied")
    private val RATE = listOf("rate limit", "too many requests", "per minute", "throttl", "请求太频繁")

    /**
     * 网络层失败（还没拿到 HTTP 响应）的人话（D11）：没网 / 太慢 / 连不上，各给一个下一步。
     * 不把英文异常原文甩给主人；本机模型的进程断开另说一句。
     */
    fun network(e: Throwable, cloud: Boolean): String {
        if (!cloud) return "本机模型连接断了，它会自动重启，请再试一次"
        var c: Throwable? = e
        while (c != null) {
            when (c) {
                is java.net.UnknownHostException, is java.net.NoRouteToHostException ->
                    return "现在连不上网，云端大脑用不了：检查一下 Wi-Fi 或流量后再试。提醒、记事这类在本机就能办"
                is java.net.SocketTimeoutException, is java.io.InterruptedIOException ->
                    return "云端大脑响应太慢，这次没等到结果，再试一次"
                is java.net.ConnectException ->
                    return "连不上云端大脑的服务器：网络可能被拦住了，稍后再试；一直这样就到「设置 → 手机直连云端」点「测试连接」看看"
                is javax.net.ssl.SSLException ->
                    return "和云端大脑的加密连接没建立起来：手机时间不对或网络被代理时会这样，校准时间或换个网络再试"
            }
            c = c.cause
        }
        return "和云端大脑的连接中断了，再试一次"
    }

    fun message(code: Int, detail: String?, model: String? = null): String {
        val d = detail?.takeIf { it.isNotBlank() }
        val t = d?.lowercase() ?: ""
        val hit = { list: List<String> -> list.any { t.contains(it) } }
        val base = when {
            hit(BILLING) ->
                "云端账号欠费或额度用完了：给它充值，或在「设置 → 手机直连云端」换一个可用的 API Key"
            hit(MODEL_ACCESS) ->
                "云端账号用不了模型「${model?.takeIf { it.isNotBlank() } ?: "?"}」：账号没开通它，或者欠费后被停用了。到云端控制台开通或充值，或在「设置 → 手机直连云端」换一个可用的 Key"
            hit(MODEL) ->
                "模型名「${model?.takeIf { it.isNotBlank() } ?: "?"}」这个账号用不了：换一个模型名，或换供应商"
            code == 404 ->
                "云端地址或模型名不对（404）：地址要填 OpenAI 兼容的那一段，例如 …/v1"
            code == 401 || code == 403 || hit(AUTH) ->
                "API Key 不对或没有权限（$code）：到「设置 → 手机直连云端」重新填一次"
            code == 402 ->
                "云端模型账户余额不足（402）：充值或换一个 Key"
            code == 429 || hit(RATE) ->
                "云端模型请求太频繁，稍后再试一次"
            code in 500..599 ->
                "云端模型暂时不可用，请稍后再试（$code）"
            else ->
                "云端模型请求失败（$code）"
        }
        // 供应商原文跟在后面：主人可以整句复制去问客服，也便于我们自己判断映射有没有漏
        return if (d == null) base else "$base：${d.take(120)}"
    }

    /**
     * 从错误响应体里凑出一行可判定的文本。`error.message` 不一定带上真正的错因（百炼欠费的
     * message 是一长句英文，定性靠 `type` / `code` = `Arrearage`），所以 message / type / code 都收进来；
     * 不是 JSON（网关的 HTML 错误页）就原样给前 200 字。对话页与测试连接共用这一份。
     */
    fun detail(raw: String): String? {
        if (raw.isBlank()) return null
        val parts = runCatching {
            val root = Json.parseToJsonElement(raw).jsonObject
            val err = root["error"] as? JsonObject
            listOfNotNull(
                err?.get("message").str(),
                root["message"].str(),
                root["error"].str(),
                err?.get("type").str(),
                err?.get("code").str(),
                root["code"].str(),
            ).distinct()
        }.getOrNull().orEmpty()
        return parts.joinToString(" ").ifBlank { raw.take(200) }
    }

    private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
}
