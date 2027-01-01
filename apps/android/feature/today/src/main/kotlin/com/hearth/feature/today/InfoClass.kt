package com.hearth.feature.today

import com.hearth.core.model.CalendarEvent
import com.hearth.core.model.PendingAction
import com.hearth.core.model.Reminder
import java.time.Instant

/*
 * 今日信息分类（需求 11.1、W7.4）：把Today 页上要主人过目的东西分成四类，
 * 主人点芯片就只看那一类。判定全是纯函数，界面只负责显示与过滤。
 *
 * 规则（按优先级）：
 * 1. 等主人拍板的待确认操作 → 需要行动
 * 2. 事务停在「等别人回话」阶段 → 等别人
 * 3. 文案里明确要主人回复 / 回电 → 需要回复
 * 4. 其余（今天几点有什么事、日程）→ 仅供了解
 */

/** 今日信息的四类。label 直接给芯片显示。 */
enum class InfoClass(val label: String) {
    NeedReply("需要回复"),
    NeedAction("需要行动"),
    WaitingOthers("等别人"),
    Fyi("仅供了解"),
}

/** 可分类的一条信息：id 用来回传给界面做过滤（p: / r: / e: 前缀）。 */
data class InfoItem(
    val id: String,
    val kind: String,
    val title: String,
    val body: String? = null,
    /** 事务阶段（服务端已有 waiting / blocked；App 目前拿不到就留空） */
    val phase: String? = null,
    /** 在等谁回话：家人、物业、保险公司… */
    val waitingOn: String? = null,
    /** 已经过期（提醒） */
    val overdue: Boolean = false,
)

/** 要主人开口回话的说法。宁可漏判成“仅供了解”，也别把不用回的说成要回。 */
private val REPLY_WORDS = listOf("回复", "回我", "回个话", "回电", "答复", "给我个信", "确认一下")

/** 卡在别人手里的说法（整词，避免“等物业交费”这种误判）。 */
private val WAIT_WORDS = listOf("等回话", "等回复", "等批准", "等对方", "还没回", "待审核")

private fun mentionsAny(item: InfoItem, words: List<String>): Boolean =
    listOfNotNull(item.title, item.body).any { t -> words.any { w -> t.contains(w) } }

/** 一条信息该归哪类。优先级见文件头。 */
fun informationClass(item: InfoItem): InfoClass = when {
    // 等主人拍板的待确认：永远算“需要行动”，哪怕文案里提到回复
    item.kind == "pending" -> InfoClass.NeedAction
    item.phase == "waiting" || item.phase == "blocked" || item.waitingOn != null -> InfoClass.WaitingOthers
    mentionsAny(item, WAIT_WORDS) -> InfoClass.WaitingOthers
    mentionsAny(item, REPLY_WORDS) -> InfoClass.NeedReply
    item.kind == "matter" -> InfoClass.NeedAction
    item.kind == "reminder" && item.overdue -> InfoClass.NeedAction
    else -> InfoClass.Fyi
}

/** 今日页现有数据摊平成一份分类清单：待确认、提醒、日程。 */
fun todayInfoItems(
    pending: List<PendingAction>,
    reminders: List<Reminder>,
    events: List<CalendarEvent>,
    now: Instant,
): List<InfoItem> {
    val items = mutableListOf<InfoItem>()
    pending.forEach { items += InfoItem(id = "p:${it.id}", kind = "pending", title = it.preview, body = it.reason) }
    reminders.forEach { r ->
        val overdue = runCatching { Instant.parse(r.dueAt).isBefore(now) }.getOrDefault(false)
        items += InfoItem(id = "r:${r.id}", kind = "reminder", title = r.title, body = r.note, overdue = overdue)
    }
    events.forEach { ev ->
        items += InfoItem(id = "e:${ev.eventId}", kind = "event", title = ev.title, body = ev.location)
    }
    return items
}

/** 选中某一类后哪些条目还显示；null 表示不过滤（返回全部 id）。 */
fun visibleIds(items: List<InfoItem>, selected: InfoClass?): Set<String> =
    items.filter { selected == null || informationClass(it) == selected }.map { it.id }.toSet()

/** 每类多少条（芯片上的小数字）。没有条目的类不显示。 */
fun infoCounts(items: List<InfoItem>): Map<InfoClass, Int> =
    items.groupBy { informationClass(it) }.mapValues { it.value.size }

/** 芯片顺序固定，主人每次看到的都是同一个排列。 */
val INFO_ORDER = listOf(InfoClass.NeedReply, InfoClass.NeedAction, InfoClass.WaitingOthers, InfoClass.Fyi)

/** 「需要回复 3」这样的芯片文案；0 条的类会被剔除。 */
fun infoChips(items: List<InfoItem>): List<Pair<InfoClass, Int>> {
    val counts = infoCounts(items)
    return INFO_ORDER.mapNotNull { c -> counts[c]?.takeIf { it > 0 }?.let { c to it } }
}
