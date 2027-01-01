package com.hearth.app.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.hearth.core.data.mirror.AlarmKeys
import com.hearth.core.model.Reminder
import com.hearth.core.model.ReminderStatus
import java.time.Instant

/**
 * 本机提醒：为未来 7 天内的进行中提醒设置系统闹钟，到点由 ReminderAlarmReceiver 发通知。
 * 离线也能准时响；有精确闹钟权限时使用 setExactAndAllowWhileIdle，否则降级为 setAndAllowWhileIdle。
 *
 * 与服务端镜像（MirrorSync）的分工：镜像清单里已有的那一个时刻不在这里重复排，
 * 免得同一条提醒响两遍；离线新建、服务端还没收到、或刚改过时间（键对不上）的仍由这里兜住。
 */
object LocalAlarms {
    private const val WINDOW_MS = 7L * 24 * 3600 * 1000
    private const val PREFS = "local_alarms"
    private const val KEY_IDS = "ids"

    fun reschedule(context: Context, reminders: List<Reminder>) {
        val alarm = context.getSystemService(AlarmManager::class.java)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val mirrored = MirrorStore.snapshot(context).filter { it.kind == "reminder" }.map { it.key }.toSet()

        // 先取消上次设置的全部闹钟，再按最新列表重新设置
        prefs.getStringSet(KEY_IDS, emptySet()).orEmpty().forEach { alarm.cancel(pending(context, it, null, null)) }

        val scheduled = mutableSetOf<String>()
        reminders
            .filter { it.status == ReminderStatus.Active }
            .forEach { r ->
                val at = runCatching { Instant.parse(r.dueAt).toEpochMilli() }.getOrNull() ?: return@forEach
                if (at <= now || at - now > WINDOW_MS) return@forEach
                if (AlarmKeys.reminder(r.id, r.dueAt) in mirrored) return@forEach // 镜像已经排了这个时刻
                val intent = pending(context, r.id, r.title, r.note)
                if (canExact(alarm)) {
                    alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
                } else {
                    alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
                }
                scheduled += r.id
            }
        prefs.edit().putStringSet(KEY_IDS, scheduled).apply()
    }

    fun cancelAll(context: Context) = reschedule(context, emptyList())

    /** 单独设一个闹钟（稍后提醒）。下次 reschedule 会按服务端的最新时间覆盖。 */
    fun scheduleOnce(context: Context, id: String, title: String?, note: String?, atMillis: Long) {
        val alarm = context.getSystemService(AlarmManager::class.java)
        val intent = pending(context, id, title, note)
        if (canExact(alarm)) {
            alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, intent)
        } else {
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, intent)
        }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ids = prefs.getStringSet(KEY_IDS, emptySet()).orEmpty() + id
        prefs.edit().putStringSet(KEY_IDS, ids).apply()
    }

    /** 回读校验用：这条提醒的闹钟在系统里是否排着（端侧管家设完提醒后核对）。 */
    fun isScheduled(context: Context, id: String): Boolean = PendingIntent.getBroadcast(
        context,
        id.hashCode(),
        Intent(context, ReminderAlarmReceiver::class.java).setAction(ReminderAlarmReceiver.ACTION_FIRE),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
    ) != null

    fun cancelOne(context: Context, id: String) {
        context.getSystemService(AlarmManager::class.java)?.cancel(pending(context, id, null, null))
    }

    private fun canExact(alarm: AlarmManager): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarm.canScheduleExactAlarms()

    private fun pending(context: Context, id: String, title: String?, note: String?): PendingIntent = PendingIntent.getBroadcast(
        context,
        id.hashCode(),
        Intent(context, ReminderAlarmReceiver::class.java)
            .setAction(ReminderAlarmReceiver.ACTION_FIRE)
            .putExtra(ReminderAlarmReceiver.EXTRA_ID, id)
            .putExtra(ReminderAlarmReceiver.EXTRA_TITLE, title)
            .putExtra(ReminderAlarmReceiver.EXTRA_NOTE, note),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}
