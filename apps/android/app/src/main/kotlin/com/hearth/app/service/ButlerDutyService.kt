package com.hearth.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.hearth.app.MainActivity
import com.hearth.app.R
import com.hearth.core.data.prefs.AppPreferences
import com.hearth.core.data.stream.HearthStream
import com.hearth.core.data.stream.StreamState
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 管家值班（docs/LEAP.md L3.3）：主人开启后，一个**可见的**前台服务保持实时通道，
 * 服务端一有新通知、新待确认、新手机指令，几秒内就拉取并处理。
 *
 * 省电设计：
 * - 不轮询、不持有 WakeLock：只有一条 SSE 长连接，由服务端 45 秒心跳维持；系统休眠时连接断开也没关系，
 *   醒来后按指数退避重连，并全量拉取一次补上漏掉的；
 * - 收到事件后 debounce 2 秒再交给 WorkManager 执行一次同步（复用 SyncWorker），不在服务里做重活；
 * - 通知栏常驻一条低优先级通知，显示连接状态，主人随时可以从这里关闭。
 *
 * 不做隐藏式保活：主人关闭值班或清掉 App，服务就停，回到 15 分钟后台同步。
 */
@AndroidEntryPoint
class ButlerDutyService : Service() {
    @Inject lateinit var stream: HearthStream
    @Inject lateinit var prefs: AppPreferences

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val watchdog = DutyWatchdog()
    private var alertTicker: kotlinx.coroutines.Job? = null

    /** 离线期间每 30 秒回看一次；到 10 分钟立刻重刷通知（文案随 isAlertDue 变化）。 */
    private fun ensureAlertTicker() {
        if (alertTicker?.isActive == true) return
        alertTicker = scope.launch {
            while (true) {
                delay(30_000)
                if (watchdog.offlineSince == null) break // 已恢复在线，停掉回看
                if (watchdog.isAlertDue()) {
                    startInForeground(StreamState.Backoff)
                    break
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel(this)
        startInForeground(StreamState.Connecting)
        stream.start()

        // 事件 → 同步由 HearthApplication 统一处理；这里只负责把连接保持住、把状态显示在通知栏
        stream.state.onEach { s ->
            // E1-10：掉线超过 10 分钟，通知栏要如实说"连不上家里"，不能让主人以为一切正常
            watchdog.onState(s == StreamState.Live)
            if (s == StreamState.Backoff) ensureAlertTicker()
            startInForeground(s)
        }.launchIn(scope)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            scope.launch { prefs.setOnDuty(false) }
            stopSelf()
            return START_NOT_STICKY
        }
        // 被系统回收后，如果主人仍开着值班，系统会重新创建服务
        return START_STICKY
    }

    override fun onDestroy() {
        stream.stop()
        scope.cancel()
        super.onDestroy()
    }

    /**
     * 系统给的前台时长用完（Android 15+，只有按 dataSync 运行时才会发生）。
     * 回调后几秒内必须停下，否则 App 会被判崩溃。下次回到前台或开机时，值班会被重新拉起。
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    private fun startInForeground(state: StreamState) {
        // R08 P1：API 34+ 用 specialUse（无 6 小时上限，开机广播里也允许启动）；更早的系统按清单类型运行
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(state), type)
    }

    private fun notification(state: StreamState): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, ButlerDutyService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val text = when (state) {
            StreamState.Live -> "在线，家里有新情况会马上告诉你"
            StreamState.Connecting -> "正在连接家里的 Hearth…"
            StreamState.Backoff -> if (watchdog.isAlertDue()) "连不上家里（已 ${watchdog.offlineMs() / 60_000 + 1} 分钟），提醒可能延迟送达" else "暂时连不上家里，稍后自动重试"
            StreamState.Off -> "已停止"
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("管家在值班")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .addAction(0, "关闭值班", stop)
            .build()
    }

    companion object {
        private const val CHANNEL = "duty"
        private const val NOTIFICATION_ID = 42
        private const val ACTION_STOP = "com.hearth.app.duty.STOP"

        fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "管家值班", NotificationManager.IMPORTANCE_MIN).apply {
                    description = "开启“管家值班”时常驻的一条通知，显示与家里的连接状态"
                    setShowBadge(false)
                },
            )
        }

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, ButlerDutyService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ButlerDutyService::class.java))
        }
    }
}
