package com.hearth.core.data.ondevice

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 端侧管家的偏好（docs/shengji/ONDEVICE_VL_RAG_AGENT.md、FULL_SENSE_BUTLER_UPGRADE.md 第 10 章）。
 *
 * - brain：谁当大脑。device = 手机本机千问 3.5（默认，断网可用）；cloud = 云端模型（数据仍在本机，工具在本机）；
 *   home = 家里的 Hearth（界面数据也来自家里）。device / cloud 时所有页面的数据都在本机（LocalBackend）。
 * - chatPack：前台对话用哪个模型包（D-S4：默认 2B；4B 可选）。后台 perceive 固定 2B，不受此项影响。
 * - screen*：屏幕记忆（D-S1 白名单制、D-S2 原图开关默认关）。
 */
const val BRAIN_DEVICE = "device"
const val BRAIN_CLOUD = "cloud"
const val BRAIN_HOME = "home"
val BRAINS = setOf(BRAIN_DEVICE, BRAIN_CLOUD, BRAIN_HOME)

data class OnDeviceSettings(
    val brain: String = BRAIN_CLOUD,
    val chatPack: String = PACK_2B,
    val screenMemory: Boolean = false,
    val screenWhitelist: Set<String> = emptySet(),
    /** 暂停到这个时刻（毫秒）；0 表示没暂停 */
    val screenPausedUntil: Long = 0,
    val keepRawImages: Boolean = false,
    val rawRetentionDays: Int = 7,
    /** 联网且在家里时，先把信号交给家里的管家处理（家里优先）；断网自动回到本机 */
    val homeFirst: Boolean = false,
    val albumScan: Boolean = false,
    val albumDays: Int = 3,
    val mailHost: String = "",
    val mailUser: String = "",
    /** 授权码已加密保存；这里只表示是否填了 */
    val mailHasPass: Boolean = false,
    /** 全量通知（默认只收白名单类：短信、快递、银行类等）；打开后除排除名单外都收 */
    val allNotifications: Boolean = false,
    /** 本机答不好时，自动升级给云端模型（出网前打码，且需要先配好云端） */
    val autoEscalate: Boolean = false,
    /** 联网大任务时只用 Wi-Fi 下载 */
    val modelCatalogUrl: String = "",
    /** 云端大脑能否读取私密（private）资料：出网前仍打码。默认开（主人 2026-10-17 同意），可在设置里关 */
    val cloudPrivate: Boolean = true,
) {
    /** 数据与工具在本机（device / cloud）；home 时一切照旧交给家里的 Hearth */
    val localChat: Boolean get() = brain != BRAIN_HOME

    fun screenActive(now: Long = System.currentTimeMillis()): Boolean = screenMemory && now >= screenPausedUntil
}

@Singleton
class OnDevicePrefs @Inject constructor(private val store: DataStore<Preferences>) {
    val settings: Flow<OnDeviceSettings> = store.data.map { p ->
        OnDeviceSettings(
            // 没选过大脑时默认用云端（2026-10-17 主人决策：先用云端千问 3.8 Flash 交付，本机模型后续再接）
            brain = p[BRAIN]?.takeIf { it in BRAINS } ?: BRAIN_CLOUD,
            chatPack = p[CHAT_PACK]?.takeIf { id -> MODEL_PACKS.any { it.id == id } } ?: PACK_2B,
            screenMemory = p[SCREEN_ON] ?: false,
            screenWhitelist = p[SCREEN_WHITELIST] ?: emptySet(),
            screenPausedUntil = p[SCREEN_PAUSED] ?: 0L,
            keepRawImages = p[KEEP_RAW] ?: false,
            rawRetentionDays = (p[RAW_DAYS] ?: 7).coerceIn(1, 30),
            homeFirst = p[HOME_FIRST] ?: false,
            albumScan = p[ALBUM_SCAN] ?: false,
            albumDays = (p[ALBUM_DAYS] ?: 3).coerceIn(1, 30),
            mailHost = p[MAIL_HOST].orEmpty(),
            mailUser = p[MAIL_USER].orEmpty(),
            mailHasPass = p[MAIL_PASS] != null,
            allNotifications = p[ALL_NOTIF] ?: false,
            autoEscalate = p[AUTO_ESC] ?: false,
            modelCatalogUrl = p[CATALOG_URL].orEmpty(),
            cloudPrivate = p[CLOUD_PRIVATE] ?: true,
        )
    }

    suspend fun current(): OnDeviceSettings = settings.first()

