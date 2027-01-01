package com.hearth.core.signals.device

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Build
import android.os.Process
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * 记忆页“设备数据”卡的指标（docs/UI_REDESIGN.md 5.4）：步数、今天屏幕时间、电量、最近一次充电状态。
 * 取不到（没权限、设备没有传感器）的指标返回 null，界面显示 “--” 并引导去权限中心。
 *
 * 只读取汇总数字，不读内容；使用屏幕时间需要“使用情况访问”，步数需要“身体活动”。
 */
@Singleton
class DeviceMetrics @Inject constructor(@ApplicationContext private val context: Context) {

    data class Snapshot(
        /** 自开机以来的步数（计步传感器的累计值，无法得到“今天”的精确值，界面标注“开机以来”） */
        val stepsSinceBoot: Long?,
        /** 今天前台使用总分钟数 */
        val screenMinutesToday: Int?,
        val batteryPercent: Int?,
        val charging: Boolean?,
        val stepsPermitted: Boolean,
        val usagePermitted: Boolean,
    )

    suspend fun read(): Snapshot {
        val stepsOk = Build.VERSION.SDK_INT < 29 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
        val usageOk = usageAllowed()
        val (pct, charging) = battery()
        return Snapshot(
            stepsSinceBoot = if (stepsOk) steps() else null,
            screenMinutesToday = if (usageOk) screenMinutes() else null,
            batteryPercent = pct,
            charging = charging,
            stepsPermitted = stepsOk,
            usagePermitted = usageOk,
        )
    }

    private fun battery(): Pair<Int?, Boolean?> {
        val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null to null
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else null
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        return pct to charging
    }

    private fun usageAllowed(): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java)
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun screenMinutes(): Int? = runCatching {
        val zone = ZoneId.systemDefault()
        val start = LocalDate.now().atStartOfDay(zone).toInstant().toEpochMilli()
        val usm = context.getSystemService(UsageStatsManager::class.java)
        val total = usm.queryAndAggregateUsageStats(start, System.currentTimeMillis()).values
            .filter { it.packageName != context.packageName }
            .sumOf { it.totalTimeInForeground }
        (total / 60_000).toInt()
    }.getOrNull()

    /** 计步传感器只在有变化时回调；等待最多 1.5 秒拿一次当前累计值。 */
    private suspend fun steps(): Long? {
        val sm = context.getSystemService(SensorManager::class.java) ?: return null
        val sensor = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return null
        return withTimeoutOrNull(1_500) {
            suspendCancellableCoroutine { cont ->
                val l = object : SensorEventListener {
                    override fun onSensorChanged(e: SensorEvent) {
                        sm.unregisterListener(this)
                        if (cont.isActive) cont.resume(e.values.firstOrNull()?.toLong())
                    }

                    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) = Unit
                }
                sm.registerListener(l, sensor, SensorManager.SENSOR_DELAY_NORMAL)
                cont.invokeOnCancellation { sm.unregisterListener(l) }
            }
        }
    }
}

/** 把分钟数写成“2 小时 5 分钟”。 */
fun durationText(minutes: Int): String = when {
    minutes >= 60 -> "${minutes / 60} 小时 ${minutes % 60} 分钟"
    else -> "$minutes 分钟"
}
