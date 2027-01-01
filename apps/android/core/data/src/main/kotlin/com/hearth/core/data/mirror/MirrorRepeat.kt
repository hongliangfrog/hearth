package com.hearth.core.data.mirror

import java.time.Instant
import java.time.ZoneId

/*
 * 重复提醒的「下一次」——本机镜像用（.kiro 需求 15.2）。
 *
 * 权威推进仍在服务端（提醒仓库按 repeat 算下一次）；这里只是为了手机在离线时也不断档：
 * 闹钟响过之后先按同样周期排一次，下次与服务端对齐时若时刻不同会撤了重排（MirrorPlanner 的 update 分支）。
 */
object MirrorRepeat {

    /** 支持的周期与服务端一致：none / daily / weekly / monthly / yearly。认不出来返回 null（不排）。 */
    fun nextAfter(dueAtIso: String, repeat: String?, zone: ZoneId = ZoneId.systemDefault()): Long? {
        val millis = AlarmKeys.parseMillis(dueAtIso) ?: return null
        val base = Instant.ofEpochMilli(millis).atZone(zone)
        val next = when (repeat?.lowercase()?.trim()) {
            null, "", "none" -> return null
            "daily" -> base.plusDays(1)
            "weekly" -> base.plusWeeks(1)
            "monthly" -> base.plusMonths(1)
            "yearly" -> base.plusYears(1)
            else -> return null
        }
        return next.toInstant().toEpochMilli()
    }

    /** 下一次要等到「现在之后」才算数：错过了就顺着周期再往后推，最多推 400 次（防止死循环）。 */
    fun nextUpcoming(dueAtIso: String, repeat: String?, nowMillis: Long, zone: ZoneId = ZoneId.systemDefault()): Long? {
        var candidate = nextAfter(dueAtIso, repeat, zone) ?: return null
        var guard = 0
        while (candidate <= nowMillis && guard < 400) {
            val iso = Instant.ofEpochMilli(candidate).toString()
            candidate = nextAfter(iso, repeat, zone) ?: return null
            guard++
        }
        return candidate.takeIf { it > nowMillis }
    }
}
