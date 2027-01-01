package com.hearth.core.data.brain

import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

/**
 * 月度回顾（升级报告 01 U3）：上个月家里的账、办完的事、新设的提醒——数字全由这里的代码算，
 * 模型只写一句结论，而且这一句里出现的每个数字都必须是这里算出来的（[checkSentence]）。
 *
 * 口径（与「我的账本」、花销统计同源）：
 * - 窗口 [上月 1 日 00:00, 本月 1 日 00:00)，系统时区；
 * - 流水：[ToolRegistry.txnRows]（时间 = due ?: createdAt），dir=out 为支出、in 为收入，单位分；
 * - 办完的事：matter status=done、updatedAt 落在窗口、不是日记（mkind≠diary），与周 / 月复盘一致；
 * - 新设提醒：createdAt 落在窗口（重复提醒的到点时间会前移，按到点数不稳定）。
 *
 * 数据来源可替换（F3 接入点）：本机算出 [MonthStats]；以后 ai_faminy_llm 的 F3（家里本地模型写的月度家庭回顾）
 * 经 hearthd outbox 推到手机（HomeBridge.pullOutbox 识别 kind=monthly_review → 落成本机 rec），
 * 由 [pick] 决定用哪一句：只有家里那份的数字和本机现算的一模一样、句子也过 [checkSentence]，才换成家里的句子。
 * 数字永远以本机账本为准。届时在 contracts/x3 登记 outbox 条目结构。
 */
data class MonthStats(
    /** YYYY-MM；手动「本月」（近 30 天）时为「近30天」 */
    val period: String,
    val fromMillis: Long,
    val toMillis: Long,
    val outCents: Long,
    val inCents: Long,
    val outCount: Int,
    val inCount: Int,
    /** 前一个同长窗口的支出（环比用） */
    val prevOutCents: Long,
    val topCategories: List<CategoryTotal>,
    val doneMatters: Int,
    val newReminders: Int,
) {
    /** 数字指纹：模型句子是对着这组数字写的；数字变了（补记了一笔）就不再用那句。 */
    fun key(): String = listOf(period, outCents, inCents, outCount, inCount, prevOutCents, doneMatters, newReminders).joinToString("|")

    val isEmpty: Boolean get() = outCount == 0 && inCount == 0 && doneMatters == 0 && newReminders == 0

    /** 月份的中文短名：2026-10 → 10月。 */
    val monthLabel: String get() = period.substringAfter('-', period).trimStart('0').let { if (it.isEmpty() || !period.contains('-')) period else "${it}月" }
}

/** 一份月度回顾：数字 + 一句话 + 句子出自哪（brain / rule / hub）。 */
data class MonthlyReviewData(val stats: MonthStats, val sentence: String?, val origin: String)

object MonthlyReview {
    fun window(period: YearMonth, zone: ZoneId): Pair<Long, Long> =
        period.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli() to period.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()

    /** 上一个自然月。 */
    fun lastMonth(nowMillis: Long, zone: ZoneId): YearMonth = YearMonth.from(Instant.ofEpochMilli(nowMillis).atZone(zone)).minusMonths(1)

    fun compute(
        label: String,
        from: Long,
        to: Long,
        prevFrom: Long,
        txns: List<TxnRow>,
        doneMatters: List<Rec>,
        reminderCreatedAt: List<Long>,
    ): MonthStats {
        val cur = txns.filter { it.atMillis in from until to }
        val out = cur.filter { it.dir == "out" }
        val inc = cur.filter { it.dir == "in" }
        val prev = txns.filter { it.dir == "out" && it.atMillis in prevFrom until from }.sumOf { it.amountCents }
        val cats = out.groupBy { it.category }.map { (k, v) -> CategoryTotal(k, v.sumOf { it.amountCents }, v.size) }
            .sortedByDescending { it.cents }.take(3)
        return MonthStats(
            period = label, fromMillis = from, toMillis = to,
            outCents = out.sumOf { it.amountCents }, inCents = inc.sumOf { it.amountCents },
            outCount = out.size, inCount = inc.size, prevOutCents = prev, topCategories = cats,
            doneMatters = doneMatters.count { it.updatedAt in from until to && it.s("mkind") != "diary" },
            newReminders = reminderCreatedAt.count { it in from until to },
        )
    }

