package com.hearth.core.signals

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.hearth.core.data.repository.SignalRepository
import com.hearth.core.data.signals.SignalFilter
import com.hearth.core.model.RawSignal
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.time.Instant
import javax.inject.Inject

/**
 * 通知监听：银行、快递、出行等白名单 App 的通知 → 过滤 → 入队 → 触发上传。
 * 进行中的通知（音乐、下载进度）、群组摘要、自己的通知都忽略。
 */
@AndroidEntryPoint
class HearthNotificationListener : NotificationListenerService() {
    @Inject lateinit var signals: SignalRepository
    @Inject lateinit var settings: SignalSettings
    @Inject lateinit var onDevice: com.hearth.core.data.ondevice.OnDevicePrefs

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val n = sbn.notification ?: return
        if (sbn.packageName == packageName || sbn.isOngoing) return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val extras = n.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val body = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        val text = listOfNotNull(title, body).joinToString(" ").trim()

        scope.launch {
            val p = settings.current()
            if (!p.notifications) return@launch
            // 全量通知模式（设置里开启）：系统类之外都收，噪音由价值过滤去掉；默认只收白名单类
            val all = onDevice.current().allNotifications && !EXCLUDED_PKG.containsMatchIn(sbn.packageName) && text.length >= 6
            if (!all && !SignalFilter.acceptNotification(sbn.packageName, text, p.extraApps)) return@launch
            // 同一条通知更新时 key 不变、postTime 变化：以 key + postTime 作为来源 ID，内容变化会被当作新信号
            signals.capture(
                listOf(
                    RawSignal(
                        sourceId = "notif:${sbn.key}:${sbn.postTime}",
                        source = "notification",
                        sender = SignalFilter.senderLabel(sbn.packageName),
                        title = title,
                        text = body.ifBlank { text },
                        receivedAt = Instant.ofEpochMilli(sbn.postTime).toString(),
                    ),
                ),
            )
            SignalUpload.soon(applicationContext)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        val EXCLUDED_PKG = Regex("^(android|com\\.android\\.|com\\.hihonor\\.|com\\.huawei\\.|com\\.miui\\.|com\\.google\\.android\\.(gms|apps\\.nexuslauncher))")
    }
}

/** 新短信：服务类短信入队并触发上传；个人短信和验证码不采集。 */
@AndroidEntryPoint
class SmsReceiver : BroadcastReceiver() {
    @Inject lateinit var signals: SignalRepository
    @Inject lateinit var settings: SignalSettings

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (parts.isEmpty()) return
        // 长短信会拆成多段，按发件人合并
        val sender = parts.first().displayOriginatingAddress
        val text = parts.joinToString("") { it.displayMessageBody.orEmpty() }
        val at = parts.first().timestampMillis

        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val p = settings.current()
                val keep = if (p.sms) SignalFilter.smsToCapture(sender, text) else null
                if (keep != null) {
                    signals.capture(listOf(RawSignal("sms:$sender:$at", "sms", sender, null, keep, Instant.ofEpochMilli(at).toString())))
                    SignalUpload.soon(context.applicationContext)
                }
            } finally {
                pending.finish()
            }
        }
    }
}

/** 从系统短信库导入近 N 天的服务类短信（入职时一次性执行，需要 READ_SMS）。 */
object SmsBackfill {
    fun read(context: Context, days: Int = 30, limit: Int = 500): List<RawSignal> {
        val since = System.currentTimeMillis() - days * 86_400_000L
        val out = mutableListOf<RawSignal>()
        context.contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
            "${Telephony.Sms.DATE} >= ?",
            arrayOf(since.toString()),
            "${Telephony.Sms.DATE} DESC",
        )?.use { c ->
            val addr = c.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
            val body = c.getColumnIndexOrThrow(Telephony.Sms.BODY)
            val date = c.getColumnIndexOrThrow(Telephony.Sms.DATE)
            while (c.moveToNext() && out.size < limit) {
                val sender = c.getString(addr)
                val text = c.getString(body).orEmpty()
                val at = c.getLong(date)
                SignalFilter.smsToCapture(sender, text)?.let { keep ->
                    // 与实时接收的来源 ID 规则一致，服务端据此去重
                    out += RawSignal("sms:$sender:$at", "sms", sender, null, keep, Instant.ofEpochMilli(at).toString())
                }
            }
        }
        return out
    }
}
