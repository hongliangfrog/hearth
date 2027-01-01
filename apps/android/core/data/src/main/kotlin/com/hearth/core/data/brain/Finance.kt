package com.hearth.core.data.brain

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class TxnRow(
    val atMillis: Long,
    val amountCents: Long,
    val dir: String,
    val merchant: String,
    val category: String,
    val dedupe: String,
)

/** 支付宝 / 微信 / 银行账单文件导入（ODA M4-16）。CSV 解析，表头自动识别，GBK 或 UTF-8 都认。 */
object CsvImport {
    private val FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val FMT2 = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    fun parseBytes(bytes: ByteArray, zone: ZoneId = ZoneId.systemDefault()): List<TxnRow> {
        val utf8 = parse(String(bytes, Charsets.UTF_8), zone)
        if (utf8.isNotEmpty()) return utf8
        return parse(String(bytes, charset("GBK")), zone)
    }

    fun parse(content: String, zone: ZoneId = ZoneId.systemDefault()): List<TxnRow> {
        val lines = content.removePrefix("\uFEFF").lines()
        val headerIdx = lines.indexOfFirst { it.contains("交易时间") && (it.contains("金额") || it.contains("收/支")) }
        if (headerIdx < 0) return emptyList()
        val header = splitCsv(lines[headerIdx]).map { it.trim() }
        fun col(vararg names: String) = header.indexOfFirst { h -> names.any { h.startsWith(it) } }
        val iTime = col("交易时间"); val iParty = col("交易对方"); val iItem = col("商品说明", "商品")
        val iDir = col("收/支"); val iAmt = col("金额"); val iCat = col("交易分类", "交易类型"); val iStatus = col("交易状态", "当前状态")
        if (iTime < 0 || iAmt < 0) return emptyList()
        val out = mutableListOf<TxnRow>()
        for (line in lines.drop(headerIdx + 1)) {
            if (line.isBlank()) continue
            val f = splitCsv(line)
            if (f.size <= iAmt) continue
            val dir = when (f.getOrNull(iDir)?.trim()) { "支出" -> "out"; "收入" -> "in"; else -> continue }
            val status = f.getOrNull(iStatus)?.trim().orEmpty()
            if (status.contains("失败") || status.contains("关闭") || status.contains("未支付")) continue
            val amt = f[iAmt].replace("¥", "").replace("￥", "").replace(",", "").trim().toDoubleOrNull() ?: continue
            val at = parseTime(f[iTime].trim(), zone) ?: continue
            val party = f.getOrNull(iParty)?.trim().orEmpty()
            val item = f.getOrNull(iItem)?.trim().orEmpty()
            val cat = Extractors.categoryOf("$party $item ${f.getOrNull(iCat).orEmpty()}")
            val cents = Math.round(amt * 100)
            out += TxnRow(at, cents, dir, party.ifBlank { item }.ifBlank { "未知" }, cat, "txn-import:$at:$cents:$dir:${party.take(8)}")
        }
        return out
    }

    private fun parseTime(s: String, zone: ZoneId): Long? =
        runCatching { LocalDateTime.parse(s, FMT).atZone(zone).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching { LocalDateTime.parse(s, FMT2).atZone(zone).toInstant().toEpochMilli() }.getOrNull()

    fun splitCsv(line: String): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        var q = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' && q && i + 1 < line.length && line[i + 1] == '"' -> { sb.append('"'); i++ }
                c == '"' -> q = !q
                c == ',' && !q -> { out += sb.toString(); sb.clear() }
                else -> sb.append(c)
            }
            i++
        }
        out += sb.toString()
        return out
    }
}

data class CategoryTotal(val category: String, val cents: Long, val count: Int)
data class SpendingSummary(
    val days: Int,
    val outCents: Long,
    val inCents: Long,
    val byCategory: List<CategoryTotal>,
    val prevOutCents: Long,
    /** 与上一个同长周期比，null 表示上一周期没数据 */
    val changeRatio: Double?,
)

/** 花销数学：数字全由代码算，模型只负责解释（原则 5）。 */
object SpendingMath {
    fun summarize(rows: List<TxnRow>, nowMillis: Long, days: Int): SpendingSummary {
        val span = days * 86_400_000L
        val cur = rows.filter { it.atMillis in (nowMillis - span)..nowMillis }
        val prev = rows.filter { it.atMillis in (nowMillis - 2 * span) until (nowMillis - span) }
        val outCur = cur.filter { it.dir == "out" }
        val outPrev = prev.filter { it.dir == "out" }.sumOf { it.amountCents }
        val total = outCur.sumOf { it.amountCents }
        val cats = outCur.groupBy { it.category }.map { (k, v) -> CategoryTotal(k, v.sumOf { it.amountCents }, v.size) }.sortedByDescending { it.cents }
        return SpendingSummary(
            days, total, cur.filter { it.dir == "in" }.sumOf { it.amountCents }, cats, outPrev,
            if (outPrev > 0) (total - outPrev).toDouble() / outPrev else null,
        )
    }

