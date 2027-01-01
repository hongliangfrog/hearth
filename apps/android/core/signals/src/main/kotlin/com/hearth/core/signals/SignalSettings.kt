package com.hearth.core.signals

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

/** 采集开关：每个来源都可以单独关闭（即使系统权限已授予）。 */
data class SignalPrefs(
    val sms: Boolean = true,
    val notifications: Boolean = true,
    val presence: Boolean = true,
    /** 家里 Wi-Fi 名称（SSID），为空时到家离家不可用 */
    val homeWifi: String? = null,
    /** 白名单之外、用户额外允许采集通知的 App 包名 */
    val extraApps: Set<String> = emptySet(),
    /** 上次上报的在家状态，避免重复上报 */
    val lastAtHome: Boolean? = null,
)

@Singleton
class SignalSettings @Inject constructor(private val store: DataStore<Preferences>) {
    val prefs: Flow<SignalPrefs> = store.data.map { p ->
        SignalPrefs(
            sms = p[SMS] ?: true,
            notifications = p[NOTIF] ?: true,
            presence = p[PRESENCE] ?: true,
            homeWifi = p[HOME_WIFI],
            extraApps = p[EXTRA_APPS] ?: emptySet(),
            lastAtHome = p[LAST_AT_HOME]?.toBooleanStrictOrNull(),
        )
    }

    suspend fun current(): SignalPrefs = prefs.first()

    suspend fun setSms(v: Boolean) = store.edit { it[SMS] = v }
    suspend fun setNotifications(v: Boolean) = store.edit { it[NOTIF] = v }
    suspend fun setPresence(v: Boolean) = store.edit { it[PRESENCE] = v }
    suspend fun setHomeWifi(ssid: String?) = store.edit { if (ssid.isNullOrBlank()) it.remove(HOME_WIFI) else it[HOME_WIFI] = ssid }
    suspend fun setExtraApps(apps: Set<String>) = store.edit { it[EXTRA_APPS] = apps }
    suspend fun setLastAtHome(v: Boolean) = store.edit { it[LAST_AT_HOME] = v.toString() }

    private companion object {
        val SMS = booleanPreferencesKey("signal_sms")
        val NOTIF = booleanPreferencesKey("signal_notifications")
        val PRESENCE = booleanPreferencesKey("signal_presence")
        val HOME_WIFI = stringPreferencesKey("signal_home_wifi")
        val EXTRA_APPS = stringSetPreferencesKey("signal_extra_apps")
        val LAST_AT_HOME = stringPreferencesKey("signal_last_at_home")
    }
}
