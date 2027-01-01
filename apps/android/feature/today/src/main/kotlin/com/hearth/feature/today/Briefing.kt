package com.hearth.feature.today

import com.hearth.core.designsystem.component.TimelineNode
import com.hearth.core.model.CalendarEvent
import com.hearth.core.model.Reminder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/*
 * Today 页的简报卡（docs/UI_REDESIGN.md 5.1）。
 * 一张卡 = 分类标签 + 结论 + 说明 + 内容块 + 按钮。这里只做纯计算，界面在 BriefCard.kt。
 */

/** 一天里的简报时段。 */
enum class BriefPeriod(val label: String) {
    Morning("晨间简报"),
    Noon("午间简报"),
    Evening("晚间简报"),
    Night("睡前回顾"),
}

fun briefPeriod(hour: Int): BriefPeriod = when (hour) {
    in 5..10 -> BriefPeriod.Morning
    in 11..16 -> BriefPeriod.Noon
    in 17..21 -> BriefPeriod.Evening
    else -> BriefPeriod.Night
}

/** 偏好里存的键（小写枚举名）。 */
val BriefPeriod.keyName: String get() = name.lowercase()

/** 简报设置抽屉里能开关的那三段（睡前回顾不单独关）。 */
val togglablePeriods: List<BriefPeriod> = listOf(BriefPeriod.Morning, BriefPeriod.Noon, BriefPeriod.Evening)

/**
 * Today 顶部的时段标题（需求 11.6）：主人关掉那一段就不显示，
 * 但时段本身照算（下面的内容不受影响）。睡前回顾没开关，一直显示。
 */
fun briefHeading(period: BriefPeriod, enabled: Set<String>): String? =
    if (period == BriefPeriod.Night || period.keyName in enabled) period.label else null

/**
 * Today 的标题：按时间问候，带上主人的名字（「下午好，宏亮」）。
 * 名字没设（本机模式默认是「我」「你」）就只问候，不出现「下午好，我」。
 */
fun greeting(hour: Int, name: String?): String {
    // 分段和 briefPeriod 对齐：标题下面那行写着「晚间简报」时，上面不能还是「下午好」
    val hello = when (hour) {
        in 5..10 -> "早上好"
        in 11..12 -> "中午好"
        in 13..16 -> "下午好"
        in 17..21 -> "晚上好"
        else -> "夜深了"
    }
    val who = name?.trim()?.takeIf { it.isNotEmpty() && it != "我" && it != "你" }
    return if (who != null) "$hello，$who" else hello
}

/** 时间线简报：结论 + 说明 + 节点 + 建议的一键动作。 */
data class TimelineBrief(
    val headline: String,
    val detail: String,
    val nodes: List<TimelineNode>,
    val action: BriefAction?,
)

/** 简报卡上的主按钮。 */
sealed interface BriefAction {
    val label: String

    /** 把逾期的事推到今晚 / 明早 */
    data class SnoozeOverdue(val preset: SnoozePreset, override val label: String) : BriefAction

    /** 完成下一件提醒 */
    data class CompleteNext(val reminder: Reminder, override val label: String) : BriefAction

    /** 打开提醒列表 */
    data class OpenReminders(override val label: String) : BriefAction
}

private val HM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
/** 过期多少天以上算「很久以前的事」，不再占首页 */
internal const val STALE_DAYS = 7L

private fun instant(iso: String): Instant? = runCatching { Instant.parse(iso) }.getOrNull()

/** 节点：逾期的提醒、今天的日程、今天的提醒，最多 5 个；最靠近现在的未来节点标为当前。 */
internal fun timelineNodes(
    reminders: List<Reminder>,
    events: List<CalendarEvent>,
    now: Instant,
    zone: ZoneId,
    limit: Int = 5,
): List<TimelineNode> {
    val today = now.atZone(zone).toLocalDate()
    data class Item(val at: Instant, val title: String, val allDay: Boolean)

    val items = buildList {
        reminders.forEach { r ->
            val at = instant(r.dueAt) ?: return@forEach
            val d = at.atZone(zone).toLocalDate()
            // 最近一周逾期的，或今天剩下的（过期一周以上的不再占时间线，见 computeTimelineBrief 的「更早」一句）
            if ((at.isBefore(now) && at.isAfter(now.minusSeconds(STALE_DAYS * 86_400L))) || d == today) add(Item(at, r.title, false))
        }
        events.forEach { e ->
            val at = instant(e.startAt) ?: return@forEach
            if (at.atZone(zone).toLocalDate() == today) add(Item(at, e.title, e.allDay))
        }
    }.sortedBy { it.at }

    // 保留全部逾期 + 今天的；超出上限时优先留下“当前及之后”的
    val firstFuture = items.indexOfFirst { !it.at.isBefore(now) }
    val picked = if (items.size <= limit) items else {
        val start = (if (firstFuture < 0) items.size - limit else (firstFuture - 1).coerceAtLeast(0)).coerceAtMost(items.size - limit)
        items.subList(start, start + limit)
    }
    val currentIdx = picked.indexOfFirst { !it.at.isBefore(now) }
    return picked.mapIndexed { i, it ->
        val past = it.at.isBefore(now)
        TimelineNode(
            title = it.title,
            subtitle = when {
                it.allDay -> "全天"
                past -> it.at.atZone(zone).let { t -> if (t.toLocalDate() == now.atZone(zone).toLocalDate()) "已逾期 · ${t.format(HM)}" else "已逾期 · ${t.monthValue}月${t.dayOfMonth}日" }
                i == currentIdx -> "${whenLabel(it.at, now, zone)}"
                else -> it.at.atZone(zone).format(HM)
            },
            current = i == currentIdx,
            past = past,
        )
    }
}

