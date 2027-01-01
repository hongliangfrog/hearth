package com.hearth.app.reminder

import android.content.Context
import com.hearth.app.notify.Notifications
import com.hearth.core.data.mirror.AlarmKeys
import com.hearth.core.data.mirror.MissDetector
import com.hearth.core.data.mirror.MirrorPlanner
import com.hearth.core.data.mirror.MirrorSyncRunner
import com.hearth.core.data.prefs.AppPreferences
import com.hearth.core.data.repository.MirrorFire
import com.hearth.core.data.repository.MirrorRepository
import com.hearth.core.model.OutboxItem
import com.hearth.core.network.MirrorItemDto
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 提醒双保险的对齐执行（.kiro 需求 15.2、15.4、15.5）。
 *
 * 一次同步做四件事：补报欠着的触发记录 → 拉服务端镜像并按 key 对齐本机闹钟 → 存快照 → 补弹漏发的。
 * 时机：App 前台与事件驱动（AlarmSync）、后台任务（SyncWorker，15 分钟）、开机与应用更新（BootReceiver）。
 * 纯计算都在 core/data/mirror 的纯函数里，这里只负责“照计划落机”。
 */
@Singleton
class MirrorSync @Inject constructor(
    @ApplicationContext private val context: Context,
    private val mirror: MirrorRepository,
    private val prefs: AppPreferences,
) : MirrorSyncRunner {
    /**
     * 进程冷启动后的第一次对齐不信本机账本（R15 真机测出）。
     *
     * 重启、force-stop、厂商「一键优化」都会把本应用的闹钟整批抹掉，而账本还写着「已排」；
     * MirrorPlanner 按 key 比对，时刻没变就判 keep → 这些截止提醒从此静默，直到主人改时间。
     * 真机证据：开机后重新同步，`dumpsys alarm` 里本应用只剩 1 条闹钟，账本里却有 12 条。
     * 因此每个进程的第一次对齐把「已排」当作空表，全部按新增重排；同一 key 的 PendingIntent
     * requestCode 固定（key.hashCode()），重复排是覆盖，不会响两遍。
     */
    @Volatile private var trustLedger = false

    /** 同步一次；返回本机排着的闹钟条数。失败原样抛出，调用方决定要不要提示。 */
    override suspend fun sync(trigger: String): Result<Int> {
        val local = prefs.preferences.first()
        if (!local.localReminders) {
            cancelAll()
            return Result.success(0)
        }
        flushPendingReports()
        val response = mirror.fetch().getOrElse { return Result.failure(it) }
        // 以服务端时间为准：手机自己时钟慢了会漏掉刚要响的节点
        val now = AlarmKeys.parseMillis(response.serverTime) ?: System.currentTimeMillis()
        val scheduled = if (trustLedger) MirrorStore.scheduled(context) else emptyMap()
        val plan = MirrorPlanner.plan(response.items, scheduled, MirrorStore.firedKeys(context), now)
        trustLedger = true

        (plan.cancel + plan.dropped).forEach { key -> MirrorAlarms.cancel(context, key) }
        MirrorStore.removeScheduled(context, plan.cancel + plan.dropped)
        (plan.add + plan.update).forEach { item ->
            val at = AlarmKeys.parseMillis(item.at) ?: return@forEach
            MirrorAlarms.schedule(context, item, at)
            MirrorStore.putScheduled(context, item.key, at)
        }
        MirrorStore.saveSnapshot(context, response.items, response.serverTime)
        backfillMisses(response.items, now, local.hidePreviews)
        return Result.success(MirrorStore.scheduled(context).size)
    }

    /** 服务端推送先响过的那几声记到本机账上，镜像闹钟到点就不再重复弹（需求 15.4）。 */
    suspend fun notePushFired(items: List<OutboxItem>) {
        if (items.isEmpty()) return
        val local = prefs.preferences.first()
        if (!local.localReminders) return
        MirrorStore.markPushFired(
            context,
            reminderIds = items.mapNotNull { it.ref.reminderId }.toSet(),
            matterIds = items.mapNotNull { it.ref.matterId }.toSet(),
            nowMillis = System.currentTimeMillis(),
        )
    }

    /** 把上次没报成功的触发记录补报掉（联网就补，不阻塞对齐）。 */
    suspend fun flushPendingReports() {
        val pending = MirrorStore.pendingReports(context)
        if (pending.isEmpty()) return
        for (batch in pending.chunked(REPORT_BATCH)) {
            if (mirror.reportFired(batch).isSuccess) MirrorStore.clearPendingReports(context, batch.map { it.key })
        }
    }

    /**
     * 漏发补弹（需求 15.5）：拿快照算「到期超过宽限、两侧都没记录」的条目，补弹一次并标 backfill。
     * 只补最近 [BACKFILL_WINDOW_MS] 之内的——更早的补了只会让主人困惑，交给服务端诊断页统计。
     */
    private suspend fun backfillMisses(items: List<MirrorItemDto>, now: Long, hidePreview: Boolean) {
        val fired = MirrorStore.firedKeys(context)
        val misses = MissDetector.misses(items, fired, now).filter { now - (AlarmKeys.parseMillis(it.at) ?: now) <= BACKFILL_WINDOW_MS }
        for (m in misses.take(MAX_BACKFILL)) {
            if (!MirrorStore.markFired(context, m.key, now, MirrorAlarmReceiver.SOURCE_BACKFILL)) continue
            Notifications.showMirror(
                context = context,
                key = m.key,
                title = m.title,
                body = m.body,
                hidePreview = hidePreview,
                reminderId = if (m.kind == "reminder") m.id else null,
                late = true,
            )
            val dueAt = m.at
            if (dueAt.isNotBlank() && m.key.length in 3..120) {
                val fire = MirrorFire(m.key, dueAt, Instant.ofEpochMilli(now).toString(), MirrorAlarmReceiver.SOURCE_BACKFILL)
                if (mirror.reportFired(listOf(fire)).isFailure) MirrorStore.addPendingReport(context, fire)
            }
        }
    }

    /** 关掉「本机提醒」时把镜像闹钟全撤掉。 */
    fun cancelAll() {
        val keys = MirrorStore.scheduled(context).keys.toList()
        keys.forEach { MirrorAlarms.cancel(context, it) }
        MirrorStore.removeScheduled(context, keys)
    }

    // ---------------- 权限与诊断 ----------------

    /** 允许准时提醒吗（Android 12+ 需要主人到系统设置里同意）。 */
    override fun exactAlarmAllowed(): Boolean = MirrorAlarms.canExact(context)

    /** 已在电池优化白名单里（国产 ROM 后台杀进程时这决定闹钟会不会整批哑掉）。 */
    override fun batteryWhitelisted(): Boolean = MirrorAlarms.isIgnoringBatteryOptimizations(context)

    override fun requestExactAlarmPermission() = MirrorAlarms.requestExactPermission(context)

    override fun requestBatteryWhitelist() = MirrorAlarms.requestIgnoreBatteryOptimizations(context)

    /** 诊断页：服务端统计的漏发与最近触发。 */
    suspend fun misses() = mirror.misses()

    /** 诊断页：让服务端重新自查一遍漏发。 */
    suspend fun rescan() = mirror.scan()

    /** 本机快照里的闹钟排期（诊断用，不联网）。 */
    fun scheduledCount(): Int = MirrorStore.scheduled(context).size

    private companion object {
        const val REPORT_BATCH = 200
        const val MAX_BACKFILL = 5
        const val BACKFILL_WINDOW_MS = 24L * 3600_000L
    }
}
