package com.hearth.core.data.brain

import java.time.ZonedDateTime

/**
 * 信息抽取（ODA M4-6）：从短信、通知、屏幕文字里抽出可跟进的事项和收支。
 * 规则先行（快、准、零耗电）；规则认不出但像有价值的内容，才交给模型（Ingestor 里走 BrainClient）。
 * 纯函数，可单测。新增一类信息 = 加一条规则，不改调用方。
 */
data class Extraction(
    /** matter / txn */
    val kind: String,
    /** parcel / bill / appointment / school / other（matter）；txn 为空 */
    val mkind: String,
    val title: String,
    val detail: String,
    val dueMillis: Long?,
    val amountCents: Long?,
    /** txn：out / in */
    val dir: String? = null,
    val category: String? = null,
    val merchant: String? = null,
    val cardTail: String? = null,
    val dedupe: String,
    val confidence: Double,
)

object Extractors {
    private val PARCEL_WORDS = Regex("快递|驿站|菜鸟|丰巢|顺丰|京东物流|中通|圆通|韵达|申通|邮政|取件|派送|代收")
    private val PARCEL_CODE = Regex("(?:取件码|提货码|取货码)[：:\\s]*([A-Za-z0-9\\-]{3,12})|凭\\s?([A-Za-z0-9\\-]{3,12})\\s?取")
    private val PLACE = Regex("(?:到|至|在)([^，。,.;；\\s]{2,14}(?:驿站|快递站|代收点|自提柜|丰巢|菜鸟|门店))")
    private val BILL_WORDS = Regex("缴费|账单|欠费|待缴|应缴|还款|应还|待还|扣款日|最低还款|逾期|滞纳|到期|续费|保费|房租|物业费|水费|电费|燃气|宽带|话费")
    private val APPT_WORDS = Regex("预约|挂号|就诊|复诊|报到|面试|体检|疫苗|接种|试听|家访")
    private val SCHOOL_WORDS = Regex("家长|老师|班级|同学|学校|开学|放假|作业|考试|家长会|研学|校服|班主任|学费|缴费通知|接送")
    private val AMOUNT = Regex("(?:人民币|RMB|¥|￥)?\\s?(\\d{1,3}(?:,\\d{3})+(?:\\.\\d{1,2})?|\\d+(?:\\.\\d{1,2})?)\\s?(?:元|块)")
    private val CARD_TAIL = Regex("尾号\\s?(\\d{4})")
    private val BRACKET = Regex("【([^】]{2,12})】")

    private val CATEGORIES = listOf(
        "餐饮" to Regex("美团|饿了么|餐|外卖|咖啡|奶茶|肯德基|麦当劳|超市|盒马|便利店|食品|[早午晚]饭|饭钱|吃饭|夜宵|买菜|水果"),
        "交通" to Regex("滴滴|地铁|公交|加油|停车|高速|12306|铁路|航空|机票|出行|打车"),
        "购物" to Regex("淘宝|天猫|京东|拼多多|唯品会|苏宁|网购"),
        "居家" to Regex("水费|电费|燃气|物业|宽带|话费|房租|暖气"),
        "医疗" to Regex("医院|药|诊所|体检|挂号"),
        "教育" to Regex("学费|培训|课|教育|书"),
        "娱乐" to Regex("电影|视频会员|游戏|音乐|腾讯视频|爱奇艺|抖音"),
        // 真机 20261031：「Kiro 积分」「买 token」都落在「其他」，月度花销里「其他」成了大头
        "软件与订阅" to Regex("(?i)积分|token|会员|订阅|软件|app|云服务|服务器|阿里云|百炼|kiro|chatgpt|claude|网盘"),
    )

    fun categoryOf(text: String): String = CATEGORIES.firstOrNull { it.second.containsMatchIn(text) }?.first ?: "其他"

