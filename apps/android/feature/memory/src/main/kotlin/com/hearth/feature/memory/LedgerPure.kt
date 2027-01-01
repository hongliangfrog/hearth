package com.hearth.feature.memory

import com.hearth.core.model.Fact
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/*
 * "我的"台账页纯函数（E3-15）：域归类、展示文案、日期换算全部放这里，单测见 test/LedgerPureTest.kt。
 * 与服务端 packages/core/src/facts.ts 的 FACT_DOMAINS 保持一致（六域 + kinds 映射）。
 */

/** 六域顺序（服务端 completeness 返回顺序也按它；UI 以服务端为准，本表负责图标/颜色等映射兜底）。 */
internal val LEDGER_ORDER = listOf("money", "schedule", "assets", "health", "people", "home")

/** 域 → 事实种类。schedule 域在服务端 FACT_DOMAINS 里 kinds 为空（日程由事务承载），UI 显示条数为 0。 */
internal fun factKindsOf(domain: String): List<String> = when (domain) {
    "money" -> listOf("money")
    "assets" -> listOf("asset_doc")
    "health" -> listOf("health")
    "people" -> listOf("person", "commitment")
    "home" -> listOf("place")
    else -> emptyList()
}

internal fun factMatchesDomain(f: Fact, domain: String): Boolean = f.kind in factKindsOf(domain)

/** 完整度 0..1；服务端无条目时 ratio 为 null → 视作 0；越界值折回区间。 */
internal fun ratioOf(ratio: Double?): Float =
    ratio?.takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 1f) ?: 0f

private const val DAY_MS = 86_400_000L

/** 到期标签：只说"还有几天"，不显示内部编号。at 可注入便于测试（默认当前时刻）。 */
internal fun dueLabel(dueAt: String?, at: Long = System.currentTimeMillis()): String? {
    val d = dueAt?.let { isoToMillis(it) } ?: return null
    // 按日历天数算（与 Today 页倒计时卡一致）：今天 9 点看下月 10 日 0 点到期，是「还有 23 天」不是 22 天
    val zone = java.time.ZoneId.systemDefault()
    val days = java.time.temporal.ChronoUnit.DAYS.between(
        java.time.Instant.ofEpochMilli(at).atZone(zone).toLocalDate(),
        java.time.Instant.ofEpochMilli(d).atZone(zone).toLocalDate(),
    ).toInt()
    return when {
        days >= 2 -> "还有 $days 天到期"
        days == 1 -> "明天到期"
        days == 0 -> "今天到期"
        else -> "已过期 ${-days} 天"
    }
}

/** ISO 时间（含带时区偏移的日期时间）→ 毫秒；解析失败返回 null（服务端存在 '明天' 这类非 ISO 值）。 */
internal fun isoToMillis(s: String): Long? {
    val p = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
    val trimmed = if (s.length > 19) s.substring(0, 19) else s
    return runCatching { p.parse(trimmed)?.time }.getOrNull()
}

/** 列表排序：有到期日的按到期升序排前，其余按更新时间倒序。 */
internal fun sortFactsByDue(list: List<Fact>): List<Fact> =
    list.sortedWith(
        Comparator { a, b ->
            val da = a.dueAt?.let { isoToMillis(it) }
            val db = b.dueAt?.let { isoToMillis(it) }
            when {
                da != null && db != null && da != db -> da.compareTo(db)
                da != null && db == null -> -1
                da == null && db != null -> 1
                else -> (isoToMillis(b.updatedAt) ?: 0L).compareTo(isoToMillis(a.updatedAt) ?: 0L)
            }
        },
    )

/** 域中文标题：与服务端 FACT_DOMAINS.title 一致，作为服务端数据缺失时的兜底。 */
internal fun domainTitle(domain: String): String = when (domain) {
    "money" -> "钱"
    "schedule" -> "日程"
    "assets" -> "证件资产"
    "health" -> "健康"
    "people" -> "人与承诺"
    "home" -> "家庭事务"
    else -> domain
}

/** 域排序：以 LEDGER_ORDER 为准（服务端本就按它返回，多出来的域排在后面）。 */
internal fun sortDomains(domains: List<com.hearth.core.model.FactDomain>): List<com.hearth.core.model.FactDomain> =
    domains.sortedBy { d -> LEDGER_ORDER.indexOf(d.domain).let { if (it < 0) LEDGER_ORDER.size else it } }

/** 点「钱」域时：没有档案、只有流水 → 去支出概况（列表会是空的）；有档案照常进列表。 */
internal fun opensFinance(d: com.hearth.core.model.FactDomain?): Boolean =
    d != null && d.domain == "money" && d.total == 0 && d.summary != null

