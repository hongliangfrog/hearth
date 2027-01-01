package com.hearth.core.data.signals

/**
 * 端侧隐私网关（契约 X4：contracts/privacy/rules.json v2，三边对拍见 PrivacyGuardParityTest）。
 *
 * 两层：
 * - [scrub]：secret 级（私钥、API Key、密码赋值、身份证、银行卡）在**所有出口**打码——交给谁都没有用处，只有风险。
 * - [forCloud]：只用于发给云端模型的载荷（决策 D3）：手机号只留尾 4 位，地址只留到路/街/小区，门牌隐藏。
 *   同一轮对话共用一个 [CloudMask]，模型回答和工具参数里的记号用 [CloudMask.unmask] 换回原文，
 *   所以打电话、导航、写提醒用的仍是完整号码和地址；人名不打码（指代解析要用）。
 *
 * 规则编译进代码（不在运行时读 JSON），与 rules.json 的一致性由对拍测试保证。改规则：先改 contracts/，
 * 跑 sync.py，再改这里和 hearthd packages/privacy/src/rules.ts，三边测试都过才算完。
 */
object PrivacyGuard {
    data class Result(val text: String, val masked: List<String>)

    /** 与 rules.json 逐条对应（顺序 = 执行顺序）。pattern 字符串必须与 JSON 完全相同。 */
    data class Spec(val id: String, val level: String, val pattern: String, val ignoreCase: Boolean = false, val cloudPattern: String? = null)

    val SPECS: List<Spec> = listOf(
        Spec("private_key_block", "secret", "-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----"),
        Spec("api_key_like", "secret", "(?<![A-Za-z0-9_])(?:sk-[A-Za-z0-9_-]{20,}|hth_[A-Za-z0-9_-]{20,}|ghp_[A-Za-z0-9]{30,}|AKIA[0-9A-Z]{16})(?![A-Za-z0-9_])"),
        Spec("credential_assignment", "secret", "(?:密码|口令|支付密码|验证码|pin码|PIN|password|passwd|pwd|secret|api[_-]?key|token)\\s*[:：=是为]\\s*\\S{3,}", ignoreCase = true),
        Spec("cn_id_card", "secret", "(?<![0-9A-Za-z])[0-9]{17}[0-9Xx](?![0-9A-Za-z])"),
        Spec("bank_card", "secret", "(?<![0-9])(?:[0-9][ -]?){15,18}[0-9](?![0-9])"),
        Spec("cn_mobile", "private", "(?<![0-9])(?:\\+?86[ -]?)?1[3-9][0-9]{9}(?![0-9])"),
        Spec("email", "private", "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"),
        Spec("cn_plate", "private", "[京津沪渝冀豫云辽黑湘皖鲁新苏浙赣鄂桂甘晋蒙陕吉闽贵粤青藏川宁琼][A-HJ-NP-Z][A-HJ-NP-Z0-9]{4,5}[A-HJ-NP-Z0-9挂学警港澳]"),
        Spec(
            "address", "private",
            "[\\u4e00-\\u9fa5]{2,}(?:路|街|道|巷|弄|小区|花园|公寓)[\\u4e00-\\u9fa50-9]*?[0-9]+(?:号|栋|幢|单元|室|楼)",
            cloudPattern = "([\\u4e00-\\u9fa5]{2,}(?:路|街|道|巷|弄|小区|花园|公寓))([0-9]+[A-Za-z]?(?:号院|号楼|号|栋|幢|座|单元|室|楼|层|期|弄)(?:-?[0-9]+[A-Za-z]?(?:号院|号楼|号|栋|幢|座|单元|室|楼|层|期|弄)?)*)",
        ),
        Spec("personal_keywords", "private", "(?:我|我的|我们|我家|家里|老婆|老公|妻子|丈夫|儿子|女儿|孩子|父亲|母亲|爸爸|妈妈|爸|妈|岳父|岳母|公公|婆婆|爷爷|奶奶|外公|外婆)[^。！？\\n]{0,20}?(?:病|诊断|体检|血压|血糖|用药|药|过敏|怀孕|医院|工资|收入|存款|贷款|房贷|车贷|负债|欠款|余额|理财|保单|保险|账户|户口|住址|地址|身份证|护照|学校|班级|成绩|密码)"),
    )

    private class Rule(val spec: Spec, val validate: (String) -> Boolean = { true }, val mask: ((String) -> String)? = null) {
        val regex = if (spec.ignoreCase) Regex(spec.pattern, RegexOption.IGNORE_CASE) else Regex(spec.pattern)
        val cloudRegex = spec.cloudPattern?.let(::Regex)
        fun hits(text: String) = regex.findAll(text).any { validate(it.value) }
    }

    private val byId = SPECS.associateBy { it.id }
    private val RULES = listOf(
        Rule(byId.getValue("private_key_block"), mask = { "[私钥已隐藏]" }),
        Rule(byId.getValue("api_key_like"), mask = { "[密钥已隐藏]" }),
        Rule(byId.getValue("credential_assignment"), mask = { m -> m.replaceFirst(Regex("([:：=是为]\\s*)\\S+$"), "$1[已隐藏]") }),
        Rule(byId.getValue("cn_id_card"), validate = ::isValidCnId, mask = { keepEdges(it, 3, 2) }),
        Rule(byId.getValue("bank_card"), validate = ::isValidLuhn, mask = { keepEdges(it, 0, 4) }),
        Rule(byId.getValue("cn_mobile")),
        Rule(byId.getValue("email")),
        Rule(byId.getValue("cn_plate")),
        Rule(byId.getValue("address")),
        Rule(byId.getValue("personal_keywords")),
    )
    private val SECRET = RULES.filter { it.spec.level == "secret" }
    private val MOBILE = RULES.first { it.spec.id == "cn_mobile" }
    private val ADDRESS = RULES.first { it.spec.id == "address" }

