package com.hearth.app.service

/**
 * E1-10：值班离线哨兵。掉线（Backoff）开始计时，连续 10 分钟没恢复就把
 * "连不上家里"的提示升到通知栏；恢复在线清零。纯逻辑，时钟可注入以便单测。
 */
class DutyWatchdog(private val now: () -> Long = { System.currentTimeMillis() }) {
    /** 本轮连续离线的起点；在线时为 null。 */
    var offlineSince: Long? = null
        private set

    /** 状态变化：live=true 恢复在线，清零；false 开始/继续计时。 */
    fun onState(live: Boolean) {
        if (live) {
            offlineSince = null
        } else if (offlineSince == null) {
            offlineSince = now()
        }
    }

    /** 是否已到"该提醒主人"的时刻（连续离线 >= 10 分钟）。中途恢复会重新计时。 */
    fun isAlertDue(): Boolean {
        val since = offlineSince ?: return false
        return now() - since >= ALERT_MS
    }

    /** 已离线多少毫秒（在线给 0）。 */
    fun offlineMs(): Long = offlineSince?.let { maxOf(0, now() - it) } ?: 0

    companion object {
        const val ALERT_MS = 10 * 60_000L
    }
}