    // ---------------------------------------------------------------- 收支（生活打磨 P1 · 钱）
    /** 银行 / 支付渠道的痕迹（短信正文、发送方）。 */
    private val PAY_CHANNEL = Regex("银行|信用卡|储蓄卡|借记卡|账户\\*?\\d{4}|支付宝|微信|零钱|财付通|云闪付|[\\u4e00-\\u9fa5]{2,4}支付(?![宝成])")
    private val PAY_SENDER = Regex("^(9\\d{4}|支付宝|微信|云闪付|.{1,6}支付|.{1,6}银行)$")
    /** 商户自己发的扣款通知（自动续费、充值、保费）：要写明「成功」。 */
    // 「您于…缴纳了100.00元话费」：运营商的缴费回执（真机 20261029：90 天 5 条，以前被当成待缴账单，还催主人去交）
    private val MERCHANT_DEBIT = Regex("(自动续费|扣款|扣费|充值|缴费).{0,12}成功|成功.{0,6}(扣款|充值|扣费|缴费)|从尾号\\d{4}账户扣款|(已|订单)?支付成功|付款成功|实付(金额)?|(已|成功)缴纳|缴纳了\\s?[\\d,.]+\\s?元")
    /** 不是真的钱动了：验证码、失败、预授权、额度、余额提醒。 */
    private val NOT_MOVED = Regex("验证码|验证密码|动态密码|动态码|校验码|交易码|失败|未成功|不成功|预授权|额度已|额度提升|额度调整|余额不足")
    /** 信用卡还款：钱在消费时已经记过，还款只是自己账户之间挪钱，不记收支。 */
    private val REPAID = Regex("还款成功|自动还款|信用卡还款(?!提醒|日)|还款金额|已还款|已还清")
    /** 账单 / 待缴：是待办，不是已经发生的收支。 */
    private val STATEMENT = Regex("账单金额|本期账单|应还|最低还款|还款日|还款提醒|扣款日|应缴|待缴|待还|请于.{0,14}前(缴|还|支付)|逾期|欠费")
    private val STILL_DUE = Regex("待缴|待还|请于|前缴|前还|逾期|欠费|应缴|应还")
    /** 金额：要有币种前缀（人民币 / ¥）或「元 / 块」后缀，农行用负号表示支出。前面 8 个字里有余额、额度、满减的不算。 */
    private val TXN_AMOUNT = Regex("(?<![\\d.])(人民币|RMB|¥|￥)?\\s?(-)?\\s?(\\d{1,3}(?:,\\d{3})+(?:\\.\\d{1,2})?|\\d+(?:\\.\\d{1,2})?)\\s?(元|块)?")
    private val NOT_THIS_AMOUNT = Regex("余额|额度|限额|最低还款|满|减|账单|应还")
    private val IN_STRONG = Regex("退款|退回|退货|存入|转入|入账|到账|收入|收款|已收款|收到|代发|结息|工资|代付")
    private val OUT_ANY = Regex("支出|消费|支付|付款|转出|取现|取款|支取|提现|扣款|扣费|充值|缴费|转账|续费")
    private val GENERIC_MERCHANT = Regex("^(消费|工资|转账|信用卡还款|支出|收入|网上支付|快捷支付|支付宝|微信|财付通|银联|代付)$")
    private val PAYMENT_ORG = Regex("银行|支付宝|微信|云闪付|银联")

    data class Txn(val dir: String, val cents: Long, val merchant: String?)

