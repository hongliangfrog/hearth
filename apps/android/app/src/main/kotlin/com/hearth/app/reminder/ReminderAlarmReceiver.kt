package com.hearth.app.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.hearth.app.notify.Notifications
import com.hearth.app.work.BackgroundWork
import com.hearth.core.data.prefs.AppPreferences
import com.hearth.core.data.repository.ReminderRepository
import com.hearth.core.model.ReminderStatus
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 本机闹钟到点 → 发通知；通知上点“完成” → 同步到服务端。 */
@AndroidEntryPoint
class ReminderAlarmReceiver : BroadcastReceiver() {
    @Inject lateinit var reminders: ReminderRepository
    @Inject lateinit var prefs: AppPreferences

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(EXTRA_ID) ?: return
        val pending = goAsync()
        scope.launch {
            try {
                when (intent.action) {
                    ACTION_FIRE -> {
                        val local = prefs.preferences.first()
                        if (!local.localReminders) return@launch
                        val title = intent.getStringExtra(EXTRA_TITLE) ?: "提醒"
                        Notifications.showReminder(context, id, title, intent.getStringExtra(EXTRA_NOTE), local.hidePreviews)
                        // 重复提醒：同步后会按服务端推进后的时间重新设置
                        BackgroundWork.syncNow(context)
                    }
                    ACTION_COMPLETE -> {
                        Notifications.cancelReminder(context, id)
                        reminders.setStatus(id, ReminderStatus.Done)
                    }
                    ACTION_SNOOZE -> {
                        Notifications.cancelReminder(context, id)
                        // 先在本机设闹钟（离线也能再响），再同步到服务端
                        LocalAlarms.scheduleOnce(
                            context,
                            id,
                            intent.getStringExtra(EXTRA_TITLE),
                            intent.getStringExtra(EXTRA_NOTE),
                            System.currentTimeMillis() + SNOOZE_MINUTES * 60_000L,
                        )
                        reminders.snooze(id, SNOOZE_MINUTES)
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_FIRE = "com.hearth.app.REMINDER_FIRE"
        const val ACTION_COMPLETE = "com.hearth.app.REMINDER_COMPLETE"
        const val ACTION_SNOOZE = "com.hearth.app.REMINDER_SNOOZE"
        const val SNOOZE_MINUTES = 10
        const val EXTRA_ID = "id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_NOTE = "note"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

/** 开机或应用更新后重新设置本机闹钟（系统会清除闹钟）。 */
@AndroidEntryPoint
class BootReceiver : BroadcastReceiver() {
    @Inject lateinit var reminders: ReminderRepository
    @Inject lateinit var prefs: AppPreferences

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // R08 P4：开机或更新后恢复管家值班（开机广播的豁免窗口内启动；specialUse 类型 Android 15 起仍允许）
                if (prefs.preferences.first().onDuty) {
                    runCatching { com.hearth.app.service.ButlerDutyService.start(context) }
                }
                LocalAlarms.reschedule(context, reminders.activeCached())
                BackgroundWork.syncNow(context)
            } finally {
                pending.finish()
            }
        }
    }
}
