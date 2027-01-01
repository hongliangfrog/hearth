package com.hearth.core.data.mirror

/**
 * 提醒镜像对齐的入口接口（.kiro 需求 15.2）。
 *
 * 实现放在 app 模块（MirrorSync）：它要碰 AlarmManager、通知和系统设置页，core:data 不依赖系统服务。
 * 功能模块（今天页）只按这个接口调用，不必知道背后是谁在执行——与 HomeSection 同一套解法。
 */
interface MirrorSyncRunner {
    /** 拉服务端镜像并对齐本机闹钟；返回本机在排的条数。失败不抛，调用方决定要不要提示主人。 */
    suspend fun sync(trigger: String): Result<Int>

    /** 精确闹钟权限（Android 12+ 需要主人同意）。 */
    fun exactAlarmAllowed(): Boolean = true

    /** 是否已在电池优化白名单里。 */
    fun batteryWhitelisted(): Boolean = true

    fun requestExactAlarmPermission() = Unit

    fun requestBatteryWhitelist() = Unit
}