    /**
     * 一段固定的日子（[fromMillis]..[toMillis]，含两头），和它前面同样长的一段比。用于「上个月」：
     * 以前只有「最近 N 天」，11 月 20 日问上个月，模型只能拿最近 30 天凑，还把日期范围说错（电脑端回放 20261101）。
     */
    fun summarizeRange(rows: List<TxnRow>, fromMillis: Long, toMillis: Long): SpendingSummary {
        val span = toMillis - fromMillis + 1
        val cur = rows.filter { it.atMillis in fromMillis..toMillis }
        val prev = rows.filter { it.atMillis in (fromMillis - span) until fromMillis }
        val outCur = cur.filter { it.dir == "out" }
        val outPrev = prev.filter { it.dir == "out" }.sumOf { it.amountCents }
        val total = outCur.sumOf { it.amountCents }
        val cats = outCur.groupBy { it.category }.map { (k, v) -> CategoryTotal(k, v.sumOf { it.amountCents }, v.size) }.sortedByDescending { it.cents }
        return SpendingSummary(
            (span / 86_400_000L).toInt().coerceAtLeast(1), total, cur.filter { it.dir == "in" }.sumOf { it.amountCents }, cats, outPrev,
            if (outPrev > 0) (total - outPrev).toDouble() / outPrev else null,
        )
    }

    /** 这段时间花得最多的几个商户（支出），给「外卖 / 美团花了多少」这类问题用：分类里没有「外卖」，商户名里有。 */
    fun topMerchants(rows: List<TxnRow>, fromMillis: Long, toMillis: Long, k: Int = 3): List<CategoryTotal> =
        rows.filter { it.dir == "out" && it.atMillis in fromMillis..toMillis && it.merchant.isNotBlank() }
            .groupBy { it.merchant.trim() }.map { (m, v) -> CategoryTotal(m, v.sumOf { it.amountCents }, v.size) }
            .sortedByDescending { it.cents }.take(k)

    /** 某类本周花销 vs 前 4 周每周均值，用于异常检测。返回 (本周, 均值)。 */
    fun weekVsAverage(rows: List<TxnRow>, category: String, nowMillis: Long): Pair<Long, Long> {
        val week = 7 * 86_400_000L
        val thisWeek = rows.filter { it.dir == "out" && it.category == category && it.atMillis > nowMillis - week }.sumOf { it.amountCents }
        val prior = (1..4).map { i ->
            rows.filter { it.dir == "out" && it.category == category && it.atMillis in (nowMillis - (i + 1) * week) until (nowMillis - i * week) }.sumOf { it.amountCents }
        }
        return thisWeek to (prior.sum() / 4)
    }

    /** 周期扣费（订阅、会员、保费）：同一商户、金额相差 ≤ 10%，至少 2 次，间隔像按月（25–35 天）或按年（355–375 天）。 */
    data class Recurring(val merchant: String, val cents: Long, val period: String, val count: Int, val lastMillis: Long, val nextMillis: Long) {
        /** 折算成每月花多少（按年的除以 12）。 */
        val monthlyCents: Long get() = if (period == "year") cents / 12 else cents
    }

    private val GENERIC_PARTY = Regex("^(支出|收入|未知|消费|转账|ATM|取款|.*银行)$")

    fun recurring(rows: List<TxnRow>, nowMillis: Long): List<Recurring> {
        val day = 86_400_000L
        val out = mutableListOf<Recurring>()
        val byMerchant = rows.filter { it.dir == "out" && it.merchant.isNotBlank() && !GENERIC_PARTY.matches(it.merchant) }
            .filter { it.category != "餐饮" && it.category != "交通" } // 天天吃饭、打车不算订阅
            .groupBy { it.merchant.trim() }
        for ((m, list) in byMerchant) {
            val s = list.sortedBy { it.atMillis }
            if (s.size < 2) continue
            val last = s.last()
            val similar = s.filter { kotlin.math.abs(it.amountCents - last.amountCents) * 10 <= last.amountCents }
            if (similar.size < 2) continue
            val gaps = similar.zipWithNext { a, b -> (b.atMillis - a.atMillis) / day }
            val period = when {
                gaps.all { it in 25..35 } -> "month"
                gaps.all { it in 355..375 } -> "year"
                else -> continue
            }
            val next = last.atMillis + (if (period == "month") 30 else 365) * day
            // 停了的不算：按月的超过 45 天没再扣、按年的超过 400 天
            if (nowMillis - last.atMillis > (if (period == "month") 45 else 400) * day) continue
            out += Recurring(m, last.amountCents, period, similar.size, last.atMillis, next)
        }
        return out.sortedByDescending { it.monthlyCents }
    }

    /** 一笔大额支出：≥ 1000 元，且是这一类过去 90 天单笔中位数的 5 倍以上（新类别只看 ≥ 3000 元）。只看近 2 天。 */
    fun largeCharges(rows: List<TxnRow>, nowMillis: Long): List<TxnRow> {
        val day = 86_400_000L
        val recent = rows.filter { it.dir == "out" && it.atMillis > nowMillis - 2 * day }
        return recent.filter { r ->
            if (r.amountCents < 100_000) return@filter false
            val hist = rows.filter { it.dir == "out" && it.category == r.category && it.atMillis in (nowMillis - 90 * day) until (nowMillis - 2 * day) }
                .map { it.amountCents }.sorted()
            if (hist.size < 3) r.amountCents >= 300_000 else r.amountCents >= hist[hist.size / 2] * 5
        }
    }

    fun yuan(cents: Long): String = if (cents % 100 == 0L) "${cents / 100}" else "%.2f".format(cents / 100.0)

    fun dayStr(millis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(millis).atZone(zone).toLocalDate().toString()
}
