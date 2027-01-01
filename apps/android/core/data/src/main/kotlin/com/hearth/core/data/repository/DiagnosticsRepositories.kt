package com.hearth.core.data.repository

import com.hearth.core.network.AutonomyResponse
import com.hearth.core.network.AutonomyUpgradeResponse
import com.hearth.core.network.DiagnosticsResponse
import com.hearth.core.network.HearthApi
import com.hearth.core.network.apiCall
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/*
 * 诊断页与放手档位页的仓库层（docs/R05_PLAN.md W11.4 / W11.5，需求 20.2、21）。
 *
 * 只做收发，不含判断：界面需要的文案、颜色、分组都在 feature 层。
 * 诊断接口一次返回八块内容（服务端已经聚合好），所以诊断页只需一次请求。
 */

@Singleton
class DiagnosticsRepository @Inject constructor(
    private val api: HearthApi,
    private val json: Json,
) {
    /** 八块诊断内容：运行时、引擎、模型、提醒镜像与漏发、复制、性能、费用、最近 20 轮。 */
    suspend fun diagnostics(): Result<DiagnosticsResponse> = apiCall(json) { api.diagnostics() }

    /** 让家里重新自查一遍漏发的提醒（诊断页的「重新检查」），返回查出的条数。 */
    suspend fun rescanMisses(): Result<Int> = apiCall(json) { api.mirrorScan().found }
}

@Singleton
class AutonomyRepository @Inject constructor(
    private val api: HearthApi,
    private val json: Json,
) {
    /** 默认档 + 六类，每档 0–5；档位文案由服务端给（labels），App 不自己编。 */
    suspend fun snapshot(): Result<AutonomyResponse> = apiCall(json) { api.autonomy() }

    /** 改一类的档位；服务端返回改后的全表，界面直接用它刷新，避免本地猜。 */
    suspend fun setLevel(category: String, level: Int): Result<AutonomyResponse> =
        apiCall(json) { api.setAutonomyLevel(com.hearth.core.network.AutonomyLevelBody(category, level)) }

    /**
     * 主人对「要不要放手一点」的提议点了「好」：这一类升一档。
     * 服务端只认 category，档位由它自己按 +1 算，App 不猜目标档位（需求 12.3）。
     */
    suspend fun acceptUpgrade(category: String): Result<AutonomyUpgradeResponse> =
        apiCall(json) { api.acceptAutonomyUpgrade(com.hearth.core.network.AutonomyUpgradeBody(category)) }
}
