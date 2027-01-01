package com.hearth.core.data.mirror

import com.hearth.core.network.MirrorItemDto

/*
 * 镜像对齐的纯逻辑（.kiro 需求 15.2、15.5）。
 * 输入是服务端 GET /api/v1/mirror 的条目 + 本机已排的闹钟 + 本机/服务端已触发过的键，
 * 输出是「该新增 / 该重排 / 该取消 / 不用动」。所有判断以 key 为准，不做模糊匹配。
 */

/** 一次对齐的结果。dropped 是「本机还占着坑、但这次不该再排」的键。 */
data class MirrorPlan(
    val add: List<MirrorItemDto> = emptyList(),
    val update: List<MirrorItemDto> = emptyList(),
    val cancel: List<String> = emptyList(),
    val keep: List<String> = emptyList(),
    val dropped: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = add.isEmpty() && update.isEmpty() && cancel.isEmpty() && dropped.isEmpty()
}

object MirrorPlanner {

    /**
     * @param server 服务端镜像条目（已按时间排序、限量）
     * @param scheduled 本机已排闹钟：key → 当时排的触发时刻（毫秒）
     * @param fired 已经触发过的键（本机镜像 + 服务端推送合并，两边都算「响过了」）
     * @param nowMillis 当前时刻（用服务端时间更准，调用方负责传）
     */
    fun plan(
        server: List<MirrorItemDto>,
        scheduled: Map<String, Long>,
        fired: Set<String>,
        nowMillis: Long,
    ): MirrorPlan {
        val add = mutableListOf<MirrorItemDto>()
        val update = mutableListOf<MirrorItemDto>()
        val keep = mutableListOf<String>()
        val dropped = mutableListOf<String>()
        val serverKeys = mutableSetOf<String>()

        for (item in server) {
            if (item.key.isBlank()) continue
            serverKeys += item.key
            val at = AlarmKeys.parseMillis(item.at)
            // 时间认不出来、已经响过、或已经过去的，都不再排；本机若有残留就一并撤掉
            if (at == null || item.key in fired || at <= nowMillis) {
                if (scheduled.containsKey(item.key)) dropped += item.key
                continue
            }
            val planned = scheduled[item.key]
            when {
                planned == null -> add += item
                planned != at -> update += item // 提醒改了时间 → 撤了重排
                else -> keep += item.key
            }
        }
        // 服务端已经没有的（取消、完成、超出 60 天窗口）→ 本机撤掉
        val cancel = scheduled.keys.filterNot { it in serverKeys }
        return MirrorPlan(add = add, update = update, cancel = cancel, keep = keep, dropped = dropped)
    }
}

/** 漏发检测（需求 15.5）：到期超过宽限期、两侧都没有触发记录。宽限期与服务端 MISS_GRACE_MS 一致。 */
object MissDetector {
    const val GRACE_MS = 5 * 60_000L

    fun misses(
        items: List<MirrorItemDto>,
        fired: Set<String>,
        nowMillis: Long,
        graceMs: Long = GRACE_MS,
    ): List<MirrorItemDto> = items.filter { item ->
        val at = AlarmKeys.parseMillis(item.at) ?: return@filter false
        nowMillis - at > graceMs && item.key !in fired
    }
}
