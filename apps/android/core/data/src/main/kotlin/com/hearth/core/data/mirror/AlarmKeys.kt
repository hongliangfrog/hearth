package com.hearth.core.data.mirror

import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/*
 * 提醒双保险（.kiro 需求 15.3）的去重键。
 *
 * 与服务端 packages/gateway/src/mirror-logic.ts 逐字对齐，两端算出同一个键，
 * 触发记录才能互相去重（手机先响 → 服务端不再推；服务端先推 → 手机不再弹）。
 * 改这里必须同时改 TS 那一侧，并跑 AlarmKeysTest 里那组从 TS 测试原样抄来的黄金样例。
 *
 *   提醒：rem:<reminderId>:<dueAt 的 UTC 毫秒>   —— 带时间是因为重复提醒每一次到点都是一次新的触发
 *   截止：mat:<matterId>:<stage>                  —— stage ∈ 7d / 3d / 1d / due
 */
object AlarmKeys {

    fun reminder(reminderId: String, dueAtIso: String): String = "rem:$reminderId:${millisOrRaw(dueAtIso)}"

    fun deadline(matterId: String, stage: String): String = "mat:$matterId:$stage"

    /** 认得出来的时间换成 UTC 毫秒；认不出来的原样带进键里（与 TS 的 Date.parse → NaN 分支一致，绝不产出 "null"）。 */
    fun millisOrRaw(iso: String): String = parseMillis(iso)?.toString() ?: iso

    /** 解析失败返回 null（调用方要么不排这颗闹钟，要么走补发逻辑）。 */
    fun parseMillis(iso: String): Long? {
        val s = iso.trim()
        if (s.isEmpty()) return null
        // 服务端恒发 UTC ISO（toISOString，Z 结尾）；下面两条兜底只为容忍手工写入的本地时间
        runCatching { return Instant.parse(s).toEpochMilli() }
        runCatching { return OffsetDateTime.parse(s).toInstant().toEpochMilli() }
        runCatching { return LocalDateTime.parse(s).toInstant(ZoneOffset.UTC).toEpochMilli() }
        return null
    }
}
