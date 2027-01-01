package com.hearth.app.reminder

import android.content.Context
import com.hearth.core.data.repository.MirrorFire
import com.hearth.core.network.MirrorItemDto
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer

/*
 * 提醒双保险的本机账本（.kiro 需求 15.2、15.4、15.5）。
 *
 * 三张表，都用 SharedPreferences 存（与 LocalAlarms 同一风格，不引 Room 迁移）：
 *   sched   本机已排的镜像闹钟：key|触发毫秒
 *   fired   已经响过的键：key|响的毫秒|来源（mirror / backfill / push）——两端去重都靠它
 *   pending 没报成功的触发记录，联网后补报
 *   snap    上一次服务端镜像清单的原样快照（离线时漏发扫描、以及“本机闹钟别和推送重复响”要用）
 *
 * 键的规则与服务端一致，见 core/data/mirror/AlarmKeys。
 */
object MirrorStore {
    private const val PREFS = "mirror_alarms"
    private const val KEY_SCHED = "sched"
    private const val KEY_FIRED = "fired"
    private const val KEY_PENDING = "pending"
    private const val KEY_SNAP = "snapshot"
    private const val KEY_SYNCED = "synced_at_ms"
    private const val KEY_SERVER_TIME = "server_time"

    /** 触发记录最多留这么老/这么多条：只用于本机去重，够覆盖 60 天窗口即可。 */
    private const val FIRED_KEEP = 800
    private const val PENDING_KEEP = 200

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; encodeDefaults = true }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---------------- 已排闹钟 ----------------

    fun scheduled(context: Context): Map<String, Long> =
        prefs(context).getStringSet(KEY_SCHED, emptySet()).orEmpty().mapNotNull { line ->
            val p = line.split('|')
            val at = p.getOrNull(1)?.toLongOrNull()
            if (p.size < 2 || at == null) null else p[0] to at
        }.toMap()

    fun putScheduled(context: Context, key: String, atMillis: Long) {
        val set = prefs(context).getStringSet(KEY_SCHED, emptySet()).orEmpty().toMutableSet()
        set.removeIf { it.startsWith("$key|") }
        set += "$key|$atMillis"
        prefs(context).edit().putStringSet(KEY_SCHED, set).apply()
    }

    fun removeScheduled(context: Context, keys: Collection<String>) {
        if (keys.isEmpty()) return
        val drop = keys.toSet()
        val set = prefs(context).getStringSet(KEY_SCHED, emptySet()).orEmpty().filterNot { it.substringBefore('|') in drop }.toSet()
        prefs(context).edit().putStringSet(KEY_SCHED, set).apply()
    }

    // ---------------- 触发记录 ----------------

    /** 已响过的键（本机镜像 + 服务端推送都记在这里，去重靠它）。 */
    fun firedKeys(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_FIRED, emptySet()).orEmpty().map { it.substringBefore('|') }.toSet()

    fun isFired(context: Context, key: String): Boolean = firedKeys(context).contains(key)

    /** 记一次触发；同一键只记第一次（返回是否首次，非首次说明另一侧已经响过）。 */
    fun markFired(context: Context, key: String, atMillis: Long, source: String): Boolean {
        val set = prefs(context).getStringSet(KEY_FIRED, emptySet()).orEmpty().toMutableSet()
        if (set.any { it.substringBefore('|') == key }) return false
        set += "$key|$atMillis|$source"
        // 只留最近 FIRED_KEEP 条（按响的时间倒序）；行的格式是 key|毫秒|来源
        val trimmed = set.sortedByDescending { line -> line.split('|').getOrNull(1)?.toLongOrNull() ?: 0L }
            .take(FIRED_KEEP)
        prefs(context).edit().putStringSet(KEY_FIRED, trimmed.toSet()).apply()
        return true
    }

    // ---------------- 待补报 ----------------

    fun pendingReports(context: Context): List<MirrorFire> =
        prefs(context).getStringSet(KEY_PENDING, emptySet()).orEmpty().mapNotNull { MirrorFire.decode(it) }

    fun addPendingReport(context: Context, fire: MirrorFire) {
        // takeLast 是 List 上的操作，Set 没有（而且不保证顺序）；
        // 先收拢成一个按写入顺序排的 List 再截，「超出上限丢最老的」这句话才站得住。
        // （SharedPreferences 的 StringSet 读回来会打乱顺序，所以这个“旧”是尽力而为，
        // 反正触发记录只是诊断数据，丢了不影响家庭数据。）
        val items = prefs(context).getStringSet(KEY_PENDING, emptySet()).orEmpty()
            .filterNot { it.startsWith("${fire.key}|") }
            .toMutableList()
        items += fire.encode()
        val keep = items.takeLast(PENDING_KEEP)
        prefs(context).edit().putStringSet(KEY_PENDING, keep.toSet()).apply()
    }

    fun clearPendingReports(context: Context, keys: Collection<String>) {
        if (keys.isEmpty()) return
        val drop = keys.toSet()
        val set = prefs(context).getStringSet(KEY_PENDING, emptySet()).orEmpty().filterNot { it.substringBefore('|') in drop }.toSet()
        prefs(context).edit().putStringSet(KEY_PENDING, set).apply()
    }

    // ---------------- 服务端快照 ----------------

    fun saveSnapshot(context: Context, items: List<MirrorItemDto>, serverTime: String) {
        val raw = runCatching { json.encodeToString(serializer<List<MirrorItemDto>>(), items) }.getOrNull() ?: return
        prefs(context).edit()
            .putString(KEY_SNAP, raw)
            .putString(KEY_SERVER_TIME, serverTime)
            .putLong(KEY_SYNCED, System.currentTimeMillis())
            .apply()
    }

    fun snapshot(context: Context): List<MirrorItemDto> {
        val raw = prefs(context).getString(KEY_SNAP, null) ?: return emptyList()
        return runCatching { json.decodeFromString(serializer<List<MirrorItemDto>>(), raw) }.getOrDefault(emptyList())
    }

    /** 上一次拉到的服务端时间（ISO），本机时钟不准时用它对齐。 */
    fun serverTime(context: Context): String? = prefs(context).getString(KEY_SERVER_TIME, null)

    /** 上次与服务端对齐的时间（毫秒）；0 表示从没对齐过。 */
    fun lastSyncedAt(context: Context): Long = prefs(context).getLong(KEY_SYNCED, 0L)

    /**
     * 镜像已经覆盖的提醒 ID：本机那套「按提醒 ID 排闹钟」的老逻辑据此跳过，
     * 同一个提醒不会响两遍（离线新建、服务端还没收到进不了镜像的提醒仍由老逻辑兜住）。
     */
    fun coveredReminderIds(context: Context): Set<String> =
        snapshot(context).filter { it.kind == "reminder" }.map { it.id }.toSet()

    /**
     * 服务端推送先到了：把镜像里对应的那几条标记为已响（时间窗内才标，避免把未来的节点误标）。
     * 返回标记了几个键，供日志与诊断。
     */
    fun markPushFired(context: Context, reminderIds: Set<String>, matterIds: Set<String>, nowMillis: Long): Set<String> {
        if (reminderIds.isEmpty() && matterIds.isEmpty()) return emptySet()
        val hit = snapshot(context).filter { item ->
            when (item.kind) {
                "reminder" -> item.id in reminderIds
                "deadline" -> item.id in matterIds
                else -> false
            } && inPushWindow(item, nowMillis)
        }
        hit.forEach { item ->
            val key = item.key
            if (key.isNotBlank()) markFired(context, key, nowMillis, "push")
        }
        return hit.map { it.key }.toSet()
    }

    /** 推送与镜像节点的对应窗口：已过 2 小时之内的才算（未来的节点不能提前吞掉）。 */
    private fun inPushWindow(item: MirrorItemDto, nowMillis: Long): Boolean {
        val at = com.hearth.core.data.mirror.AlarmKeys.parseMillis(item.at) ?: return false
        return at <= nowMillis && nowMillis - at <= 2L * 3600_000L
    }
}