/** 到期时间线行（详情页）：有 dueAt 给日期 + 相对天数；没有则明示"无到期日"。 */
internal fun dueRows(f: Fact, at: Long = System.currentTimeMillis()): List<AttrRow> {
    val d = f.dueAt
    return if (d == null) listOf(AttrRow("到期", "无到期日"))
    else listOf(AttrRow("到期", "${isoDay(d)}（${dueLabel(d, at) ?: d}）"))
}

/** 种类短标签（chip 用，不含内部术语）。 */
internal fun kindLabel(kind: String): String = when (kind) {
    "money" -> "钱"
    "asset_doc" -> "证件资产"
    "health" -> "健康"
    "person" -> "人"
    "commitment" -> "承诺"
    "place" -> "地点"
    else -> "其他"
}

/** attrs 键的中文标签；表里没有的键原样显示（值仍是人话时可用）。 */
internal val ATTR_LABELS: Map<String, String> = mapOf(
    "moneyKind" to "类型",
    "direction" to "方向",
    "currency" to "币种",
    "counterparty" to "对方",
    "category" to "分类",
    "accountTail" to "账号尾号",
    "docType" to "证件类型",
    "holder" to "持有人",
    "numberTail" to "证件尾号",
    "issuedAt" to "签发日期",
    "expiresAt" to "有效期至",
    "renewDate" to "续办日期",
    "healthKind" to "类型",
    "person" to "本人",
    "metric" to "指标",
    "value" to "数值",
    "unit" to "单位",
    "refRange" to "参考区间",
    "abnormal" to "异常",
    "measuredAt" to "测量时间",
    "relation" to "关系",
    "phoneTail" to "手机尾号",
    "note" to "备注",
    "who" to "谁",
    "toWhom" to "对谁",
    "what" to "事项",
    "name" to "名称",
    "placeKind" to "类型",
    "addressHint" to "地址",
    "dueDate" to "缴费截止",
)

/** 内部键不展示（来源标记、冲突指针等，见服务端 merge.ts 写入的 attrs 键）。 */
private val ATTR_SKIP =
    setOf("source", "conflictWith", "dueAt", "amountCents", "occurredAt", "confidence", "status", "kind", "title")

private val DAY_TEXT = Regex("\\d{4}-\\d{2}-\\d{2}([T ].*)?")

internal data class AttrRow(val label: String, val value: String)

/** 关键字段行：按 attrs 原顺序挑可展示的；"source"/"conflictWith" 等内部键跳过；布尔/数字转人话。 */
internal fun attrsRows(f: Fact, skip: Set<String> = ATTR_SKIP): List<AttrRow> =
    f.attrs.mapNotNull { (k, v) ->
        if (k in skip) return@mapNotNull null
        val text = jsonCell(v) ?: return@mapNotNull null
        if (text.isBlank()) return@mapNotNull null
        // 带时区的 ISO 时间戳截成 YYYY-MM-DD——"到期"专卡已展示完整日期，这里只留人能读的
        val shown = DAY_TEXT.find(text)?.takeIf { it.range.first == 0 }?.let { text.take(10) } ?: text
        AttrRow(label = ATTR_LABELS[k] ?: k, value = shown)
    }

/** JsonElement → 展示文本：字符串原样、数字/布尔转文本、对象数组不展示（结构留给以后）。 */
internal fun jsonCell(v: kotlinx.serialization.json.JsonElement?): String? = when (v) {
    null -> null
    is kotlinx.serialization.json.JsonNull -> null
    is kotlinx.serialization.json.JsonPrimitive -> when {
        v.isString -> v.content
        v.content == "true" -> "是"
        v.content == "false" -> "否"
        else -> v.content
    }
    else -> null
}

/** 钱数文案：分 → 元，两位小数，千分位；正数为支出方向另说，这里只做格式化。 */
internal fun moneyText(amountCents: Long): String =
    NumberFormat.getCurrencyInstance(Locale.CHINA).format(amountCents / 100.0)

/** 日期输入 "YYYY-MM-DD" → 服务端可解析的 ISO（+08:00 零点）；不合式返回 null。 */
internal fun dateInputToIso(input: String): String? {
    val t = input.trim()
    if (!Regex("""\d{4}-\d{2}-\d{2}""").matches(t)) return null
    val p = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
        isLenient = false
        timeZone = TimeZone.getTimeZone("Asia/Shanghai")
    }
    val d = runCatching { p.parse(t) }.getOrNull() ?: return null
    // 再格式化一次防止 2026-02-30 这类日期被滚动解析
    if (p.format(d) != t) return null
    return "${t}T00:00:00+08:00"
}

/** ISO 时间 → "YYYY-MM-DD"（详情/编辑回填用）；解析失败原样返回。 */
internal fun isoDay(s: String): String {
    val ms = isoToMillis(s) ?: return s
    val f = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("Asia/Shanghai") }
    return f.format(Date(ms))
}
