package com.hearth.core.data.ondevice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * 端侧模型运行期间的前台服务：让系统知道 App 在干活（荣耀等 ROM 会回收后台进程，推理子进程随之被杀）。
 * 通知常驻、可见——推理在本机进行的状态主人随时看得见。模型空闲卸载后服务自动停止。
 */
class LocalLlmService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "端侧模型", NotificationManager.IMPORTANCE_MIN))
        }
        val n: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle("端侧管家运行中")
            .setContentText("模型在这台手机上运行，数据不出手机；空闲 10 分钟自动释放")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(ID, n)
            }
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "ondevice_llm"
        private const val ID = 7301

        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, LocalLlmService::class.java)) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, LocalLlmService::class.java)) }
        }
    }
}
