package com.hearth.app.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.hearth.app.notify.Notifications
import com.hearth.app.work.BackgroundWork
import com.hearth.core.data.mirror.AlarmKeys
import com.hearth.core.data.mirror.MirrorRepeat
import com.hearth.core.data.prefs.AppPreferences
import com.hearth.core.data.repository.MirrorFire
import com.hearth.core.data.repository.MirrorRepository
import com.hearth.core.data.repository.ReminderRepository
import com.hearth.core.network.MirrorItemDto
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.Instant
import javax.inject.Inject

/**
 * 镜像闹钟到点（.kiro 需求 15.2、15.4、15.5）。
 *
 * 顺序：先查「这条响过没有」→ 没响过才弹；抢占式写本机触发记录（另一侧的服务端推送再来就不重复弹）；
 * 然后把触发记录报给服务端，报不上就本机暂存，下次同步补报。
 * 重复提醒顺手排下一次，离线也不会断档（下次与服务端对齐时会自动校正）。
 */
@AndroidEntryPoint
class MirrorAlarmReceiver : BroadcastReceiver() {
    @Inject lateinit var mirror: MirrorRepository
    @Inject lateinit var prefs: AppPreferences
    @Inject lateinit var reminders: ReminderRepository

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_MIRROR_FIRE) return
        val key = intent.getStringExtra(EXTRA_KEY) ?: return
        val pendingResult = goAsync()
        scope.launch {
            try {
                val local = prefs.preferences.first()
                if (!local.localReminders) return@launch
                if (MirrorStore.isFired(context, key)) return@launch // 服务端推送已经响过这一声

                val firedAt = System.currentTimeMillis()
                val dueAt = intent.getStringExtra(EXTRA_DUE).orEmpty()
                val source = intent.getStringExtra(EXTRA_SOURCE) ?: SOURCE_MIRROR
                val id = intent.getStringExtra(EXTRA_ID)
                val kind = intent.getStringExtra(EXTRA_KIND) ?: "reminder"
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "提醒"
                val repeat = intent.getStringExtra(EXTRA_REPEAT)

                // 快照过时（提醒被改时间）时本机缓存会对不上键：不响这颗也不记账，等下次对齐自会撤掉。
                // 缓存里查不到不算过时（可能只是没同步到），宁可响一声也不静默吞掉提醒。
                if (kind == "reminder" && id != null) {
                    val cached = reminders.activeCached().firstOrNull { it.id == id }
                    if (cached != null && AlarmKeys.reminder(id, cached.dueAt) != key) {
                        MirrorAlarms.cancel(context, key)
                        MirrorStore.removeScheduled(context, listOf(key))
                        return@launch
                    }
                }

                if (!MirrorStore.markFired(context, key, firedAt, source)) return@launch

                Notifications.showMirror(
                    context = context,
                    key = key,
                    title = title,
                    body = intent.getStringExtra(EXTRA_BODY),
                    hidePreview = local.hidePreviews,
                    reminderId = if (kind == "reminder") id else null,
                    late = source == SOURCE_BACKFILL,
                )

                // 本机排下一次（离线不断档）；服务端推进后下次对齐会按服务端的时刻覆盖
                if (kind == "reminder" && id != null && dueAt.isNotBlank()) {
                    MirrorRepeat.nextUpcoming(dueAt, repeat, firedAt)?.let { next ->
                        val nextIso = Instant.ofEpochMilli(next).toString()
                        val nextKey = AlarmKeys.reminder(id, nextIso)
                        if (!MirrorStore.isFired(context, nextKey)) {
                            val item = MirrorItemDto(key = nextKey, kind = "reminder", id = id, title = title, at = nextIso, repeat = repeat)
                            MirrorAlarms.schedule(context, item, next)
                            MirrorStore.putScheduled(context, nextKey, next)
                        }
                    }
                }

                val fire = MirrorFire(key, dueAt, Instant.ofEpochMilli(firedAt).toString(), source)
                // 服务端入参有约束（key 3..120 字、时间必须是 ISO）：不合规的就只留本机记录，不反复报失败
                val reportable = dueAt.isNotBlank() && key.length in 3..120
                if (reportable && mirror.reportFired(listOf(fire)).isFailure) MirrorStore.addPendingReport(context, fire)
                // 让重复提醒在服务端也推进到下一次（沿用原有那条同步链路，不额外发请求）
                BackgroundWork.syncSoon(context)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_MIRROR_FIRE = "com.hearth.app.MIRROR_FIRE"
        const val EXTRA_KEY = "key"
        const val EXTRA_KIND = "kind"
        const val EXTRA_ID = "id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_BODY = "body"
        const val EXTRA_DUE = "due"
        const val EXTRA_REPEAT = "repeat"
        const val EXTRA_SOURCE = "source"
        const val SOURCE_MIRROR = "mirror"
        const val SOURCE_BACKFILL = "backfill"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
