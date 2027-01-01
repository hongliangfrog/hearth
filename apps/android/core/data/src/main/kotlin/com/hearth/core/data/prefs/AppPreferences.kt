package com.hearth.core.data.prefs

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

enum class ThemePreference { System, Light, Dark }

/** 仅在本机生效的偏好设置（与服务端的运行时设置区分）。 */
data class LocalPreferences(
    val theme: ThemePreference = ThemePreference.System,
    val dynamicColor: Boolean = false,
    val appLock: Boolean = false,
    val hidePreviews: Boolean = false,
    val localReminders: Boolean = true,
    val confirmationAlerts: Boolean = true,
    /** 管家值班（docs/LEAP.md L3.3）：前台服务保持实时通道，通知栏常驻一条；默认关，由主人开启 */
    val onDuty: Boolean = false,
    /** 访客模式（docs/ANDROID.md「打开即用」）：未配对也能用，对话直接走内置千问。默认开启：入口即手机端云端使用 */
    val guestMode: Boolean = true,
)

@Singleton
class AppPreferences @Inject constructor(private val store: DataStore<Preferences>) {
    val preferences: Flow<LocalPreferences> = store.data.map { p ->
        LocalPreferences(
            theme = p[THEME]?.let { runCatching { ThemePreference.valueOf(it) }.getOrNull() } ?: ThemePreference.System,
            dynamicColor = p[DYNAMIC] ?: false,
            appLock = p[APP_LOCK] ?: false,
            hidePreviews = p[HIDE_PREVIEWS] ?: false,
            localReminders = p[LOCAL_REMINDERS] ?: true,
            confirmationAlerts = p[CONFIRMATION_ALERTS] ?: true,
            onDuty = p[ON_DUTY] ?: false,
            guestMode = p[GUEST_MODE] ?: true,
        )
    }

    suspend fun setTheme(value: ThemePreference) = store.edit { it[THEME] = value.name }
    suspend fun setDynamicColor(value: Boolean) = store.edit { it[DYNAMIC] = value }
    suspend fun setAppLock(value: Boolean) = store.edit { it[APP_LOCK] = value }
    suspend fun setHidePreviews(value: Boolean) = store.edit { it[HIDE_PREVIEWS] = value }
    suspend fun setLocalReminders(value: Boolean) = store.edit { it[LOCAL_REMINDERS] = value }
    suspend fun setConfirmationAlerts(value: Boolean) = store.edit { it[CONFIRMATION_ALERTS] = value }
    suspend fun setOnDuty(value: Boolean) = store.edit { it[ON_DUTY] = value }
    suspend fun setGuestMode(value: Boolean) = store.edit { it[GUEST_MODE] = value }

    /** 上次通知过的待确认 ID（用于判断是否有新的待确认），逗号分隔。 */
    val notifiedPendingIds: Flow<Set<String>> =
        store.data.map { p -> p[NOTIFIED_PENDING]?.split(',')?.filter { it.isNotBlank() }?.toSet() ?: emptySet() }

    suspend fun setNotifiedPendingIds(ids: Set<String>) = store.edit { it[NOTIFIED_PENDING] = ids.joinToString(",") }

    /** 通知收件箱的游标：上次拿到的最后一条通知的时间。 */
    suspend fun outboxCursor(): String? = store.data.first()[OUTBOX_CURSOR]

    suspend fun setOutboxCursor(value: String) = store.edit { it[OUTBOX_CURSOR] = value }

    /** “新消息”已读游标：和通知游标分开，点开“新消息”只影响小红点，不影响通知拉取。 */
    suspend fun seenOutboxCursor(): String? = store.data.first()[SEEN_OUTBOX_CURSOR]

    suspend fun setSeenOutboxCursor(value: String) = store.edit { it[SEEN_OUTBOX_CURSOR] = value }

