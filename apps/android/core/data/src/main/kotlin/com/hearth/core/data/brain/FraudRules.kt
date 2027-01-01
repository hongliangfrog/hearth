package com.hearth.core.data.brain

/**
 * 信息与安全（生活打磨 P3）：诈骗短信 / 通知识别。规则先行，纯函数，可单测（样例集 test/resources/corpus/fraud_sms.jsonl）。
 *
 * 思路是「组合信号」，单个词不算：诈骗短信几乎都是「冒充身份 / 制造紧迫」+「要你做一个动作（点链接、加人、转账、报验证码）」。
 * 正规银行短信也会写「请勿泄露验证码」「如非本人操作请致电 955xx」，这些是反诈提示，不加分。
 * 命中时：不从这条短信里记账、建待办（诈骗短信常带金额和「退款」字样），并提醒主人。
 */
object FraudRules {
    data class Verdict(val score: Int, val reasons: List<String>) {
        val isFraud: Boolean get() = score >= 3
    }

    private data class Signal(val why: String, val pattern: Regex, val weight: Int)

    private val SIGNALS = listOf(
        // 要你做的动作
        Signal("让你点陌生链接", Regex("(https?://|www\\.)[^\\s，。]+|[a-z0-9-]{3,}\\.(cn|top|xyz|cc|vip|icu|shop|site|club)(/|\\b)", RegexOption.IGNORE_CASE), 2),
        Signal("让你加陌生人联系方式", Regex("加(我|客服|老师|导师)?(微信|QQ|vx|v信|威信|扣扣)|(微信|QQ|vx)[号：:]\\s?[A-Za-z0-9_-]{5,}|进群|入群|群号", RegexOption.IGNORE_CASE), 2),
        Signal("让你转账或付保证金", Regex("转账至|转入(安全|指定|核查|监管)账户|保证金|解冻费|手续费.{0,6}(才能|方可)|垫付|先交"), 3),
        Signal("索要验证码或密码", Regex("(告诉|提供|发给|报给|回复)(我|客服|工作人员)?.{0,4}(验证码|密码|动态码)|把验证码"), 3),
        Signal("让你下载 App 或共享屏幕", Regex("下载.{0,8}(app|APP|软件|会议)|屏幕共享|共享屏幕|远程协助|腾讯会议|zoom", RegexOption.IGNORE_CASE), 2),
        // 冒充与紧迫
        Signal("冒充公检法", Regex("公安局|检察院|法院|警官|涉嫌洗钱|涉嫌犯罪|通缉|逮捕|传票|安全账户"), 2),
        Signal("冒充客服办退款 / 理赔", Regex("(快递|包裹).{0,8}(丢失|破损).{0,10}(理赔|赔偿)|退款.{0,10}(联系|点击|添加)|双倍赔偿|质量问题.{0,8}退款"), 2),
        Signal("冒充平台关闭服务 / 扣费", Regex("(百万保障|金融服务|会员服务|学生账户).{0,10}(关闭|取消|扣费)|影响.{0,4}征信|注销.{0,4}(校园贷|学生账户)"), 3),
        Signal("中奖、高额回报", Regex("中奖|恭喜.{0,6}(获得|抽中)|领取奖品|日赚|高额回报|稳赚|刷单|返利|兼职.{0,6}(日结|轻松)"), 2),
        Signal("冒充熟人（换号、手机丢了）", Regex("我是你(领导|老板|同学|老师|朋友|儿子|女儿|孙子|外甥)|换号了|新号码|手机(掉|丢)了|这是同学的号|借.{0,3}手机"), 2),
        Signal("急着要钱", Regex("急用钱|借我.{0,6}(钱|万|元|块)|先转.{0,8}(万|元|块)|转.{0,6}到这个(账户|卡)|打到这个(账户|卡)"), 2),
        Signal("制造紧迫", Regex("立即|马上|尽快|24小时内|今日内|否则|逾期将|将被冻结|已被冻结|异常.{0,4}(冻结|停用)"), 1),
        Signal("ETC / 医保 / 社保认证骗局", Regex("ETC.{0,8}(失效|过期|认证)|医保卡.{0,8}(异常|冻结|认证)|社保.{0,8}(停用|认证|补贴领取)", RegexOption.IGNORE_CASE), 2),
    )