    /** 一条短信 / 通知是不是一笔已经发生的收支；是的话给出方向、金额（分）、商户。纯函数。 */
    fun transaction(t: String, sender: String?, org: String?): Txn? {
        val channel = PAY_CHANNEL.containsMatchIn(t) || CARD_TAIL.containsMatchIn(t) ||
            (sender != null && PAY_SENDER.matches(sender.trim())) || MERCHANT_DEBIT.containsMatchIn(t)
        if (!channel || NOT_MOVED.containsMatchIn(t) || REPAID.containsMatchIn(t) || STATEMENT.containsMatchIn(t)) return null
        if (!(IN_STRONG.containsMatchIn(t) || OUT_ANY.containsMatchIn(t) || Regex("交易").containsMatchIn(t))) return null
        val m = TXN_AMOUNT.findAll(t).firstOrNull { m ->
            val hasUnit = m.groupValues[1].isNotEmpty() || m.groupValues[4].isNotEmpty()
            hasUnit && !NOT_THIS_AMOUNT.containsMatchIn(t.substring(maxOf(0, m.range.first - 8), m.range.first))
        } ?: return null
        val cents = Math.round((m.groupValues[3].replace(",", "").toDoubleOrNull() ?: return null) * 100)
        if (cents <= 0) return null
        val dir = when {
            Regex("退款|退回|退货").containsMatchIn(t) -> "in"
            m.groupValues[2] == "-" -> "out"
            IN_STRONG.containsMatchIn(t) -> "in"
            OUT_ANY.containsMatchIn(t) -> "out"
            else -> "out" // 只写「交易」不写方向：信用卡和多数借记卡是花出去；进账都会写存入 / 转入 / 代付
        }
        return Txn(dir, cents, merchantOf(t, org))
    }

    private val MERCHANT_PATTERNS = listOf(
        Regex("(?:财付通|支付宝|微信支付|银联)-([^)）\\s，,。\\d]{2,16}?)(?=快捷|支付|消费|[)）]|\\d|，|。|$)"),
        Regex("(?:消费商户|交易对方|商户|摘要)[：:]\\s?([^，。,\\s]{2,16})"),
        Regex("付款给([^，。,\\s]{2,16})"),
        Regex("支出[(（]([^)）]{2,16})[)）]"),
        Regex("在([^，。,\\s]{2,12}?)(?:消费|支付|使用|快捷|网上|充值|缴费)"),
        Regex("完成([^，。,\\s]{2,12}?)(?:消费)?交易"),
        Regex("向([^，。,\\s您]{2,8}?)转账"),
        Regex("来自([^，。,\\s]{2,12})"),
        Regex("[(（]([^)）]{2,16})[)）]"),
    )

    private fun merchantOf(t: String, org: String?): String? {
        for (p in MERCHANT_PATTERNS) {
            val v = p.find(t)?.groupValues?.get(1)?.trim()?.trimEnd('。', '，', ',') ?: continue
            if (v.isNotEmpty() && !GENERIC_MERCHANT.matches(v) && !Regex("\\d{1,2}月\\d{1,2}日").containsMatchIn(v)) return v
        }
        return org?.takeUnless { PAYMENT_ORG.containsMatchIn(it) }
    }

    /** 固定的几类（花销统计、月度回顾按它分组）。 */
    val CATEGORY_NAMES: List<String> = CATEGORIES.map { it.first } + "收入" + "其他"

    /**
     * 模型记账时给的分类是自由文字（「加油」「午饭」），归到固定几类；归不了再看商户名。
     * 走查 20261028：月度卡上出现「加油 300 元」「其他 45 元（午饭）」两种口径混在一起。
     */
    fun normalizeCategory(given: String?, merchant: String): String {
        val g = given?.trim().orEmpty()
        // 「其他」再看一眼商户名（旧记录、模型偷懒填的「其他」都能归回去）
        if (g in CATEGORY_NAMES && g != "其他") return g
        return categoryOf("$g $merchant")
    }

    /** 单价（「0.29元/MB」「5元/次」「0.55元/粒」）不是要交的钱 */
    private val UNIT_PRICE = Regex("^\\s?/\\s?[A-Za-z\\u4e00-\\u9fa5]")

