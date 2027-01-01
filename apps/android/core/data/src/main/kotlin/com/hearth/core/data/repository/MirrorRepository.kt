package com.hearth.core.data.repository

import com.hearth.core.network.HearthApi
import com.hearth.core.network.MirrorFiredBody
import com.hearth.core.network.MirrorFiredResponse
import com.hearth.core.network.MirrorFireDto
import com.hearth.core.network.MirrorMissesResponse
import com.hearth.core.network.MirrorResponse
import com.hearth.core.network.apiCall
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/*
 * 提醒双保险（.kiro 需求 15）的仓库层：只负责收发，对齐算法在 core/data/mirror 的纯函数里。
 * 触发记录是幂等的诊断数据，服务端按 key 去重，重复回报不会出错，所以网络失败时由
 * app 层的 MirrorSync 自己暂存重试，不进家庭数据离线队列（那条通道只走写操作）。
 */

/** 一次触发回报。source：mirror（本机闹钟）/ backfill（漏发后补弹）。 */
data class MirrorFire(val key: String, val dueAt: String, val firedAt: String, val source: String) {
    fun toDto(): MirrorFireDto = MirrorFireDto(key = key, dueAt = dueAt, firedAt = firedAt, source = source)

    companion object {
        /** 存储格式：key|dueAt|firedAt|source（键与时间都是纯 ASCII，不含竖线）。 */
        fun decode(line: String): MirrorFire? {
            val p = line.split('|')
            if (p.size != 4) return null
            return MirrorFire(p[0], p[1], p[2], p[3])
        }
    }

    fun encode(): String = "$key|$dueAt|$firedAt|$source"
}

@Singleton
class MirrorRepository @Inject constructor(
    private val api: HearthApi,
    private val json: Json,
) {
    suspend fun fetch(): Result<MirrorResponse> = apiCall(json) { api.mirror() }

    /** 回报上限 200 条（服务端 zod 限制），调用方负责分批。 */
    suspend fun reportFired(fires: List<MirrorFire>): Result<MirrorFiredResponse> {
        if (fires.isEmpty()) return Result.success(MirrorFiredResponse())
        return apiCall(json) { api.reportMirrorFired(MirrorFiredBody(fires.map { it.toDto() })) }
    }

    suspend fun misses(): Result<MirrorMissesResponse> = apiCall(json) { api.mirrorMisses() }

    /** 让服务端重新自查一遍漏发（诊断页用）。 */
    suspend fun scan(): Result<Int> = apiCall(json) { api.mirrorScan().found }
}