    /** 官方客服号段（发送方）：正规银行、运营商、快递短信的发送方。来自这些号的消息减分（但冒充号码也存在，所以只减不清零）。 */
    private val OFFICIAL_SENDER = Regex("^(95\\d{3}|10086|10010|10000|12306|12315|12345|9\\d{4})$")
    /** 正规短信里的反诈提示：不能算成「索要验证码」。 */
    private val SAFETY_TIP = Regex("(请勿|切勿|不要|谨防).{0,6}(泄露|告知|透露|转发).{0,6}(验证码|密码|他人)|如非本人操作|若非本人操作")

    /**
     * 官方域名（按主机名后缀，带点边界）：链到这些地方的不算「陌生链接」，后面的「下载 App」也多半是官方 App。
     * 真机 20261029 复核 90 天真实短信：湖北电力欠费提醒（95598.cn + 下载网上国网 App）两条、阿里云广告一条被当成诈骗。
     * 冒充者用不了这些域名，所以只放行完全对得上的；「95598.cn.xx.top」这类不算。
     */
    private val OFFICIAL_DOMAINS = listOf(
        "95598.cn", "10086.cn", "10010.com", "189.cn", "12306.cn", "gov.cn", "chinatax.gov.cn",
        "aliyun.com", "alipay.com", "taobao.com", "tb.cn", "jd.com", "3.cn", "meituan.com", "mt.cn", "dianping.com",
        "pingan.com", "cmbchina.com", "icbc.com.cn", "ccb.com", "abchina.com", "boc.cn", "bankcomm.com",
        "sf-express.com", "cainiao.com", "honor.com", "hihonor.com", "huawei.com", "qq.com", "weixin.qq.com",
        "amap.com", "autonavi.com", "didiglobal.com", "ctrip.com", "ele.me",
    )
    /** 反诈宣传（「刷单兼职、线上垫付均为诈骗，请务必多方核实」）：讲骗术的词全有，但它是在提醒你（真机 20261029：中国移动的反诈提示被当成了诈骗） */
    // 只认宣传口吻，不认「谨防诈骗」这种骗子也会顺手加的话；只减 2 分，真诈骗多半还够线
    private val ANTI_FRAUD_PSA = Regex("反诈中心|均为诈骗|都是诈骗|提高.{0,4}防骗意识")
    private val URL = Regex("(?:https?://)?((?:[a-z0-9-]+\\.)+[a-z]{2,6})(?:/[^\\s，。<>）)]*)?", RegexOption.IGNORE_CASE)
    private val OFFICIAL_APP = Regex("下载.{0,4}(网上国网|中国移动|中国联通|中国电信|掌上生活|手机银行|支付宝|个人所得税|国家反诈中心)")

    private fun official(host: String): Boolean {
        val h = host.lowercase()
        return OFFICIAL_DOMAINS.any { h == it || h.endsWith(".$it") }
    }

    fun assess(text: String, sender: String?): Verdict {
        val t = SAFETY_TIP.replace(text, " ")
            .let { s -> URL.replace(s) { m -> if (official(m.groupValues[1])) " " else m.value } }
            .let { OFFICIAL_APP.replace(it, " ") }
        val hits = SIGNALS.filter { it.pattern.containsMatchIn(t) }
        var score = hits.sumOf { it.weight }
        // 只有「紧迫」一项，或只有一个链接，不够定性
        if (hits.size == 1 && hits[0].weight < 3) score = minOf(score, 2)
        if (sender != null && OFFICIAL_SENDER.matches(sender.trim())) score -= 2
        if (ANTI_FRAUD_PSA.containsMatchIn(text)) score -= 2
        return Verdict(score, hits.map { it.why })
    }
}
