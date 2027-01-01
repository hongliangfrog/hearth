package com.hearth.feature.butler

import com.hearth.core.model.StewardRun
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** “本轮读取”卡的内容（纯数据，便于测试）。 */
data class Readout(
    /** 结论：一句话说清管家这一轮干了什么 */
    val headline: String,
    /** 说明：读了多少条、动了几次手；没读到时给原因 */
    val detail: String,
    /** 几点几分（或“刚刚”“5 分钟前”） */
    val whenText: String,
    /** 状态标签：进行中 / 已完成 / 没成功 / 没有新东西 */
    val statusLabel: String,
    /** done / running / failed / idle，界面据此选颜色 */
    val status: String,
)

/**
 * 从管家最近一次运行生成“本轮读取”。没有运行记录返回 null（卡片不显示）。
 * 只看 startedAt 最新的一条；summary 原样当说明，没有就用数字。
 */
fun readoutOf(runs: List<StewardRun>, now: Instant, zone: ZoneId): Readout? {
    val run = runs.maxByOrNull { parseInstant(it.startedAt) ?: Instant.EPOCH } ?: return null
    val at = parseInstant(run.startedAt)
    val whenText = at?.let { relativeText(it, now, zone) } ?: ""
    val numbers = buildList {
        add("读了 ${run.observations} 条")
        if (run.toolCalls > 0) add("动手 ${run.toolCalls} 次")
    }.joinToString("，")
    val summary = run.summary?.trim()?.takeIf { it.isNotEmpty() }
    return when (run.status) {
        "running" -> Readout("管家正在看", summary ?: "正在读取新内容，稍后给你结果", whenText, "进行中", "running")
        "failed" -> Readout(
            "这一轮没成功",
            summary ?: "读取中断了，下一轮会自动重试",
            whenText,
            "没成功",
            "failed",
        )
        "idle" -> Readout("这一轮没有新东西", summary ?: "没有新的通知、短信或日历变化", whenText, "没有新东西", "idle")
        else -> Readout(
            headline = if (run.observations > 0) "这一轮读了 ${run.observations} 条新内容" else "这一轮没有新东西",
            detail = summary ?: numbers,
            whenText = whenText,
            statusLabel = if (run.observations > 0) "已完成" else "没有新东西",
            status = if (run.observations > 0) "done" else "idle",
        )
    }
}

internal fun parseInstant(text: String): Instant? = runCatching { Instant.parse(text) }.getOrNull()
    ?: runCatching { java.time.OffsetDateTime.parse(text).toInstant() }.getOrNull()

/** 刚刚 / N 分钟前 / 今天 HH:mm / M月d日 HH:mm */
internal fun relativeText(at: Instant, now: Instant, zone: ZoneId): String {
    val minutes = Duration.between(at, now).toMinutes()
    if (minutes < 0) return "刚刚"
    if (minutes < 1) return "刚刚"
    if (minutes < 60) return "${minutes} 分钟前"
    val local = at.atZone(zone)
    val today = now.atZone(zone).toLocalDate()
    return if (local.toLocalDate() == today) {
        "今天 " + local.format(DateTimeFormatter.ofPattern("HH:mm"))
    } else {
        local.format(DateTimeFormatter.ofPattern("M月d日 HH:mm"))
    }
}
