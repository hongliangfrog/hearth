package com.hearth.core.signals.device

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.CalendarContract
import com.hearth.core.data.brain.CalEvent
import com.hearth.core.data.brain.DeviceActions
import com.hearth.core.signals.CalendarReader
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 管家的"手"（ODA M4-12 / M4-13）：读日历、打开日历新建页、打开 App、起草短信或邮件、读当前屏幕文字。
 * 凡是会对外产生效果的（发送、保存日程），只打开系统的编辑页，最后一下由主人点——所以不越权。
 */
@Singleton
class DeviceActionsImpl @Inject constructor(@ApplicationContext private val context: Context) : DeviceActions {
    override suspend fun calendarEvents(days: Int): List<CalEvent> {
        val w = CalendarReader.read(context, days) ?: return emptyList()
        val now = System.currentTimeMillis() - 3_600_000L
        return w.events.mapNotNull { e ->
            val s = runCatching { Instant.parse(e.startAt).toEpochMilli() }.getOrNull() ?: return@mapNotNull null
            val en = runCatching { Instant.parse(e.endAt).toEpochMilli() }.getOrDefault(s + 3_600_000L)
            if (en < now) null else CalEvent(e.title, s, en, e.location, e.allDay)
        }.take(30)
    }

    override fun calendarInsert(title: String, startMillis: Long, endMillis: Long, location: String?): Boolean = runCatching {
        context.startActivity(
            Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, title)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMillis)
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMillis)
                .apply { location?.let { putExtra(CalendarContract.Events.EVENT_LOCATION, it) } }
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.isSuccess

    override fun openApp(nameOrPackage: String): Boolean {
        val pm = context.packageManager
        val pkg = if (nameOrPackage.contains('.')) nameOrPackage else
            pm.getInstalledApplications(0).firstOrNull { pm.getApplicationLabel(it).toString().contains(nameOrPackage, ignoreCase = true) }?.packageName
        val intent = pkg?.let { pm.getLaunchIntentForPackage(it) } ?: return false
        return runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }

    override fun draft(kind: String, to: String?, body: String): Boolean = runCatching {
        val i = if (kind == "sms") Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${to.orEmpty()}")).putExtra("sms_body", body)
        else Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${to.orEmpty()}")).putExtra(Intent.EXTRA_TEXT, body)
        context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.isSuccess

    override fun screenText(): String? {
        val svc = HearthAccessibilityService.instance ?: return null
        val snap = runCatching { svc.snapshot() }.getOrNull() ?: return null
        return snap.nodes.joinToString("\n") { it.text }.take(3000).takeIf { it.isNotBlank() }
    }
}
