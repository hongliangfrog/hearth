package com.hearth.core.signals.device

/*
 * 深链白名单（需求 10.1 的 `device_open`、R05 W9.2）。
 *
 * 管家只能打开“主人自己在手机上也会打开的那些页面”：主流银行 / 支付 / 政务的 https 页面，
 * 以及支付宝、微信的官方深链。付款类页面只负责“打开到确认页”，绝不代替主人点确认。
 *
 * 这里是安全边界，所以两处刻意从严：
 *  1) 认不准的一律拒绝（宁可让主人自己点一下，也不放过一个伪装域名）；
 *  2) 解析完全自己做，不用 `android.net.Uri`——除了单元测试拿不到 Android 运行时，
 *     更因为它的解析足够宽松，会把 `https://a.com\@evil.com` 这类畸形地址当合法。
 */
object UrlAllowlist {

    /** 允许的 scheme：网页 + 支付宝 / 微信官方深链。其余（javascript:、file:、intent:、data:、content:、tel:、sms:）一律拒绝。 */
    private val SCHEMES = setOf("https", "alipays", "weixin")

    /** App 深链只认官方那一个 authority（alipays://platformapi/…、weixin://dl/…、weixin://biz/…）。 */
    private val APP_AUTHORITIES = mapOf(
        "alipays" to setOf("platformapi"),
        "weixin" to setOf("dl", "biz"),
    )

    /** https 允许的域名后缀：主流银行、支付、政务、票务、电网。命中规则是“等于后缀”或“是后缀的子域”。 */
    val HTTPS_SUFFIXES: Set<String> = setOf(
        // 支付
        "alipay.com", "alipay.com.cn", "alipayobjects.com", "tenpay.com", "weixin.qq.com",
        // 银行（国有 + 主要股份制）
        "icbc.com.cn", "ccb.com", "abchina.com", "bankofchina.com", "boc.cn", "psbc.com",
        "cmbchina.com", "cmburl.com", "spdb.com.cn", "citicbank.com", "bcm.com.cn",
        "cmbc.com.cn", "cib.com.cn", "gdb.com.cn", "bankofshanghai.com", "shrcb.com",
        // 政务与公共服务
        "gov.cn", "12306.cn", "chsi.com.cn", "12368.cn", "95598.cn", "sgcc.com.cn", "csg.cn",
        // 出行与常见生活
        "didi.com", "jd.com", "taobao.com", "tmall.com", "meituan.com",
    )

    /** 允许返回 true；不允许返回拒绝原因（给管家看得懂的话）。 */
    fun reason(raw: String?): String? {
        val input = raw?.trim().orEmpty()
        if (input.isEmpty()) return "地址是空的"
        if (input.any { it.isWhitespace() || it.code < 0x20 }) return "地址里有空格或不可见字符"
        if (input.contains('\\')) return "地址里有反斜杠（常见于伪装域名的写法）"

        val sep = input.indexOf("://")
        val scheme = (if (sep > 0) input.substring(0, sep) else input.substringBefore(':', "").substringBefore('/'))
            .lowercase()
        if (sep <= 0) return "不是带域名的链接（缺少 ://）"
        if (scheme !in SCHEMES) return "「$scheme:」不在允许范围内（只能打开 https 网页、支付宝、微信的官方深链）"
        if (!scheme.startsWith("http")) {
            val authority = authorityOf(input, sep)
            if (authority.isEmpty()) return "深链缺少目标（形如 $scheme://platformapi/…）"
            if (authority.lowercase() in APP_AUTHORITIES[scheme].orEmpty()) return null
            return "「$scheme://$authority」不是已知的官方深链"
        }

        val host = hostOf(input, sep) ?: return "https 地址里没写清域名"
        if (host.contains('@')) return "地址在域名前藏了账号信息（@ 前面的部分会被浏览器当成另一台服务器）"
        if (host.contains(':')) return "带了端口的地址一律不打开（正规缴费页都用 443）"
        if (host.contains('%')) return "域名里有转义写法（%2e 之类），可能是伪装域名"
        if (host.contains("..")) return "域名里有连续的点"
        if (host.any { !(it.isLetterOrDigit() || it == '.' || it == '-') }) return "域名里有非 ASCII 或非法字符（不用国际化域名打开页面）"
        val bare = host.trimEnd('.').lowercase()
        if (!bare.contains('.')) return "「$bare」不是一个完整域名"
        if (HTTPS_SUFFIXES.any { bare == it || bare.endsWith(".$it") }) return null
        return "「$bare」不在可信域名清单里"
    }

    fun isAllowed(raw: String?): Boolean = reason(raw) == null

    /** 解析出的域名（只用于展示与日志；能不能打开一律以 [reason] 为准）。 */
    fun host(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        val sep = s.indexOf("://")
        if (sep <= 0) return null
        val authority = authorityOf(s, sep).substringAfterLast('@').trimEnd('.')
        return authority.substringBeforeLast(':').lowercase().ifEmpty { null }
    }

    /** authority 段（`://` 之后，到第一个 `/`、`?`、`#` 为止）。 */
    private fun authorityOf(input: String, sep: Int): String {
        val rest = input.substring(sep + 3)
        val end = rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) rest.length else it }
        return rest.substring(0, end)
    }

    /** 域名段：authority 去掉 userinfo 与端口之前的原始串（这里刻意保留 @ 和 : 交给调用方判罚）。 */
    private fun hostOf(input: String, sep: Int): String? {
        val authority = authorityOf(input, sep)
        return authority.ifEmpty { null }
    }

    /** 一句话说明：给主人看的白名单范围（设置页与拒绝文案都用它）。 */
    const val EXPLANATION = "只能打开主流银行、支付、政务的 https 页面，以及支付宝、微信的官方深链"
}
