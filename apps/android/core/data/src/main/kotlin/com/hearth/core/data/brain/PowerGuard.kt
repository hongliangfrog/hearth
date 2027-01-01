package com.hearth.core.data.brain

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

enum class Heat { OK, WARM, HOT }

/**
 * 过热、低内存、低电量时的降级（ODA M7-3）：
 * 前台对话——过热或内存紧时缩短回答、走规则快路径；后台推理——只在充电或电量足、不过热、内存够时才跑。
 */
@Singleton
class PowerGuard @Inject constructor(@ApplicationContext private val context: Context) {

    fun heat(): Heat {
        if (Build.VERSION.SDK_INT < 29) return Heat.OK
        val pm = context.getSystemService(PowerManager::class.java) ?: return Heat.OK
        return when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_SEVERE, PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_EMERGENCY, PowerManager.THERMAL_STATUS_SHUTDOWN -> Heat.HOT
            PowerManager.THERMAL_STATUS_MODERATE -> Heat.WARM
            else -> Heat.OK
        }
    }

    fun lowMemory(): Boolean {
        val am = context.getSystemService(ActivityManager::class.java) ?: return false
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return mi.lowMemory || mi.availMem < 900L * 1024 * 1024
    }

    private fun battery(): Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

    fun charging(): Boolean {
        val s = battery()?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: return false
        return s == BatteryManager.BATTERY_STATUS_CHARGING || s == BatteryManager.BATTERY_STATUS_FULL
    }

    fun batteryPercent(): Int {
        val i = battery() ?: return 100
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return if (level < 0) 100 else level * 100 / scale
    }

    /** 后台推理（抽取、复盘、看图批处理）是否可以跑。 */
    fun backgroundInferenceOk(): Boolean = heat() != Heat.HOT && !lowMemory() && (charging() || batteryPercent() >= 50)

    /** 前台对话的回答长度上限：过热或内存紧时压短。 */
    fun maxAnswerTokens(): Int = when {
        heat() == Heat.HOT || lowMemory() -> 180
        heat() == Heat.WARM -> 320
        else -> 600
    }
}