    fun amountCents(text: String): Long? {
        val m = AMOUNT.findAll(text).firstOrNull { !UNIT_PRICE.containsMatchIn(text.substring(it.range.last + 1).take(3)) } ?: return null
        val v = m.groupValues[1].replace(",", "").toDoubleOrNull() ?: return null
        return Math.round(v * 100)
    }

    /** 【】里是类型标签不是机构：「【缴费提醒】…【中国移动】」取后面那个 */
    private val BRACKET_LABEL = Regex("提醒|通知|验证|办理|[(（]")
    private val LOW_BALANCE = Regex("(当前)?余额(为|仅|只有|仅剩|只剩)\\s?[\\d,.]+\\s?元.{0,40}(预存|充值|续费|停机)")
    /** 营销：送券、补贴、抢购、签到抽奖、新品预约 */
    private val PROMO = Regex("优惠券|代金券|红包|补贴|领券|送您|福利|低至|立减|秒杀|抢购|签到|抽奖|新品|发布会|锁定|特惠|直降|会员日")
    /** 营销里也可能有「逾期」「到期」（「谨防逾期」「券将于…到期」）：只有这些说法才算真的欠着钱 */
    private val DUE_STRONG = Regex("(?<!避免|以免|防止)欠费|待缴|应缴|应还|待还|未还|账单金额|本期账单|(还款|续费|扣费|扣款|缴费)失败|最后还款日|(及时|尽快)(交|缴)费|尽快.{0,4}续费|余额为-|余额-\\d")
    /** 验证码类：一定不是账单（「失败」不算在这里——「续费失败、将停机」恰恰是要办的事） */
    private val OTP_WORDS = Regex("验证码|验证密码|动态密码|动态码|校验码")
    /** 只是通知用量 / 资费，月结时才出账，不是待办 */
    private val USAGE_NOTICE = Regex("超套|超出套餐|已使用完毕|已使用\\d|流量.{0,6}(提醒|用尽)|套外资费|资费为|资费标准")

