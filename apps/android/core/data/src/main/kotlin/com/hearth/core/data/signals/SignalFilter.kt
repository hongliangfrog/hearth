package com.hearth.core.data.signals

/**
 * 手机端的第一道过滤（docs/BUTLER_VISION.md 第 8 章“最小采集”）：
 * - 验证码、动态密码、登录提醒：直接丢弃，永远不离开手机；
 * - 聊天类 App 的消息：默认不采集（私人对话，价值低、风险高）；
 * - 只采集白名单类别里可能产生“事务”的通知（银行、快递、出行、医疗、账单、学校等）。
 *
 * 服务端还会再过滤一次（packages/signals），这里宁可多丢，不可多传。
 */
object SignalFilter {
    private val OTP = listOf(
        // 「验证密码」「短信密码」：中国移动开通业务的验证码就这么写（真机 20261029：90 天里 5 条漏过、进了采集队列）
        Regex("验证码|校验码|动态码|动态密码|确认码|安全码|授权码|验证密码|短信密码|随机密码|动态口令"),
        Regex("(?i)\\b(verification|security|login|one[- ]time)\\s*(code|password)\\b"),
        Regex("(?i)\\bOTP\\b"),
    )

    /** 聊天 / 社交类：不采集通知内容。 */
    private val CHAT_PACKAGES = setOf(
        "com.tencent.mm", // 微信
        "com.tencent.mobileqq",
        "com.tencent.tim",
        "com.alibaba.android.rimet", // 钉钉
        "com.ss.android.lark", // 飞书
        "org.telegram.messenger",
        "com.whatsapp",
        "com.sina.weibo",
        "com.xingin.xhs",
        "com.ss.android.ugc.aweme",
        "com.smile.gifmaker",
    )

    /**
     * 通知白名单：包名前缀 → 类别。未列出的 App 默认不采集，用户可以在设置里单独开启。
     * 以“事务来源”为准：会产生账单、取件、出行、预约、缴费、学校通知的 App。
     */
    val NOTIFICATION_ALLOW: Map<String, String> = linkedMapOf(
        // 银行 / 支付
        "cmb.pb" to "银行", "com.cmbchina" to "银行", "com.icbc" to "银行", "com.chinamworld" to "银行",
        "com.android.bankabc" to "银行", "com.bankcomm" to "银行", "cn.com.spdb" to "银行",
        "com.ecitic.bank" to "银行", "com.cebbank" to "银行", "cn.com.cmbc" to "银行", "com.cib" to "银行",
        "com.pingan" to "银行", "com.cgbchina" to "银行", "com.eg.android.AlipayGphone" to "支付",
        "com.unionpay" to "支付",
        // 快递 / 电商
        "com.cainiao" to "快递", "com.sf.activity" to "快递", "com.zto" to "快递", "com.yto" to "快递",
        "com.jd.jdlogistic" to "快递", "com.taobao.taobao" to "购物", "com.jingdong.app.mall" to "购物",
        "com.xunmeng.pinduoduo" to "购物", "com.hive" to "快递", // 丰巢
        // 出行
        "com.MobileTicket" to "出行", "ctrip.android.view" to "出行", "com.taobao.trip" to "出行",
        "com.umetrip" to "出行", "com.sdu.didi.psnger" to "出行", "com.autonavi.minimap" to "出行",
        // 生活缴费 / 医疗 / 政务
        "com.sgcc" to "缴费", "com.greenpoint" to "缴费", "com.tencent.healthcare" to "医疗",
        "com.jkx" to "医疗", "cn.gov" to "政务",
        // 系统短信（部分机型短信以通知形式出现，由短信通道处理，这里不重复）
    )

    /** 通知来源的叫法（记账规则认的是「支付宝」「微信支付」，不是包名） */
    fun senderLabel(packageName: String): String = when (packageName) {
        "com.eg.android.AlipayGphone" -> "支付宝"
        "com.tencent.mm" -> "微信支付"
        "com.unionpay" -> "云闪付"
        "com.jingdong.app.mall" -> "京东"
        "com.sankuai.meituan" -> "美团"
        else -> packageName
    }

    /** 验证码类内容：丢弃。 */
    fun isOtp(text: String): Boolean = OTP.any { it.containsMatchIn(text) }

    fun isChat(packageName: String): Boolean = packageName in CHAT_PACKAGES

    /** 通知是否采集：非聊天、在白名单或用户额外允许的包名里、且不是验证码。 */
    /** 微信里只收「微信支付」的交易通知（收付款、转账到账），聊天消息一律不收。 */
    // 微信支付的通知标题固定是「微信支付」「微信收款助手」；别人发的聊天消息标题是对方名字，不会进来
    private val WECHAT_PAY = Regex("^(微信支付|微信收款助手)")

    fun acceptNotification(packageName: String, text: String, extraAllowed: Set<String> = emptySet()): Boolean {
        if (text.isBlank() || isOtp(text)) return false
        // 微信是聊天 App，默认不收；只放行微信支付的交易通知（你的消费大多在这里，2026-10-31）
        if (packageName == "com.tencent.mm") return WECHAT_PAY.containsMatchIn(text.trim()) && Regex("[¥￥]|\\d+\\.\\d{2}\\s?元").containsMatchIn(text)
        if (isChat(packageName)) return false
        return packageName in extraAllowed || NOTIFICATION_ALLOW.keys.any { packageName.startsWith(it) }
    }

    /**
     * 短信是否采集：只要带【签名】或来自短号码（106 开头的企业通道、95/96 开头的服务号）的服务类短信，
     * 个人之间的短信不采集。
     */
    fun acceptSms(sender: String?, text: String): Boolean {
        if (text.isBlank() || isOtp(text)) return false
        val s = sender.orEmpty().removePrefix("+86")
        val serviceNumber = s.startsWith("106") || s.startsWith("95") || s.startsWith("96") || s.startsWith("100") || s.length in 3..6
        val signed = Regex("^\\s*[【\\[][^】\\]]{2,20}[】\\]]|[【\\[][^】\\]]{2,20}[】\\]]\\s*$").containsMatchIn(text)
        return serviceNumber || signed
    }

    private val CODE = Regex("(?<!\\d)\\d{4,8}(?!\\d)")

    /**
     * 这条短信要采集的文字；不采集返回 null（SmsReceiver、SmsBackfill、真机评测共用）。
     * 诈骗多从个人号码发（冒充熟人、海关、客服），还常带「验证码」字样；以前在这里就被丢了，到不了诈骗识别（真机 20261029 发现）。
     * 现在先在本机判断像不像诈骗：像就收（带验证码的把 4~8 位数字打码，真验证码永远不离开手机）；
     * 不像的照旧：验证码丢弃、个人短信不采集。
     */
    fun smsToCapture(sender: String?, text: String): String? {
        if (text.isBlank()) return null
        val fraud = com.hearth.core.data.brain.FraudRules.assess(text, sender).isFraud
        if (isOtp(text)) return if (fraud) CODE.replace(text, "****") else null
        if (acceptSms(sender, text)) return text
        return if (fraud) text else null
    }

    /** 上传前截断，避免营销长文占用带宽。 */
    fun clip(text: String, max: Int = 2000): String = if (text.length <= max) text else text.take(max)
}