/**
 * 今日时间线简报。
 * - 有逾期：结论“N 件事已经过了时间”，按钮“逾期的推到今晚”（晚上 8 点后为“推到明早”）；
 * - 否则有下一件：结论“下一件：xxx”，按钮“完成”（提醒）或“看提醒”；
 * - 什么都没有：结论“今天没有安排”，无按钮。
 */
fun computeTimelineBrief(
    reminders: List<Reminder>,
    events: List<CalendarEvent>,
    pendingCount: Int,
    now: Instant,
    zone: ZoneId,
): TimelineBrief {
    val nodes = timelineNodes(reminders, events, now, zone)
    val staleLine = now.minusSeconds(STALE_DAYS * 86_400L)
    val allOverdue = reminders.filter { r -> instant(r.dueAt)?.isBefore(now) == true }
    // 过期一周以上的：不算进「有 N 件事已经过了时间」，只提一句在哪能看到（首页别变成欠账清单）
    val overdue = allOverdue.filter { r -> instant(r.dueAt)?.isAfter(staleLine) == true }
    val stale = allOverdue.size - overdue.size
    val hour = now.atZone(zone).hour
    val next = nodes.firstOrNull { it.current }

    if (overdue.isNotEmpty()) {
        val preset = if (hour >= 20) SnoozePreset.TomorrowMorning else SnoozePreset.Tonight
        return TimelineBrief(
            headline = "有 ${overdue.size} 件事已经过了时间",
            detail = buildString {
                append("最早的是「${overdue.minByOrNull { it.dueAt }?.title.orEmpty()}」。")
                if (stale > 0) append("另有 $stale 件过期一周以上，在「任务」里。")
                if (pendingCount > 0) append("另有 $pendingCount 件等你确认。")
            },
            nodes = nodes,
            action = BriefAction.SnoozeOverdue(preset, if (preset == SnoozePreset.Tonight) "逾期的推到今晚" else "逾期的推到明早"),
        )
    }
    if (next != null) {
        val nextReminder = reminders
            .filter { r -> instant(r.dueAt)?.let { !it.isBefore(now) } == true && r.title == next.title }
            .minByOrNull { it.dueAt }
        return TimelineBrief(
            headline = "下一件：${next.title}",
            detail = buildString {
                append("${next.subtitle.orEmpty()}。".replace("。。", "。"))
                val left = nodes.count { !it.past } - 1
                if (left > 0) append("之后还有 $left 件。")
                if (pendingCount > 0) append("另有 $pendingCount 件等你确认。")
            },
            nodes = nodes,
            action = if (nextReminder != null) BriefAction.CompleteNext(nextReminder, "办完了") else BriefAction.OpenReminders("看全部安排"),
        )
    }
    // 今天没事了，但之后有安排：说清楚下一件是什么时候（以前一律写「没有提醒」，明天早上明明有提醒——走查发现）
    val upcoming = reminders.mapNotNull { r -> instant(r.dueAt)?.takeIf { !it.isBefore(now) }?.let { it to r.title } }
        .plus(events.mapNotNull { e -> instant(e.startAt)?.takeIf { !it.isBefore(now) }?.let { it to e.title } })
        .minByOrNull { it.first }
    return TimelineBrief(
        headline = "今天没有要操心的",
        detail = buildString {
            if (upcoming != null) append("下一件：${whenLabel(upcoming.first, now, zone)} ${upcoming.second}。")
            else if (pendingCount == 0) append("没有提醒，也没有日程，时间由你定。")
            if (pendingCount > 0) append("有 $pendingCount 件事等你确认。")
        },
        nodes = emptyList(),
        action = null,
    )
}

/** “待开启”清单里的一步。target 是点下去该去哪个开关（界面据此路由，不靠文案猜）。 */
data class SetupStep(
    val id: String,
    val title: String,
    val detail: String,
    val done: Boolean,
    /** permissions / alarms / battery / settings */
    val target: String = "settings",
)

/**
 * 待开启清单：权限没授完、值班没开、闹钟不准时……做完一步少一步，全做完卡片消失。
 * 每一步都是主人能点的开关；「第一次简报」不是开关（读完日程和提醒后自己出现），不放进清单。
 *
 * 「允许准时提醒」是提醒双保险的前提（需求 15.6）：没给精确闹钟时系统只会“附近”响，
 * 不在电池优化白名单时国产 ROM 可能整批压住闹钟，所以两项合并成一步。
 */
fun setupSteps(
    permissionsGranted: Int,
    permissionsTotal: Int,
    onDuty: Boolean,
    alarmsAllowed: Boolean = true,
    batteryOk: Boolean = true,
): List<SetupStep> = listOf(
    SetupStep(
        "permissions",
        "授予管家需要的权限",
        if (permissionsTotal == 0) "正在检查" else "已授予 $permissionsGranted / $permissionsTotal 项，越全管家越懂你",
        permissionsTotal > 0 && permissionsGranted >= permissionsTotal,
        target = "permissions",
    ),
    SetupStep(
        "alarms",
        "允许准时提醒",
        when {
            !alarmsAllowed -> "没允许时提醒可能晚几分钟才到"
            !batteryOk -> "闹钟已放行，但省电模式可能把它压住"
            else -> "闹钟与后台都放行，提醒会准时响"
        },
        alarmsAllowed && batteryOk,
        // 先要闹钟权限；闹钟已经给了才轮到电池优化
        target = if (alarmsAllowed) "battery" else "alarms",
    ),
    SetupStep(
        "duty",
        "打开管家值班",
        if (onDuty) "通知栏常驻一条，家里有新情况几秒内告诉你" else "没开时约 15 分钟才同步一次",
        onDuty,
    ),
)

fun setupComplete(steps: List<SetupStep>): Boolean = steps.all { it.done }
