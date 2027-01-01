package com.hearth.app.notify

import android.content.Context
import com.hearth.app.reminder.MirrorSync
import com.hearth.core.data.prefs.AppPreferences
import com.hearth.core.data.repository.ButlerRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 管家通知收件箱的拉取与弹出（R08 P3）。
 *
 * 两处会调用：实时通道收到 outbox 事件时直接在进程里拉（几秒内弹出，不经过 WorkManager），
 * 以及后台同步 SyncWorker 兜底。两处共用这把锁和同一个游标，同一条不会弹两次。
 */
@Singleton
class OutboxPuller @Inject constructor(
    @ApplicationContext private val context: Context,
    private val butler: ButlerRepository,
    private val prefs: AppPreferences,
    private val mirror: MirrorSync,
) {
    private val lock = Mutex()

    /** 拉一次并弹出；返回本次弹出的条数。网络失败原样返回，由调用方决定是否重试。 */
    suspend fun pull(): Result<Int> = lock.withLock {
        val local = prefs.preferences.first()
        // 本机闹钟负责提醒时，提醒类的推送不重复弹
        val skipReminders = local.localReminders
        butler.outbox(prefs.outboxCursor()).map { r ->
            val shown = r.items.filterNot { skipReminders && it.ref.reminderId != null }
            shown.forEach { Notifications.showButler(context, it, local.hidePreviews) }
            // 服务端推送先响了：记到本机镜像账上，同一个节点不再响第二遍（需求 15.4）
            mirror.notePushFired(shown)
            r.cursor?.let { prefs.setOutboxCursor(it) }
            shown.size
        }
    }
}