    /** 环比（百分比，取整）；上期没支出时 null。 */
    fun changePct(s: MonthStats): Int? =
        if (s.prevOutCents <= 0) null else Math.round((s.outCents - s.prevOutCents) * 100.0 / s.prevOutCents).toInt()

    /** 句子里允许出现的数字（也就是给模型看的全部数字）。 */
    fun allowedNumbers(s: MonthStats): Set<String> = buildSet {
        s.period.split('-').forEach { add(norm(it)) }
        listOf(s.outCents, s.inCents, s.prevOutCents, kotlin.math.abs(s.outCents - s.prevOutCents)).forEach { add(norm(SpendingMath.yuan(it))) }
        listOf(s.outCount, s.inCount, s.doneMatters, s.newReminders).forEach { add(it.toString()) }
        s.topCategories.forEach { add(norm(SpendingMath.yuan(it.cents))); add(it.count.toString()) }
        changePct(s)?.let { add(kotlin.math.abs(it).toString()) }
        add("30")
    }

    /** 交给模型的输入：全是展示好的文字，模型不必（也不许）自己算。 */
    fun promptFacts(s: MonthStats): String = buildString {
        append("月份：${s.monthLabel}\n")
        append("支出：${SpendingMath.yuan(s.outCents)} 元（${s.outCount} 笔）\n")
        append("收入：${SpendingMath.yuan(s.inCents)} 元（${s.inCount} 笔）\n")
        changePct(s)?.let { append("和上个月比：${if (it >= 0) "多" else "少"} ${kotlin.math.abs(it)}%（上月 ${SpendingMath.yuan(s.prevOutCents)} 元）\n") }
        if (s.topCategories.isNotEmpty()) append("花得最多：").append(s.topCategories.joinToString("、") { "${it.category} ${SpendingMath.yuan(it.cents)} 元" }).append("\n")
        append("办完的事：${s.doneMatters} 件\n新设提醒：${s.newReminders} 条")
    }

    /** 模型没写或写得不合格时用的句子（≤ 40 字）。 */
    fun ruleSentence(s: MonthStats): String {
        val m = s.monthLabel
        val pct = changePct(s)
        val money = when {
            s.outCount == 0 -> "${m}没有记账"
            pct != null && kotlin.math.abs(pct) >= 10 -> "${m}花了 ${SpendingMath.yuan(s.outCents)} 元，比上月${if (pct > 0) "多" else "少"} ${kotlin.math.abs(pct)}%"
            else -> "${m}花了 ${SpendingMath.yuan(s.outCents)} 元"
        }
        val done = if (s.doneMatters > 0) "，办完 ${s.doneMatters} 件事" else ""
        return ValueRules.headline("$money$done", 40)
    }

    private val BANNED = Regex("建议您|您|亲|哦|呢～|根据|以下是|要不要|需要的话|温馨提示|！！|[A-Za-z]{4,}")
    private val NUM = Regex("\\d+(?:\\.\\d+)?")

    /** 模型写的那一句：单句、≤ 40 字、不客套不反问、每个数字都在 [allowedNumbers] 里。不合格返回 null。 */
    fun checkSentence(raw: String?, s: MonthStats): String? {
        val t = raw?.trim()?.trim('"', '“', '”')?.takeIf { it.isNotEmpty() } ?: return null
        if (t.length > 40 || t.contains('\n')) return null
        if (t.dropLast(1).any { it in "。！？!?" }) return null
        if (t.endsWith("？") || t.endsWith("?")) return null
        if (BANNED.containsMatchIn(t)) return null
        val ok = allowedNumbers(s)
        if (NUM.findAll(t).any { norm(it.value) !in ok }) return null
        return t
    }

    /** 本机版与家里版（F3）二选一：数字以本机为准，家里的句子只在数字完全一致且合格时才用。 */
    fun pick(local: MonthlyReviewData, hub: MonthlyReviewData?): MonthlyReviewData {
        if (hub == null || hub.stats.key() != local.stats.key()) return local
        val s = checkSentence(hub.sentence, local.stats) ?: return local
        return local.copy(sentence = s, origin = "hub")
    }

    private fun norm(n: String): String = n.toDoubleOrNull()?.let { if (it == Math.floor(it)) it.toLong().toString() else it.toString() } ?: n
}