    fun extract(text: String, source: String, sender: String?, now: ZonedDateTime): List<Extraction> {
        val t = text.replace("\n", " ").trim()
        if (t.length < 6 || ValueRules.isNoise(t)) return emptyList()
        val out = mutableListOf<Extraction>()
        val brackets = BRACKET.findAll(t).map { it.groupValues[1] }.toList()
        val org = brackets.firstOrNull { !BRACKET_LABEL.containsMatchIn(it) } ?: brackets.firstOrNull()
        val promo = PROMO.containsMatchIn(t)
        val due = DateHints.parse(t, now)?.millis
        val amount = amountCents(t)

        // 1. 快递
        val code = PARCEL_CODE.find(t)?.let { m -> m.groupValues.drop(1).firstOrNull { it.isNotBlank() } }
        if (PARCEL_WORDS.containsMatchIn(t) && (code != null || t.contains("取件") || t.contains("待取"))) {
            val place = PLACE.find(t)?.groupValues?.get(1) ?: org ?: "快递点"
            val dueAt = due ?: now.plusDays(2).toLocalDate().atTime(20, 0).atZone(now.zone).toInstant().toEpochMilli()
            out += Extraction(
                "matter", "parcel", "取快递：$place" + (code?.let { "，取件码 $it" } ?: ""), t.take(120), dueAt, null,
                dedupe = "parcel:${code ?: t.take(24)}:$place", confidence = if (code != null) 0.9 else 0.6,
            )
        }

        // 2. 收支（银行 / 支付类短信和通知）。样例集：test/resources/corpus/money_sms.jsonl（MoneySmsCorpusTest）
        val txn = transaction(t, sender, org)
        if (txn != null) {
            val tail = CARD_TAIL.find(t)?.groupValues?.get(1)
            val at = now.toInstant().toEpochMilli()
            out += Extraction(
                "txn", "", txn.merchant ?: (if (txn.dir == "out") "支出" else "收入"), t.take(100), at, txn.cents,
                dir = txn.dir, category = if (txn.dir == "in") "收入" else categoryOf(t + (txn.merchant ?: "")), merchant = txn.merchant, cardTail = tail,
                // 同一笔钱常常银行短信一条、支付宝 / 微信通知一条：去重不看来源，看金额 + 方向 + 5 分钟窗口
                dedupe = "txn:${txn.cents}:${txn.dir}:${at / 300_000L}", confidence = 0.85,
            )
        }

        // 3. 账单、缴费（有金额或有截止才算；已经付掉的不算，除非还写着「待缴 / 请于……前」）
        // 真机 20261029 复核 90 天真实短信：优惠券到期、续费补贴、签到送话费、流量超套提醒都被当成了待缴账单
        val notABill = OTP_WORDS.containsMatchIn(t) || ((promo || USAGE_NOTICE.containsMatchIn(t)) && !DUE_STRONG.containsMatchIn(t))
        if (BILL_WORDS.containsMatchIn(t) && !notABill && (amount != null || due != null) && (txn == null || STILL_DUE.containsMatchIn(t)) &&
            (!REPAID.containsMatchIn(t) || STATEMENT.containsMatchIn(t)) && !Regex("分期已办理|已还清").containsMatchIn(t)) {
            // 余额提醒里的金额是「还剩多少」，不是要交多少（真机 20261031：「缴费：中国移动 9.67 元」其实是话费只剩 9.67 元）
            val lowBalance = LOW_BALANCE.containsMatchIn(t) && !Regex("应缴|账单金额|欠费\\s?[\\d.]+\\s?元|欠费[\\d.]").containsMatchIn(t)
            val who = org ?: Regex("(物业费|水费|电费|燃气费|宽带|话费|房租|保费|学费|信用卡)").find(t)?.value ?: "账单"
            val title = if (lowBalance) "$who 余额不足" + (amount?.let { "：只剩 ${it / 100.0}元".replace(".0元", "元") } ?: "，记得充值")
            else "缴费：" + who + (amount?.let { "${it / 100.0}元".replace(".0元", "元") } ?: "")
            val dueAt = due ?: now.plusDays(3).toLocalDate().atTime(18, 0).atZone(now.zone).toInstant().toEpochMilli()
            out += Extraction(
                // 余额不足：金额不算「要交的钱」（不进一周缴费合计）
                "matter", "bill", title, t.take(120), dueAt, if (lowBalance) null else amount,
                category = categoryOf(t), dedupe = "bill:${org ?: t.take(10)}:$amount:${dueAt / 86_400_000L}",
                confidence = if (due != null && amount != null) 0.9 else 0.65,
            )
        }

        // 4. 预约
        // 「新品发布，预约火热进行中」是广告，不是主人的预约
        if (APPT_WORDS.containsMatchIn(t) && due != null && !promo) {
            out += Extraction(
                "matter", "appointment", "预约：" + (org ?: t.take(18)), t.take(120), due, null,
                dedupe = "appt:${t.take(20)}:${due / 86_400_000L}", confidence = 0.8,
            )
        }

        // 5. 孩子学校
        val schoolSender = sender != null && Regex("dingtalk|school|edu|class|banji|jiazhang|xuexi|zxx|ykt").containsMatchIn(sender.lowercase())
        if ((SCHOOL_WORDS.containsMatchIn(t) || schoolSender) && (due != null || Regex("请|需要|务必|记得|截止|带|交|报名").containsMatchIn(t)) && out.none { it.mkind == "bill" || it.mkind == "appointment" }) {
            out += Extraction(
                // 标题取第一句（以前硬截 28 字，「…明天下午家长」断在半句）
                "matter", "school", "学校通知：" + TodayCards.clip(t.removePrefix("【${org ?: ""}】"), 28), t.take(160), due, amount,
                dedupe = "school:${t.take(30)}", confidence = if (due != null) 0.75 else 0.55,
            )
        }
        return out
    }
}
