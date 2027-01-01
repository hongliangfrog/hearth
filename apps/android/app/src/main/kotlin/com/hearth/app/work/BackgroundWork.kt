package com.hearth.app.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.hearth.app.notify.Notifications
import com.hearth.app.reminder.LocalAlarms
import com.hearth.core.data.prefs.AppPreferences
import com.hearth.core.data.repository.InboxRepository
import com.hearth.core.data.repository.ReminderRepository
import com.hearth.app.widget.ButlerWidget
import com.hearth.core.data.repository.ButlerRepository
import com.hearth.core.data.repository.SignalRepository
import com.hearth.core.data.session.SessionStore
import com.hearth.core.data.sync.Heartbeat
import com.hearth.core.model.HearthException
import com.hearth.core.signals.CalendarReader
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * 后台同步（docs/ANDROID.md 第 7 章）：
 * - 提醒：拉取全部提醒，刷新本机缓存并重设本机闹钟；
 * - 待确认：有新的待确认操作时发通知（只显示数量）。
 */
@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val session: SessionStore,
    private val reminders: ReminderRepository,
    private val inbox: InboxRepository,
    private val prefs: AppPreferences,
    private val signals: SignalRepository,
    private val butler: ButlerRepository,
    private val senses: com.hearth.core.signals.device.DeviceSenses,
    private val offlineOps: com.hearth.core.data.sync.OfflineOps,
    private val usageReporter: com.hearth.core.data.agent.DeviceUsageReporter,
    private val mirror: com.hearth.app.reminder.MirrorSync,
    private val outboxPuller: com.hearth.app.notify.OutboxPuller,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (session.current() == null) return Result.success()
        val local = prefs.preferences.first()

        // 同步写入本机缓存；在进程存活时 AlarmSync 会据此重设闹钟，这里再直接设置一次，
        // 保证由系统单独拉起 Worker（进程刚启动）时闹钟也是最新的
        // 兜底上传积压的信号（实时上传失败或进程被杀时）
        signals.flush()

        // 回放离线期间排队的操作（建提醒、随手交代），并把直连用量报给家里进预算
        // （docs/shengji/UPGRADE_REQUIREMENTS.md D-3b、C-5）
        offlineOps.flush()
        usageReporter.flush()

        // 系统日历（已授权时）：未来 30 天的日程，供管家做冲突提醒与简报
        CalendarReader.read(applicationContext)?.let { signals.syncCalendar(it) }

        // 管家的感官与双手（docs/STEWARD.md）：上报能力清单、采集已开启的感官、执行管家交给手机的动作
        runCatching { senses.syncAll() }

        // 管家通知收件箱：拉取新通知在本机弹出（提醒已由本机闹钟负责时不重复弹）。
        // 与实时通道共用 OutboxPuller（R08 P3），同一条不会弹两次
        outboxPuller.pull()

        // 桌面小组件：今天的一句话
        butler.briefing().onSuccess { b -> ButlerWidget.update(applicationContext, b.headline) }

        val synced = reminders.sync()
        synced.onSuccess { list ->
            if (local.localReminders) LocalAlarms.reschedule(applicationContext, list) else LocalAlarms.cancelAll(applicationContext)
        }
        // 提醒双保险（需求 15.2、15.5）：和服务端镜像清单对账，顺带补弹漏发的那几声
        mirror.sync("worker")

        if (local.confirmationAlerts) {
            inbox.pending().onSuccess { list ->
                val ids = list.map { it.id }.toSet()
                val notified = prefs.notifiedPendingIds.first()
                when {
                    ids.isEmpty() -> Notifications.cancelConfirmations(applicationContext)
                    (ids - notified).isNotEmpty() -> Notifications.showConfirmations(applicationContext, ids.size)
                }
                prefs.setNotifiedPendingIds(ids)
            }
        }

        val error = synced.exceptionOrNull() as? HearthException
        // 心跳：令牌失效不算失联（家里在，只是要重新配对）；手机自己没网时不判定，避免飞行模式误报
        if (phoneOnline()) heartbeat(reachable = synced.isSuccess || error?.isUnauthorized == true)
        return when {
            error == null -> Result.success()
            error.isUnauthorized -> Result.success() // 令牌失效：等用户重新配对，不重试
            else -> Result.retry()
        }
    }

    /** 手机自己有没有网（有可用的默认网络即可，不要求“已验证”）。 */
    private fun phoneOnline(): Boolean {
        val cm = applicationContext.getSystemService(android.net.ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private suspend fun heartbeat(reachable: Boolean) {
        val now = System.currentTimeMillis()
        val last = prefs.lastContactMs()
        when (val d = Heartbeat.decide(now, reachable, last, prefs.lostAlerted())) {
            is Heartbeat.Decision.Lost -> {
                Notifications.showLostContact(applicationContext, Heartbeat.durationLabel(now - d.sinceMs))
                prefs.setLostAlerted(true)
            }
            is Heartbeat.Decision.Recovered -> {
                Notifications.showRecovered(applicationContext, Heartbeat.durationLabel(d.downMs))
                prefs.setLostAlerted(false)
            }
            Heartbeat.Decision.Quiet -> Unit
        }
        if (reachable) prefs.setLastContactMs(now) else if (last <= 0) prefs.setLastContactMs(now)
    }

}

object BackgroundWork {
    private const val PERIODIC = "hearth-sync"
    private const val ONCE = "hearth-sync-now"
    private const val COMMANDS = "hearth-device-commands"

    /**
     * 不设网络约束：WorkManager 的 CONNECTED 要求系统判定网络“已验证”，
     * 家庭内网、国内 Wi-Fi（Google 验证不通）、Tailscale 下可能长期不满足，后台同步就永远不跑。
     * 连不上家里时请求失败，按 Result.retry() 退避重试，心跳据此判断失联。
     */
    private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build()

    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    fun syncNow(context: Context) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(constraints).build()
        WorkManager.getInstance(context).enqueueUniqueWork(ONCE, ExistingWorkPolicy.REPLACE, request)
    }

    /**
     * 实时通道触发的同步（docs/LEAP.md L3.2）：正在同步时追加一次，不打断进行中的，
     * 保证同步期间到达的新事件也会被处理。
     */
    fun syncSoon(context: Context) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(constraints).build()
        WorkManager.getInstance(context).enqueueUniqueWork(STREAM, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    private const val STREAM = "hearth-sync-stream"

    /**
     * 管家交给手机的动作要几秒内跳起来执行（R05 W9.3、需求 10.3）：服务端那个工具最多等 20 秒，
     * 普通后台任务在 App 退到后台时可能被推迟几分钟，管家只能拿到“稍后出现”。
     * 走 expedited；系统配额用尽时退成普通任务（不会报错、不会丢动作）。
     * 用 APPEND_OR_REPLACE：正在执行的动作不会被打断。
     */
    fun runCommandsNow(context: Context) {
        val request = OneTimeWorkRequestBuilder<DeviceCommandsWorker>()
            .setConstraints(constraints)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(COMMANDS, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    fun cancelAll(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
        WorkManager.getInstance(context).cancelUniqueWork(ONCE)
        WorkManager.getInstance(context).cancelUniqueWork(COMMANDS)
    }
}
