package com.hearth.feature.butler

import com.hearth.core.network.Review
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.util.Locale

/*
 * 助手主页（docs/UI_REDESIGN.md 5.5）的纯逻辑：陪伴天数、日记卡。
 */

/**
 * “从2026年9月25日起陪伴 frog” / “从2026年9月25日起陪伴小明” / 主人名字没设（本机默认「我」）时“…起陪伴你”。
 * 中文名前不留空格，拉丁字母名前留一个（中英文之间的习惯间距）。
 */
fun companionLine(since: LocalDate?, name: String): String {
    val who = name.trim().takeUnless { it.isEmpty() || it == "我" || it == "你" } ?: "你"
    val sep = if (who.first().let { it.isLetterOrDigit() && it.code < 128 }) " " else ""
    return if (since == null) "刚刚认识$sep$who" else "从${since.year}年${since.monthValue}月${since.dayOfMonth}日起陪伴$sep$who"
}

/** 陪伴了多少天（当天算第 1 天）。 */
fun companionDays(since: LocalDate?, today: LocalDate): Int =
    if (since == null) 0 else (java.time.temporal.ChronoUnit.DAYS.between(since, today).toInt() + 1).coerceAtLeast(1)

/** 一张日记卡：日期小方块（星期缩写 + 日）、标题、摘要。 */
data class DiaryCard(
    val id: String,
    /** MON / TUE … */
    val weekday: String,
    val day: Int,
    val title: String,
    val summary: String,
    val kind: String,
)

// 中文界面写「周六」（以前是英文 SAT / THU）
private fun ZonedDateTime.weekdayAbbr(): String = "周" + "一二三四五六日"[dayOfWeek.value - 1]

/**
 * 把复盘转成日记卡：
 * - 每日、每周复盘优先，其次每月与事务复盘；
 * - 标题取复盘标题，摘要取正文第一段去掉 Markdown 符号后的前 90 字；
 * - 最新的在前，最多 [limit] 张。
 */
fun diaryCards(reviews: List<Review>, zone: ZoneId, limit: Int = 8): List<DiaryCard> =
    reviews
        .sortedByDescending { it.createdAt }
        .mapNotNull { r ->
            val at = runCatching { java.time.Instant.parse(r.createdAt).atZone(zone) }.getOrNull() ?: return@mapNotNull null
            r to DiaryCard(
                id = r.id,
                weekday = at.weekdayAbbr(),
                day = at.dayOfMonth,
                title = r.title.trim().take(28),
                summary = plainSummary(r.body, 90),
                kind = r.kind,
            )
        }
        // 先按“日记类优先”选出前 limit 张（稳定排序，同类里最新在前），再整体按时间倒序展示
        .sortedBy { (r, _) -> if (r.kind == "daily" || r.kind == "weekly") 0 else 1 }
        .take(limit)
        .sortedByDescending { (r, _) -> r.createdAt }
        .map { it.second }

/** 去掉 Markdown 标记后的第一段摘要。 */
fun plainSummary(markdown: String, max: Int): String {
    val first = markdown.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() && !it.all { ch -> ch == '-' || ch == '=' || ch == '#' || ch == '|' } }
        .orEmpty()
    val cleaned = first
        .replace(Regex("^#{1,6}\\s*"), "")
        .replace(Regex("^[-*+]\\s+"), "")
        .replace(Regex("^\\d+[.、)]\\s*"), "")
        .replace("**", "")
        .replace("`", "")
        .replace(Regex("\\[(.*?)]\\(.*?\\)"), "$1")
        .trim()
    return if (cleaned.length > max) cleaned.take(max).trimEnd('，', ',', '；', ';', '。') + "……" else cleaned
}

/** 助手名字：空白时退回默认。 */
fun assistantDisplayName(name: String?): String = name?.trim()?.takeIf { it.isNotEmpty() } ?: "Hearth"

/** 风格的中文名（编辑面板用）。 */
fun styleLabel(style: String): String = when (style) {
    "warm" -> "温暖"
    "playful" -> "俏皮"
    "formal" -> "稳重"
    else -> "简约"
}

val ASSISTANT_STYLES = listOf("concise", "warm", "playful", "formal")

/** E1-11：送达健康一行（label + 值 + 是否健康；null=未知/暂无数据）。 */
data class HealthRow(val label: String, val value: String, val ok: Boolean?)

/**
 * 送达健康四项（EVOLUTION_TODO E1-11）：p95、精确闹钟、电池白名单、值班。
 * 纯函数，数据由调用方注入，便于单测。p95 的合格线是 E1 出口要求的"通知 ≤ 10 秒"。
 */
fun deliveryHealth(
    p95Ms: Long?,
    samples: Int,
    exactAlarms: Boolean,
    batteryWhitelisted: Boolean,
    onDuty: Boolean,
): List<HealthRow> {
    val lag = if (p95Ms == null || samples <= 0) {
        HealthRow("通知送达", "还没有数据（收到几条提醒后才有）", null)
    } else if (p95Ms <= 10_000) {
        HealthRow("通知送达", "一般 ${fmtSec(p95Ms)}内送到", true)
    } else {
        HealthRow("通知送达", "偏慢，有时要 ${fmtSec(p95Ms)}", false)
    }
    return listOf(
        lag,
        HealthRow("精确闹钟", if (exactAlarms) "已允许" else "未允许，去设置", exactAlarms),
        HealthRow("电池白名单", if (batteryWhitelisted) "已加入" else "未加入，省电可能杀值班", batteryWhitelisted),
        HealthRow("管家值班", if (onDuty) "值班中" else "未开启", onDuty),
    )
}

private fun fmtSec(ms: Long): String = if (ms < 1000) "${ms} 毫秒" else "${ms / 1000.0} 秒".replace(".0 秒", " 秒")
