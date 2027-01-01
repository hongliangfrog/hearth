package com.hearth.core.data.sync

/**
 * 手机心跳（docs/TAKEOVER.md 第 0 阶段）：家里主机是单点，停电、断网、重启时管家整个停摆。
 * 手机记住“上次联系上家里”的时间，超过阈值就在本机提醒主人，恢复后自动收起。
 *
 * 判定在 SyncWorker 里执行，调用方先确认手机自己有网：只有“手机有网、家里连不上”才算失联，
 * 不会因为进电梯、开飞行模式误报。
 *
 * 只做判断，不做 IO，便于单测。
 */
object Heartbeat {
    /** 超过这个时长联系不上家里，视为失联 */
    const val LOST_AFTER_MS: Long = 2 * 60 * 60 * 1000L

    sealed interface Decision {
        /** 联系正常，或失联未到阈值：什么都不做 */
        data object Quiet : Decision

        /** 刚刚判定失联：弹一次提醒 */
        data class Lost(val sinceMs: Long) : Decision

        /** 之前提醒过失联，现在恢复：收起提醒并告知 */
        data class Recovered(val downMs: Long) : Decision
    }

    /**
     * @param reachable 本轮是否联系上了家里
     * @param lastContactMs 上次联系上的时间；0 表示从未记录（刚配对或刚升级）
     * @param alerted 是否已经提醒过失联（避免每 15 分钟重复弹）
     */
    fun decide(nowMs: Long, reachable: Boolean, lastContactMs: Long, alerted: Boolean): Decision = when {
        reachable && alerted -> Decision.Recovered(downMs = if (lastContactMs > 0) nowMs - lastContactMs else 0)
        reachable -> Decision.Quiet
        lastContactMs <= 0 -> Decision.Quiet // 还没有基准时间，不误报
        alerted -> Decision.Quiet
        nowMs - lastContactMs >= LOST_AFTER_MS -> Decision.Lost(sinceMs = lastContactMs)
        else -> Decision.Quiet
    }

    /** “3 小时”“1 天 2 小时”：给通知用的时长 */
    fun durationLabel(ms: Long): String {
        val minutes = ms / 60_000
        val hours = minutes / 60
        val days = hours / 24
        return when {
            days > 0 -> if (hours % 24 > 0) "$days 天 ${hours % 24} 小时" else "$days 天"
            hours > 0 -> "$hours 小时"
            else -> "${minutes.coerceAtLeast(1)} 分钟"
        }
    }
}
