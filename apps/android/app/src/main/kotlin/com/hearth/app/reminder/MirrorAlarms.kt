package com.hearth.app.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.hearth.core.network.MirrorItemDto

/*
 * 镜像闹钟的落机执行（.kiro 需求 15.2）。
 * 与 LocalAlarms 的区别：这里以「去重键」为单位（一个提醒的每一次到点、一个事务的每个截止节点都是一条），
 * 所以 requestCode = key.hashCode()，服务端推送与本机闹钟能互相对账。
 * 没有精确闹钟权限时降级为 setAndAllowWhileIdle（系统在附近时间发出），不静默失败。
 */
object MirrorAlarms {

    fun schedule(context: Context, item: MirrorItemDto, atMillis: Long, source: String = MirrorAlarmReceiver.SOURCE_MIRROR) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        val pending = pending(context, item, source)
        // 时间改过要先撤掉旧的，否则系统里还留着上一次的时刻
        alarm.cancel(pending)
        if (atMillis <= System.currentTimeMillis()) return
        try {
            if (canExact(context)) {
                alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pending)
            } else {
                alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pending)
            }
        } catch (_: IllegalStateException) {
            // 极少数 ROM 在后台限制下会直接抛；下一个同步周期会重试
        }
    }

    fun cancel(context: Context, key: String) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        alarm.cancel(pending(context, key, null, null, null, null, null, null, MirrorAlarmReceiver.SOURCE_MIRROR))
    }

    fun cancelAll(context: Context, keys: Collection<String>) = keys.forEach { cancel(context, it) }

    /** 有没有精确闹钟权限（Android 12 起需要主人到系统设置里允许）。 */
    fun canExact(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true

    /** 跳到系统的「闹钟和提醒」授权页；打不开就不跳，不崩。 */
    fun requestExactPermission(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
            .setData(Uri.fromParts("package", context.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    /** 有没有被放进电池优化白名单（国产 ROM 后台杀进程时，闹钟可能整批不响）。 */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = context.getSystemService(PowerManager::class.java) ?: return true
        return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(true)
    }

    /** 一键申请进白名单（系统弹窗，由主人点确认；被 ROM 改掉时退回设置页）。 */
    fun requestIgnoreBatteryOptimizations(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.fromParts("package", context.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(direct) }.isSuccess) return
        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(fallback) }
    }

    private fun pending(
        context: Context,
        key: String,
        kind: String?,
        id: String?,
        title: String?,
        body: String?,
        dueAt: String?,
        repeat: String?,
        source: String,
    ): PendingIntent {
        val intent = Intent(context, MirrorAlarmReceiver::class.java)
            .setAction(MirrorAlarmReceiver.ACTION_MIRROR_FIRE)
            .putExtra(MirrorAlarmReceiver.EXTRA_KEY, key)
            .putExtra(MirrorAlarmReceiver.EXTRA_KIND, kind)
            .putExtra(MirrorAlarmReceiver.EXTRA_ID, id)
            .putExtra(MirrorAlarmReceiver.EXTRA_TITLE, title)
            .putExtra(MirrorAlarmReceiver.EXTRA_BODY, body)
            .putExtra(MirrorAlarmReceiver.EXTRA_DUE, dueAt)
            .putExtra(MirrorAlarmReceiver.EXTRA_REPEAT, repeat)
            .putExtra(MirrorAlarmReceiver.EXTRA_SOURCE, source)
        return PendingIntent.getBroadcast(context, key.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun pending(context: Context, item: MirrorItemDto, source: String) = pending(
        context,
        item.key,
        item.kind,
        item.id,
        item.title,
        item.body,
        item.at,
        item.repeat,
        source,
    )
}
