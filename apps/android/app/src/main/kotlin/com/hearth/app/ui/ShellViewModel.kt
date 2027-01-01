package com.hearth.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.endpoint.EndpointSwitch
import com.hearth.core.data.prefs.AppPreferences
import com.hearth.core.data.repository.SystemRepository
import com.hearth.core.signals.device.DeviceMetrics
import com.hearth.core.signals.device.PermissionCenter
import com.hearth.core.ui.AssistantInfo
import com.hearth.core.ui.DeviceMetricsView
import com.hearth.core.ui.DeviceSetupStatus
import com.hearth.core.ui.EndpointView
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ShellState(
    val setup: DeviceSetupStatus = DeviceSetupStatus(),
    val metrics: DeviceMetricsView = DeviceMetricsView(),
    val assistant: AssistantInfo = AssistantInfo(),
    /** 这一轮谁在处理（顶栏标记的数据源，需求 17.2） */
    val endpoint: EndpointView = EndpointView(),
)

/**
 * 外壳需要的全局状态：助手名字与风格（底部头像、助手主页）、权限完成度与值班开关（待开启清单）、
 * 设备指标（记忆页）。回到前台时刷新一次，不做轮询。
 */
@HiltViewModel
class ShellViewModel @Inject constructor(
    private val permissions: PermissionCenter,
    private val metrics: DeviceMetrics,
    private val system: SystemRepository,
    private val prefs: AppPreferences,
    private val mirror: com.hearth.app.reminder.MirrorSync,
    private val endpoints: EndpointSwitch,
) : ViewModel() {
    private val _state = MutableStateFlow(ShellState())

    /**
     * 顶栏的「在哪里办」直接跟着 EndpointSwitch 的结论走：
     * 任何一页（包括对话页每轮路由）改了端点，顶栏都同步，不存在两份真相。
     */
    val state: StateFlow<ShellState> = combine(_state, endpoints.status) { s, ep -> s.copy(endpoint = ep.view()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ShellState())

    fun refresh(signedIn: Boolean) {
        viewModelScope.launch {
            val (granted, total) = permissions.grantedCount()
            val onDuty = prefs.preferences.first().onDuty
            // 提醒双保险的前提（需求 15.6）：精确闹钟与电池优化白名单
            _state.update { it.copy(setup = DeviceSetupStatus(granted, total, onDuty, mirror.exactAlarmAllowed(), mirror.batteryWhitelisted())) }

            val m = metrics.read()
            _state.update {
                it.copy(
                    metrics = DeviceMetricsView(
                        stepsSinceBoot = m.stepsSinceBoot,
                        screenMinutesToday = m.screenMinutesToday,
                        batteryPercent = m.batteryPercent,
                        charging = m.charging,
                        stepsPermitted = m.stepsPermitted,
                        usagePermitted = m.usagePermitted,
                    ),
                )
            }
            if (signedIn) {
                system.settings().onSuccess { s ->
                    // 起陪伴日期也从服务端取（需求 11.7），没有就由助手主页用本机记录兜底
                    _state.update { it.copy(assistant = AssistantInfo(s.persona.name, s.persona.style, s.persona.since)) }
                }
                // 端点路由：探一下家里与本机并切好连接；结果从 endpoints.status 流回状态，
                // 被挡的原因也走同一条路（需求 17.1、17.2）
                endpoints.refresh()
            }
        }
    }

    /** EndpointStatus → 顶栏展示模型（core:ui 不依赖 core:data，转换放在外壳）。 */
    private fun com.hearth.core.data.endpoint.EndpointStatus.view(): EndpointView = EndpointView(
        kind = kind?.name?.lowercase() ?: "",
        blockedReason = blockedReason,
        sendsToCloud = sendsToCloud,
    )

    /** 去系统的「闹钟和提醒」授权页；回来后 LifecycleResume 会重算一次状态。 */
    fun requestAlarmPermission() = mirror.requestExactAlarmPermission()

    /** 去电池优化白名单（部分 ROM 只给设置页，由 MirrorAlarms 自己兜底）。 */
    fun requestBatteryWhitelist() = mirror.requestBatteryWhitelist()
}