    /** 打码 secret 级内容；返回打码后的文字和命中的规则 ID（用于本机统计，不上传原文）。 */
    fun scrub(text: String): Result {
        var out = text
        val hits = mutableListOf<String>()
        for (rule in SECRET) {
            out = rule.regex.replace(out) { m ->
                if (rule.validate(m.value)) {
                    hits += rule.spec.id
                    rule.mask!!(m.value)
                } else {
                    m.value
                }
            }
        }
        return Result(out, hits)
    }

    fun scrubText(text: String): String = scrub(text).text

    /** 敏感级别与命中的规则（按规则顺序去重）：public / private / secret。 */
    fun classify(text: String): Pair<String, List<String>> {
        val hits = RULES.filter { it.hits(text) }
        val level = when {
            hits.any { it.spec.level == "secret" } -> "secret"
            hits.isNotEmpty() -> "private"
            else -> "public"
        }
        return level to hits.map { it.spec.id }
    }

    /**
     * 一轮对话内的出云记号表：同一号码 / 门牌始终同一记号，尾号相同的不同号码依次加 #2、#3。
     * 线程不安全，一轮对话用一个。
     */
    class CloudMask {
        private val tokens = LinkedHashMap<String, String>()
        private val counts = HashMap<String, Int>()
        val size: Int get() = tokens.size
        private val secretHits = HashMap<String, Int>()
        /** 本轮各规则打了几处（审计用，不含原文）：secret 级按命中次数，手机号 / 门牌按不同的原文个数 */
        val counted: Map<String, Int> get() = buildMap {
            putAll(secretHits)
            tokens.keys.forEach { k -> val id = if (k.startsWith("[手机尾号")) "cn_mobile" else "address"; put(id, (get(id) ?: 0) + 1) }
        }
        internal fun hit(ruleId: String) { secretHits[ruleId] = (secretHits[ruleId] ?: 0) + 1 }

        internal fun token(label: String, original: String): String {
            tokens.entries.firstOrNull { it.value == original && it.key.startsWith("[$label") }?.let { return it.key }
            val n = (counts[label] ?: 0) + 1
            counts[label] = n
            val t = if (n == 1) "[$label]" else "[$label#$n]"
            tokens[t] = original
            return t
        }

        /** 把模型回答、工具参数里的记号换回原文。 */
        fun unmask(text: String): String {
            if (tokens.isEmpty() || '[' !in text) return text
            var out = text
            for (t in tokens.keys.sortedByDescending { it.length }) out = out.replace(t, tokens.getValue(t))
            return out
        }
    }

    /** 发往云端前的完整处理：先 [scrub]，再按 D3 打码手机号和门牌。 */
    fun forCloud(text: String, cm: CloudMask = CloudMask()): String {
        val scrubbed = scrub(text)
        scrubbed.masked.forEach(cm::hit)
        var out = scrubbed.text
        out = MOBILE.regex.replace(out) { m -> cm.token("手机尾号" + m.value.takeLast(4), m.value) }
        out = ADDRESS.cloudRegex!!.replace(out) { m -> m.groupValues[1] + cm.token("门牌已隐藏", m.groupValues[2]) }
        return out
    }

    /**
     * 流式反打码：模型的回答一段段到达，记号可能被切在两段之间。没闭合的 `[` 之后最多压住 24 个字，
     * 等后半段到了再一起换回原文。
     */
    class StreamUnmasker(private val cm: CloudMask) {
        private val pending = StringBuilder()
        fun feed(delta: String): String {
            pending.append(delta)
            val open = pending.lastIndexOf("[")
            val holdFrom = if (open >= 0 && pending.indexOf("]", open) < 0 && pending.length - open <= 24) open else pending.length
            val ready = pending.substring(0, holdFrom)
            pending.delete(0, holdFrom)
            return cm.unmask(ready)
        }
        fun flush(): String = cm.unmask(pending.toString()).also { pending.clear() }
    }

    /** 中国居民身份证校验位（GB 11643-1999）。 */
    fun isValidCnId(id: String): Boolean {
        if (!Regex("^\\d{17}[\\dXx]$").matches(id)) return false
        val weights = intArrayOf(7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2)
        val checks = "10X98765432"
        var sum = 0
        for (i in 0 until 17) sum += (id[i] - '0') * weights[i]
        return checks[sum % 11] == id[17].uppercaseChar()
    }

    /** Luhn 校验（银行卡号）。 */
    fun isValidLuhn(raw: String): Boolean {
        val s = raw.filter { it in '0'..'9' }
        if (s.length !in 13..19) return false
        var sum = 0
        var double = false
        for (i in s.indices.reversed()) {
            var d = s[i] - '0'
            if (double) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
            double = !double
        }
        return sum % 10 == 0
    }

    private fun keepEdges(raw: String, head: Int, tail: Int): String {
        val value = raw.replace(Regex("[ -]"), "")
        if (value.length <= head + tail) return "*".repeat(value.length)
        return value.take(head) + "*".repeat(value.length - head - tail) + value.takeLast(tail)
    }
}