    /** 第一次和管家见面的日期（YYYY-MM-DD），助手主页的“起陪伴”用；第一次读取时记下今天。 */
    suspend fun companionSince(today: String): String {
        val existing = store.data.first()[COMPANION_SINCE]
        if (existing != null) return existing
        store.edit { it[COMPANION_SINCE] = today }
        return today
    }

    /** 首次进入新界面的引导是否已看过。 */
    suspend fun seenIntro(): Boolean = store.data.first()[SEEN_INTRO] ?: false

    suspend fun setSeenIntro(value: Boolean) = store.edit { it[SEEN_INTRO] = value }

    /**
     * Today 页开着哪几段简报（morning / noon / evening）。
     * 没记录 = 三段全开（需求 11.6：默认都给你，主人主动才关）。
     */
    val briefPeriodsEnabled: Flow<Set<String>> =
        store.data.map { p -> p[BRIEF_PERIODS]?.split(',')?.filter { it.isNotBlank() }?.toSet() ?: setOf("morning", "noon", "evening") }

    suspend fun setBriefPeriodEnabled(key: String, on: Boolean) = store.edit { current ->
        val base = current[BRIEF_PERIODS]?.split(',')?.filter { it.isNotBlank() }?.toSet() ?: setOf("morning", "noon", "evening")
        val next = if (on) base + key else base - key
        current[BRIEF_PERIODS] = next.joinToString(",")
    }

    /** 心跳（docs/TAKEOVER.md 第 0 阶段）：上次联系上家里的时间（毫秒），0 表示未记录。 */
    suspend fun lastContactMs(): Long = store.data.first()[LAST_CONTACT] ?: 0L

    suspend fun setLastContactMs(value: Long) = store.edit { it[LAST_CONTACT] = value }

    /** 是否已提醒过失联（恢复前不重复提醒）。 */
    suspend fun lostAlerted(): Boolean = store.data.first()[LOST_ALERTED] ?: false

    suspend fun setLostAlerted(value: Boolean) = store.edit { it[LOST_ALERTED] = value }

    /** 使用手机上 DeepSeek Harness 的会话（其余 device 会话使用 App 内置的云端直连循环）。 */
    suspend fun markHarnessConversation(id: String) = store.edit {
        it[HARNESS_CONVERSATIONS] = (it[HARNESS_CONVERSATIONS] ?: emptySet()) + id
    }

    suspend fun isHarnessConversation(id: String): Boolean = id in (store.data.first()[HARNESS_CONVERSATIONS] ?: emptySet())

    private companion object {
        val THEME = stringPreferencesKey("theme")
        val DYNAMIC = booleanPreferencesKey("dynamic_color")
        val APP_LOCK = booleanPreferencesKey("app_lock")
        val HIDE_PREVIEWS = booleanPreferencesKey("hide_previews")
        val LOCAL_REMINDERS = booleanPreferencesKey("local_reminders")
        val CONFIRMATION_ALERTS = booleanPreferencesKey("confirmation_alerts")
        val NOTIFIED_PENDING = stringPreferencesKey("notified_pending_ids")
        val HARNESS_CONVERSATIONS = stringSetPreferencesKey("harness_conversations")
        val OUTBOX_CURSOR = stringPreferencesKey("outbox_cursor")
        val SEEN_OUTBOX_CURSOR = stringPreferencesKey("seen_outbox_cursor")
        val SEEN_INTRO = booleanPreferencesKey("seen_intro")
        val BRIEF_PERIODS = stringPreferencesKey("brief_periods")
        val COMPANION_SINCE = stringPreferencesKey("companion_since")
        val ON_DUTY = booleanPreferencesKey("on_duty")
        val GUEST_MODE = booleanPreferencesKey("guest_mode")
        val LAST_CONTACT = androidx.datastore.preferences.core.longPreferencesKey("last_contact_ms")
        val LOST_ALERTED = booleanPreferencesKey("lost_alerted")
    }
}
