package com.hearth.core.data.agent

import javax.inject.Inject
import javax.inject.Singleton

/**
 * 手机端模型路由（docs/shengji/UPGRADE_REQUIREMENTS.md C-2、T-2b）。
 *
 * 一轮对话走哪条路径，由「家里的可达性 → 直连配置与预算 → 端侧模型 → 离线」依次决定：
 *
 *   家里可达 ────────────► [Home]        网关模式（默认）：模型与隐私路由都在家里
 *   家里不可达，直连可用 ──► [DirectCloud] 兜底：云端直连，工具仍回家执行
 *   直连也不可用/超预算 ──► [OnDevice]    端侧小模型兜底（只读缓存、只写队列）
 *   全部不可用 ──────────► [OfflineOnly] 纯离线：交代的事记入待同步队列
 *
 * 判定是纯函数（[decide]），IO 由调用方提供，便于单测。
 */
sealed interface AgentRoute {
    data object Home : AgentRoute
    data object DirectCloud : AgentRoute
    data object OnDevice : AgentRoute
    data object OfflineOnly : AgentRoute
}

@Singleton
class DeviceModelRouter @Inject constructor() {

    /**
     * @param homeReachable 家里主机本轮是否可达（最近一次心跳/请求）
     * @param directUsable 直连云端已配置并启用（baseUrl + model + key 齐全）
     * @param directBudgetExceeded 直连月度预算已超支（家里上报响应标记）
     * @param onDeviceReady 端侧模型已下载并可用
     * @param directEnabled 用户是否愿意在主机不可达时用云端兜底（直连开关本身就是这个意愿）
     */
    fun decide(
        homeReachable: Boolean,
        directUsable: Boolean,
        directBudgetExceeded: Boolean,
        onDeviceReady: Boolean,
    ): AgentRoute = when {
        homeReachable -> AgentRoute.Home
        directUsable && !directBudgetExceeded -> AgentRoute.DirectCloud
        onDeviceReady -> AgentRoute.OnDevice
        else -> AgentRoute.OfflineOnly
    }

    /** 家里对话失败后是否允许自动降级到直连（[decide] 的失败路径版本）。 */
    fun shouldFallbackToDirect(
        homeError: Boolean,
        directUsable: Boolean,
        directBudgetExceeded: Boolean,
    ): Boolean = homeError && directUsable && !directBudgetExceeded
}
