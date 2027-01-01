package com.hearth.core.data.brain

/**
 * 时间与承诺（生活打磨 P1）：日程冲突。纯函数，可单测。
 * 全天日程（生日、假期）不算冲突；只看时间段真的重叠的（首尾相接不算）。
 */
object CalendarConflicts {
    /** 和 [startMillis, endMillis) 重叠的已有日程。 */
    fun overlapping(events: List<CalEvent>, startMillis: Long, endMillis: Long): List<CalEvent> =
        events.filter { !it.allDay && it.startMillis < endMillis && startMillis < it.endMillis }

    /** 已有日程里两两重叠的（按开始时间排好，每对只出一次）。 */
    fun pairs(events: List<CalEvent>): List<Pair<CalEvent, CalEvent>> {
        val timed = events.filter { !it.allDay && it.endMillis > it.startMillis }.sortedBy { it.startMillis }
        val out = mutableListOf<Pair<CalEvent, CalEvent>>()
        for (i in timed.indices) for (j in i + 1 until timed.size) {
            if (timed[j].startMillis >= timed[i].endMillis) break
            if (timed[j].title != timed[i].title) out += timed[i] to timed[j]
        }
        return out
    }
}
