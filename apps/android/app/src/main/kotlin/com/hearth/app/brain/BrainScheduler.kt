package com.hearth.app.brain

import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.hearth.core.data.brain.BrainTrigger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 后台任务时间表（ODA M4 / M5）。全部是 WorkManager 周期任务，任务内部自己判断开关和条件，
 * 所以这里无条件排上，省得开关变化时重排。时刻类任务用"首次延迟 + 24 小时周期"，系统省电时可能晚几分钟。
 *
 *   07:30 早间简报 ｜ 21:30 晚间复盘 ｜ 周日 20:00 周复盘 ｜ 每 30 分钟 截止扫描 ｜ 10:00 洞察扫描
 *   22:00 价值复核 ｜ 03:00 清理 ｜ 充电+空闲 记忆提炼、抽取队列 ｜ 6 小时 相册 ｜ 30 分钟 邮件 ｜ 15 分钟 同步家里
 */
@Singleton
class BrainScheduler @Inject constructor(@ApplicationContext private val context: Context) : BrainTrigger {
    private val wm get() = WorkManager.getInstance(context)

    fun start() {
        daily("todayCurate", 7, 0) // Today 卡片的每日编辑：在早安简报前排好顺序、改好措辞（V3 3.10）
        daily("morningBrief", 7, 30)
        daily("eveningReview", 21, 30)
        weekly("weeklyReview", java.time.DayOfWeek.SUNDAY, 20, 0)
        daily("monthlyReview", 8, 0) // 每月 1–7 日补跑一次上个月的复盘（已生成就跳过）
        daily("insightScan", 10, 0)
        daily("valueReview", 22, 0)
        daily("cleanup", 3, 0, charging = true)
        every("deadlineScan", 30)
        every("homeSync", 15)
        every("mailPoll", 30)
        every("albumScan", 360)
        every("task", 15)
        // 不再要求「充电 + 空闲」：那个约束对云端大脑也生效，云端模式下抽取和提炼几乎不跑（D3）。
        // 本机模型的保护挪到任务里（BrainClient.heavyBackgroundOk：没在充电就推迟）
        every("extract", 360)
        every("distill", 24 * 60)
        // 智能体团队的主动消息（docs/AGENT_TEAM_DESIGN.md）：任务里自己判断有没有话说、开没开、每天上限
        weekly("financeWeekly", java.time.DayOfWeek.SUNDAY, 19, 0)
        daily("nutritionEvening", 20, 30)
        weekly("nutritionWeekly", java.time.DayOfWeek.SUNDAY, 19, 30)
        daily("studyDaily", 21, 0)
        weekly("beliefWeekly", java.time.DayOfWeek.SATURDAY, 10, 0)
        weekly("shopWeekly", java.time.DayOfWeek.SATURDAY, 9, 30)
        // 首次安装后补一次基线（日记 / 短信回算），之后幂等
        soon("baseline", 120)
    }

    override fun soon(job: String, delaySeconds: Long) {
        val req = OneTimeWorkRequestBuilder<BrainWorker>()
            .setInputData(Data.Builder().putString(BrainWorker.KEY_JOB, job).build())
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .build()
        wm.enqueueUniqueWork("oda-now-$job", ExistingWorkPolicy.KEEP, req)
    }

    private fun every(job: String, minutes: Long, idleCharging: Boolean = false) {
        val b = PeriodicWorkRequestBuilder<BrainWorker>(maxOf(15L, minutes), TimeUnit.MINUTES)
            .setInputData(Data.Builder().putString(BrainWorker.KEY_JOB, job).build())
        if (idleCharging) b.setConstraints(Constraints.Builder().setRequiresCharging(true).setRequiresDeviceIdle(true).build())
        wm.enqueueUniquePeriodicWork("oda-$job", ExistingPeriodicWorkPolicy.UPDATE, b.build())
    }

    private fun daily(job: String, hour: Int, minute: Int, charging: Boolean = false) {
        val now = LocalDateTime.now()
        var at = now.toLocalDate().atTime(hour, minute)
        if (!at.isAfter(now)) at = at.plusDays(1)
        val b = PeriodicWorkRequestBuilder<BrainWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(Duration.between(now, at).toMinutes().coerceAtLeast(1), TimeUnit.MINUTES)
            .setInputData(Data.Builder().putString(BrainWorker.KEY_JOB, job).build())
        if (charging) b.setConstraints(Constraints.Builder().setRequiresCharging(true).build())
        wm.enqueueUniquePeriodicWork("oda-$job", ExistingPeriodicWorkPolicy.UPDATE, b.build())
    }

    private fun weekly(job: String, day: java.time.DayOfWeek, hour: Int, minute: Int) {
        val z = ZonedDateTime.now()
        var at = z.with(java.time.temporal.TemporalAdjusters.nextOrSame(day)).withHour(hour).withMinute(minute).withSecond(0)
        if (!at.isAfter(z)) at = at.plusWeeks(1)
        val b = PeriodicWorkRequestBuilder<BrainWorker>(7, TimeUnit.DAYS)
            .setInitialDelay(Duration.between(z, at).toMinutes().coerceAtLeast(1), TimeUnit.MINUTES)
            .setInputData(Data.Builder().putString(BrainWorker.KEY_JOB, job).build())
        wm.enqueueUniquePeriodicWork("oda-$job", ExistingPeriodicWorkPolicy.UPDATE, b.build())
    }
}
