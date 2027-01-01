package com.hearth.app.reminder

import android.content.Context
import com.hearth.core.data.prefs.AppPreferences
import com.hearth.core.data.repository.ReminderRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 本机提醒缓存变化（新建、完成、同步）时重新设置闹钟。
 * 放在 app 模块：core:data 不依赖 AlarmManager 等系统服务。
 */
@Singleton
class AlarmSync @Inject constructor(
    @ApplicationContext private val context: Context,
    private val reminders: ReminderRepository,
    private val prefs: AppPreferences,
    private val mirror: MirrorSync,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * 直接同步一次提醒（不经 WorkManager）。
     * WorkManager 的网络约束要求系统认为网络“已验证”，在国内家庭 Wi-Fi、内网或模拟器上可能长期不满足，
     * 导致提醒不同步、本机闹钟设不上。进程活着时（前台或值班中）走这里，保证提醒必达。
     * 同步结果写入缓存后，上面的 collect 会自动重设闹钟。
     * 顺带和服务端镜像清单对一次账（需求 15.2）：两边谁先响都能被对方去重。
     */
    fun syncNow() {
        scope.launch {
            reminders.sync()
            mirror.sync("foreground")
        }
    }

    fun start() {
        scope.launch {
            combine(reminders.cached, prefs.preferences) { list, p -> list to p.localReminders }
                .debounce(500)
                .collect { (list, enabled) ->
                    if (enabled) LocalAlarms.reschedule(context, list) else LocalAlarms.cancelAll(context)
                }
        }
    }
}
