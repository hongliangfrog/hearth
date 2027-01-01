package com.hearth.feature.today

import com.hearth.core.model.Reminder
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/*
 * 今天页的自动标签、按时段分组、智能推迟（docs/rounds/R03.md）。
 *
 * 参考：Things 3 把“今晚”从当天分出来并把日程放在最上面；TickTick 的智能清单按条件自动归类；
 * Google Assistant 的会话设计用卡片配建议气泡（chips）。这里全部是纯函数，不依赖界面，便于测试。
 */

/** 自动标签：从标题和备注里认出这件事属于哪一类。 */
enum class TodayTag(val label: String) {
    Pay("缴费"),
    Parcel("快递"),
    Health("健康"),
    Kids("孩子"),
    Trip("出行"),
    Work("工作"),
    Home("家务"),
    Celebrate("纪念日"),
}

private val RULES: List<Pair<TodayTag, Regex>> = listOf(
    TodayTag.Pay to Regex("缴|交(费|钱|款|租|税)|费用|账单|还款|房租|水电|燃气|物业|保险|续费|会员|信用卡|话费|学费|研学费"),
    TodayTag.Parcel to Regex("快递|取件|包裹|驿站|签收|寄"),
    TodayTag.Health to Regex("药|体检|医院|挂号|复诊|疫苗|牙|针|门诊|化验"),
    TodayTag.Kids to Regex("孩子|学校|作业|家长会|研学|接送|老师|班级|幼儿园|补习|考试"),
    TodayTag.Trip to Regex("机票|火车|高铁|航班|酒店|出发|值机|打车|签证|行李|登机"),
    TodayTag.Work to Regex("会议|开会|汇报|面试|客户|周报|述职|评审|deadline|截止"),
    TodayTag.Home to Regex("买|采购|清洁|洗衣|垃圾|浇花|换(水|滤)|维修|打扫"),
    TodayTag.Celebrate to Regex("生日|纪念日|周年|婚礼|满月"),
)

/** 最多 2 个标签，按规则顺序（越靠前越具体）。 */
fun tagsOf(title: String, note: String? = null): List<TodayTag> {
    val text = if (note.isNullOrBlank()) title else "$title $note"
    return RULES.filter { (_, re) -> re.containsMatchIn(text) }.map { it.first }.take(2)
}

fun tagsOf(r: Reminder): List<TodayTag> = tagsOf(r.title, r.note)

/** 今天页的时段分组。 */
enum class DayPart(val label: String) {
    Overdue("已逾期"),
    Morning("上午"),
    Afternoon("下午"),
    Evening("今晚"),
}

/** 时间所属的时段：已过的 → 已逾期；否则按小时分。 */
fun dayPartOf(at: Instant, now: Instant, zone: ZoneId): DayPart {
    if (at.isBefore(now)) return DayPart.Overdue
    return when (at.atZone(zone).hour) {
        in 0..11 -> DayPart.Morning
        in 12..17 -> DayPart.Afternoon
        else -> DayPart.Evening
    }
}

/** 把今天的提醒按时段分组，每组内按时间排序；空组不出现。 */
fun groupByDayPart(reminders: List<Reminder>, now: Instant, zone: ZoneId): List<Pair<DayPart, List<Reminder>>> {
    val timed = reminders.mapNotNull { r -> runCatching { Instant.parse(r.dueAt) }.getOrNull()?.let { r to it } }
    return DayPart.entries.mapNotNull { part ->
        val items = timed.filter { (_, at) -> dayPartOf(at, now, zone) == part }.sortedBy { it.second }.map { it.first }
        if (items.isEmpty()) null else part to items
    }
}

/** 智能推迟的预设。 */
enum class SnoozePreset(val label: String) {
    OneHour("1 小时"),
    Tonight("今晚"),
    TomorrowMorning("明早"),
    Weekend("周末"),
}

/**
 * 推迟到预设时刻，返回要推迟的分钟数（服务端接口是“推迟多少分钟”）。
 * - 今晚：当天 19:00；已过 19:00 则推 2 小时（不会推到“过去”）；
 * - 明早：明天 08:30；
 * - 周末：下一个周六 09:00（今天就是周六且没到 09:00，则今天）。
 * 至少 5 分钟。
 */
fun snoozeMinutes(preset: SnoozePreset, now: Instant, zone: ZoneId): Int {
    val local = now.atZone(zone)
    val target = when (preset) {
        SnoozePreset.OneHour -> now.plus(Duration.ofHours(1))
        SnoozePreset.Tonight -> {
            val t = local.toLocalDate().atTime(LocalTime.of(19, 0)).atZone(zone).toInstant()
            if (t.isAfter(now.plusSeconds(300))) t else now.plus(Duration.ofHours(2))
        }
        SnoozePreset.TomorrowMorning ->
            local.toLocalDate().plusDays(1).atTime(LocalTime.of(8, 30)).atZone(zone).toInstant()
        SnoozePreset.Weekend -> {
            val sat: LocalDate = local.toLocalDate().with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))
            var t = sat.atTime(LocalTime.of(9, 0)).atZone(zone).toInstant()
            if (!t.isAfter(now.plusSeconds(300))) t = sat.plusWeeks(1).atTime(LocalTime.of(9, 0)).atZone(zone).toInstant()
            t
        }
    }
    return Duration.between(now, target).toMinutes().toInt().coerceAtLeast(5)
}

/** 批量推迟逾期项时的提示文案。 */
fun bulkSnoozeMessage(count: Int, preset: SnoozePreset): String = "已把 $count 件逾期的事推到${preset.label}"

/**
 * 管家建议的“一键处理”：今天页顶部的建议气泡。
 * 规则只看当前状态，不调用模型，所以是即时的、可预期的。
 */
data class TodaySuggestion(val id: String, val label: String)

fun suggestionsFor(
    overdue: Int,
    pendingCount: Int,
    nowHour: Int,
    hasInsights: Boolean,
): List<TodaySuggestion> = buildList {
    if (overdue >= 2) add(TodaySuggestion("snooze_overdue_tonight", "逾期 $overdue 件，推到今晚"))
    if (overdue >= 1 && nowHour >= 20) add(TodaySuggestion("snooze_overdue_tomorrow", "太晚了，逾期的推到明早"))
    if (pendingCount > 0) add(TodaySuggestion("open_pending", "$pendingCount 件等你确认"))
    if (hasInsights) add(TodaySuggestion("open_mind", "看看管家的发现"))
    if (nowHour >= 21) add(TodaySuggestion("review_today", "今天复盘一下"))
}
