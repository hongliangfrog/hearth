package com.hearth.core.data.local

import com.hearth.core.data.brain.Rec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Instant

/*
 * 本机后端的纯渲染函数（D14）：把本机记录拼成 App 页面认的 JSON。
 * 抽成纯函数是为了单测——每个结构都用 App 同一套解析配置解一遍（LocalJsonContractTest），
 * 防止「接上了但页面解析失败、静默显示空」再发生。
 */
object LocalJson {
    private fun iso(m: Long?) = m?.let { Instant.ofEpochMilli(it).toString() }

    /**
     * 账本里的到期日用「带本地时区偏移、带秒」的写法（2026-11-10T00:00:00+08:00）：
     * 「我的账本」页按前 19 位解析成本地时间，给它 UTC 的 …Z 会差出一天。
     */
    private val offsetFmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX")
    fun localIso(m: Long?, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String? = m?.let { Instant.ofEpochMilli(it).atZone(zone).format(offsetFmt) }

    // ================= 档案 → 「我的账本」六域 =================

    /** 六域顺序与 App「我的账本」一致（feature/memory LedgerPure.LEDGER_ORDER）。 */
    val DOMAINS = listOf("money" to "钱", "schedule" to "日程", "assets" to "证件资产", "health" to "健康", "people" to "人与承诺", "home" to "家庭事务")

    /** 域 → 页面按它过滤的事实种类（与 LedgerPure.factKindsOf 对齐；schedule 由事务承载，没有种类）。 */
    private val DOMAIN_KIND = mapOf("money" to "money", "assets" to "asset_doc", "health" to "health", "people" to "person", "home" to "place")

    private val MONEY = Regex("钱|账户|银行|卡|贷款|房贷|车贷|还款|信用|理财|基金|股票|保险费|缴费|工资|收入|公积金|社保")
    private val ASSET = Regex("证|护照|驾照|身份证|户口|签证|保单|保险|车|房产|合同|发票|保修|资产|会员|证件")
    private val HEALTH = Regex("健康|过敏|药|体检|病|医|疫苗|血|视力|牙|身高|体重|过敏原")
    private val PEOPLE = Regex("孩子|儿子|女儿|老婆|老公|妻|夫|爸|妈|父|母|家人|学校|班主任|老师|朋友|同事|生日|纪念日|承诺|答应")
    private val HOME = Regex("家|地址|物业|水|电|燃气|网费|宽带|房子|小区|门牌|快递柜|停车")

    /**
     * 管家记档案时 kind 是自由文字（证件 / 保单 / 孩子 …），这里归到六域之一。
     * 顺序：内容像健康就归健康；否则先看分类、再看内容，证件资产 → 人 → 钱 → 家；都不像就放「家庭事务」。
     */
    fun domainOf(rawKind: String?, title: String): String {
        val t = "${rawKind.orEmpty()} $title"
        val k = rawKind.orEmpty()
        return when {
            HEALTH.containsMatchIn(t) -> "health" // 过敏、用药这类不管记在谁名下，都先归健康
            ASSET.containsMatchIn(k) -> "assets"
            PEOPLE.containsMatchIn(k) -> "people"
            MONEY.containsMatchIn(k) -> "money"
            HOME.containsMatchIn(k) -> "home"
            ASSET.containsMatchIn(t) -> "assets"
            PEOPLE.containsMatchIn(t) -> "people"
            MONEY.containsMatchIn(t) -> "money"
            else -> "home"
        }
    }

    fun kindOfDomain(domain: String): String = DOMAIN_KIND[domain] ?: "place"

    /** 主人亲口说的、或在账本里点过「核对无误」的算已核对；管家从短信截图里抽的要主人确认。 */
    fun verified(f: Rec): Boolean = f.source == "owner" || (f.data["verified"] as? JsonPrimitive)?.booleanOrNull == true

    fun factJson(f: Rec, matters: List<Rec>? = null): JsonObject = buildJsonObject {
        val raw = f.s("factKind")
        val domain = domainOf(raw, f.title)
        put("id", f.id); put("kind", kindOfDomain(domain)); put("title", f.title)
        putJsonObject("attrs") { raw?.takeIf { it.isNotBlank() }?.let { put("分类", it) } }
        val ok = verified(f)
        put("confidence", if (ok) 1.0 else 0.7)
        if (ok) put("verifiedAt", iso(f.s("verifiedAt")?.toLongOrNull() ?: f.updatedAt)!!)
        put("status", f.status)
        localIso(f.dueMillis)?.let { put("dueAt", it) }
        f.amountCents?.let { put("amountCents", it) }
        put("createdAt", iso(f.createdAt)!!); put("updatedAt", iso(f.updatedAt)!!)
        putJsonArray("sources") {
            add(buildJsonObject {
                put("id", f.id)
                put("label", when (f.source) { "owner" -> "你告诉管家的"; "sms" -> "短信"; "notification" -> "通知"; "screen" -> "屏幕"; "mail" -> "邮件"; "album" -> "相册"; else -> "管家记的" })
                f.sourceRef?.takeIf { it.isNotBlank() }?.let { put("field", it.take(60)) }
                put("createdAt", iso(f.createdAt)!!)
            })
        }
        put("needsConfirm", !ok)
        if (matters != null) putJsonArray("matters") {
            matters.forEach { m ->
                add(buildJsonObject {
                    put("id", m.id); put("title", m.title); put("status", if (m.status == "open") "open" else m.status)
                    localIso(m.dueMillis)?.let { put("dueAt", it) }
                })
            }
        }
    }

    /** 「我的账本」六域：条数、已核对比例、最近要到期的一条。schedule 域用未办完、有截止的事务计数。 */
    fun factDomains(facts: List<Rec>, openMattersWithDue: List<Rec>, nowMillis: Long, moneySummary: String? = null): List<JsonObject> {
        val byDomain = facts.filter { it.status == "active" }.groupBy { domainOf(it.s("factKind"), it.title) }
        return DOMAINS.map { (d, title) ->
            val items = if (d == "schedule") openMattersWithDue else byDomain[d].orEmpty()
            val complete = if (d == "schedule") items.size else items.count(::verified)
            val next = items.filter { (it.dueMillis ?: 0) > nowMillis }.minByOrNull { it.dueMillis!! }
            buildJsonObject {
                put("domain", d); put("title", title); put("total", items.size); put("complete", complete)
                if (items.isNotEmpty()) put("ratio", complete.toDouble() / items.size)
                next?.let { n -> putJsonObject("next") { put("title", n.title); put("dueAt", localIso(n.dueMillis)!!) } }
                if (d == "money") moneySummary?.let { put("summary", it) }
            }
        }
    }

    /**
     * 「钱」域卡片上的一行流水摘要：记过的账（txn）不算档案事实，但主人记了账再看「钱」写着「还没有条目」
     * 会以为没记上（走查发现）。近 30 天有支出 → 「30 天支出 326 元」（半宽卡片放得下一行）；只有更早的流水 → 「共 N 笔流水」。
     */
    fun moneySummary(month: com.hearth.core.data.brain.SpendingSummary, allRows: Int): String? {
        return when {
            month.outCents > 0 -> "${month.days} 天支出 ${com.hearth.core.data.brain.SpendingMath.yuan(month.outCents)} 元"
            allRows > 0 -> "共 $allRows 笔流水"
            else -> null
        }
    }

    // ================= 手机能力（权限中心 / 管家的感官） =================

    /**
     * 端侧模式下能力的授权状态由手机自己记：系统权限没给 → needs_permission；
     * 给了且主人打开过 → enabled；给了但没打开 → available（默认，不替主人做主）。
     */
    fun capabilityView(spec: JsonObject, enabledIds: Set<String>): JsonObject = buildJsonObject {
        val id = (spec["id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val permitted = (spec["permitted"] as? JsonPrimitive)?.booleanOrNull == true
        put("id", id)
        put("title", (spec["title"] as? JsonPrimitive)?.contentOrNull ?: id)
        put("description", (spec["description"] as? JsonPrimitive)?.contentOrNull.orEmpty())
        put("kind", (spec["kind"] as? JsonPrimitive)?.contentOrNull ?: "sense")
        put("origin", "device")
        put("state", when { !permitted -> "needs_permission"; id in enabledIds -> "enabled"; else -> "available" })
    }

    fun capabilities(specs: JsonArray, enabledIds: Set<String>): JsonObject = buildJsonObject {
        putJsonArray("capabilities") { specs.forEach { (it as? JsonObject)?.let { s -> add(capabilityView(s, enabledIds)) } } }
    }

    // ================= 复盘 =================

    fun reviewJson(r: Rec): JsonObject = buildJsonObject {
        put("id", r.id); put("kind", r.s("rkind") ?: "daily"); put("period", r.s("period") ?: ""); put("title", r.title); put("body", r.body)
        put("createdAt", iso(r.createdAt)!!)
    }

    // ================= 管家日志 =================

    /** verdict 是主人给过的反馈（有用 / 没用 / 不再）；没给过就不带。 */
    fun journalJson(a: Rec, verdict: String?): JsonObject = buildJsonObject {
        put("id", a.id); put("actor", "butler"); put("kind", a.s("tool") ?: "action"); put("summary", a.title)
        put("createdAt", iso(a.createdAt)!!)
        put("source", when (a.s("origin")) { "user" -> "你自己"; "autonomous" -> "管家后台"; "material" -> "自动识别"; else -> "管家" })
        verdict?.let { put("verdict", it) }
    }

    // ================= 画像 =================

    fun portrait(fields: JsonArray): JsonObject = buildJsonObject { put("fields", fields) }
}