    suspend fun setBrain(b: String) = store.edit { it[BRAIN] = b }
    suspend fun setLocalChat(v: Boolean) = setBrain(if (v) BRAIN_DEVICE else BRAIN_HOME)
    suspend fun setChatPack(id: String) = store.edit { it[CHAT_PACK] = id }
    suspend fun setScreenMemory(v: Boolean) = store.edit { it[SCREEN_ON] = v }
    suspend fun setWhitelist(pkgs: Set<String>) = store.edit { it[SCREEN_WHITELIST] = pkgs }
    suspend fun pauseScreen(untilMillis: Long) = store.edit { it[SCREEN_PAUSED] = untilMillis }
    suspend fun setKeepRaw(v: Boolean) = store.edit { it[KEEP_RAW] = v }
    suspend fun setRawDays(days: Int) = store.edit { it[RAW_DAYS] = days.coerceIn(1, 30) }

    suspend fun setHomeFirst(v: Boolean) = store.edit { it[HOME_FIRST] = v }
    suspend fun setAlbumScan(v: Boolean) = store.edit { it[ALBUM_SCAN] = v }
    suspend fun setAlbumDays(d: Int) = store.edit { it[ALBUM_DAYS] = d.coerceIn(1, 30) }
    suspend fun setAllNotifications(v: Boolean) = store.edit { it[ALL_NOTIF] = v }
    suspend fun setAutoEscalate(v: Boolean) = store.edit { it[AUTO_ESC] = v }
    suspend fun setCloudPrivate(v: Boolean) = store.edit { it[CLOUD_PRIVATE] = v }
    suspend fun setCatalogUrl(u: String) = store.edit { it[CATALOG_URL] = u.trim() }
    /** 邮箱只读授权码：加密后存。pass 为空表示不改。 */
    suspend fun setMail(host: String, user: String, encryptedPass: String?) = store.edit {
        it[MAIL_HOST] = host.trim(); it[MAIL_USER] = user.trim()
        if (!encryptedPass.isNullOrBlank()) it[MAIL_PASS] = encryptedPass
    }
    suspend fun clearMail() = store.edit { it.remove(MAIL_HOST); it.remove(MAIL_USER); it.remove(MAIL_PASS) }
    suspend fun mailPassEncrypted(): String? = store.data.first()[MAIL_PASS]
    /** 最近一次各后台任务的时间戳，防抖与展示用 */
    suspend fun lastRun(job: String): Long = store.data.first()[longPreferencesKey("od_last_$job")] ?: 0L
    suspend fun markRun(job: String, at: Long = System.currentTimeMillis()) = store.edit { it[longPreferencesKey("od_last_$job")] = at }
    /** 小段字符串（设备 id、已用 Keystore 加密过的密钥等）。存什么由调用方负责加密。 */
    suspend fun secret(name: String): String? = store.data.first()[stringPreferencesKey("od_s_$name")]
    suspend fun setSecret(name: String, value: String) = store.edit { it[stringPreferencesKey("od_s_$name")] = value }
    companion object {
        private val HOME_FIRST = booleanPreferencesKey("od_home_first")
        private val ALBUM_SCAN = booleanPreferencesKey("od_album_scan")
        private val ALBUM_DAYS = intPreferencesKey("od_album_days")
        private val MAIL_HOST = stringPreferencesKey("od_mail_host")
        private val MAIL_USER = stringPreferencesKey("od_mail_user")
        private val MAIL_PASS = stringPreferencesKey("od_mail_pass")
        private val ALL_NOTIF = booleanPreferencesKey("od_all_notif")
        private val AUTO_ESC = booleanPreferencesKey("od_auto_escalate")
        private val CATALOG_URL = stringPreferencesKey("od_catalog_url")
        private val CLOUD_PRIVATE = booleanPreferencesKey("od_cloud_private")
        /** SessionStore 直接读这个键（同一个 DataStore），决定连接指向本机还是家里 */
        val BRAIN = stringPreferencesKey("od_brain")
        private val CHAT_PACK = stringPreferencesKey("od_chat_pack")
        private val SCREEN_ON = booleanPreferencesKey("od_screen_on")
        private val SCREEN_WHITELIST = stringSetPreferencesKey("od_screen_whitelist")
        private val SCREEN_PAUSED = longPreferencesKey("od_screen_paused_until")
        private val KEEP_RAW = booleanPreferencesKey("od_keep_raw")
        private val RAW_DAYS = intPreferencesKey("od_raw_days")
    }
}
