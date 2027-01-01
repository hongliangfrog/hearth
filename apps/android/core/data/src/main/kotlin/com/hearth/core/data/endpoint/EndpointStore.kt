package com.hearth.core.data.endpoint

/*
 * 端点存储（docs/R05_PLAN.md W11.1，任务 17.1）。
 *
 * 只做持久化：端点表、主人选的「在哪里办」、是否同意家庭数据交给云端、首次迁移标记。
 * 令牌不进 JSON —— 单独一条密文，用现成的 TokenCipher（AndroidKeyStore AES-256-GCM）加密，
 * JSON 里只留 tokenAlias（= 端点 id），这样即使 JSON 被读走也拿不到令牌。
 *
 * 升级迁移：老版本只有一个配对地址（SessionStore 的 base_url + token）。首次启动把它迁成
 * id="home" 端点，迁完置 endpointsMigrated=true，之后不再重复迁。
 */

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.hearth.core.data.security.TokenCipher
import com.hearth.core.data.session.SessionStore
import com.hearth.core.network.ConnectionHolder
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/** 落盘的端点行：没有令牌明文，只有「有没有令牌」这个事实。 */
@Serializable
data class EndpointRecord(
    val id: String,
    /** "home" / "local" */
    val kind: String,
    val baseUrl: String,
    val label: String,
    val hasToken: Boolean = false,
)

/** 一份完整的端点配置快照，供 EndpointSwitch 与设置页读。 */
data class EndpointConfig(
    val home: Endpoint? = null,
    val local: Endpoint? = null,
    val pref: RunLocation = RunLocation.Auto,
    val cloudForHouseholdData: Boolean = false,
    /** 主人同意「家庭数据交给云端模型」的时间（ISO），没同意为 null */
    val cloudConsentAt: String? = null,
) {
    fun of(kind: EndpointKind): Endpoint? = if (kind == EndpointKind.Home) home else local
}

@Singleton
class EndpointStore @Inject constructor(
    private val store: DataStore<Preferences>,
    private val cipher: TokenCipher,
    private val sessions: SessionStore,
    private val holder: ConnectionHolder,
    private val json: Json,
) {
    /** 本机端点默认地址：Termux 里的 Phone_Core 只监听回环（需求 15.2）。 */
    private val localBaseUrl = "http://127.0.0.1:8700"

    suspend fun config(): EndpointConfig {
        migrateIfNeeded()
        val p = store.data.first()
        val records = decode(p[ENDPOINTS])
        return EndpointConfig(
            home = records.firstOrNull { it.kind == KIND_HOME }?.let {
                Endpoint(it.id, EndpointKind.Home, it.baseUrl, it.id, sendsToCloud = p[HOME_CLOUD] == true, label = it.label)
            },
            local = records.firstOrNull { it.kind == KIND_LOCAL }?.let {
                Endpoint(it.id, EndpointKind.Local, it.baseUrl, it.id, sendsToCloud = true, label = it.label)
            } ?: Endpoint("local", EndpointKind.Local, localBaseUrl, "local", sendsToCloud = true),
            pref = p[RUN_LOC]?.let { s -> RunLocation.entries.firstOrNull { s == it.name } } ?: RunLocation.Auto,
            cloudForHouseholdData = p[CLOUD_OK] == true,
            cloudConsentAt = p[CLOUD_OK_AT],
        )
    }

    /** 取某端点的令牌；没有就 null（调用方据此判断「还没配对」）。 */
    suspend fun token(id: String): String? = store.data.first()[tokenKey(id)]?.let(cipher::decrypt)

    /** 写入/更新一个端点。token 为 null 表示保留原有令牌。 */
    suspend fun save(endpoint: Endpoint, token: String? = null) {
        store.edit { p ->
            val records = decode(p[ENDPOINTS]).toMutableList()
            val index = records.indexOfFirst { it.id == endpoint.id }
            val existing = records.firstOrNull { it.id == endpoint.id }
            val record = EndpointRecord(
                id = endpoint.id,
                kind = if (endpoint.kind == EndpointKind.Home) KIND_HOME else KIND_LOCAL,
                baseUrl = endpoint.baseUrl.trimEnd('/'),
                label = endpoint.label,
                hasToken = token != null || existing?.hasToken == true,
            )
            if (index >= 0) records[index] = record else records.add(record)
            p[ENDPOINTS] = json.encodeToString(RECORDS, records)
            if (token != null) p[tokenKey(endpoint.id)] = cipher.encrypt(token)
        }
    }

    suspend fun remove(id: String) {
        store.edit { p ->
            p[ENDPOINTS] = json.encodeToString(RECORDS, decode(p[ENDPOINTS]).filterNot { it.id == id })
            p.remove(tokenKey(id))
        }
    }

    /** 主人改「在哪里办」。 */
    suspend fun setRunLocation(pref: RunLocation) {
        store.edit { it[RUN_LOC] = pref.name }
    }

    /**
     * 主人对「云端处理家庭数据」表态。同意时记下时间（可追溯），拒绝时清掉时间。
     * 这个开关只影响家庭数据的去向，不影响纯闲聊（EndpointRouter 里按 needsHouseholdData 判）。
     */
    suspend fun setCloudConsent(agree: Boolean) {
        store.edit {
            it[CLOUD_OK] = agree
            if (agree) it[CLOUD_OK_AT] = Instant.now().toString() else it.remove(CLOUD_OK_AT)
        }
    }

    /**
     * 家里这台服务器用的是云端模型还是本机模型 —— 由诊断接口的 models[].zone 推出来，
     * EndpointSwitch 探到后写在这里，供隐私约束判断（需求 17.4）。
     */
    suspend fun setHomeSendsToCloud(value: Boolean) {
        store.edit { it[HOME_CLOUD] = value }
    }

    private fun decode(raw: String?): List<EndpointRecord> =
        raw?.let { runCatching { json.decodeFromString(RECORDS, it) }.getOrNull() } ?: emptyList()

    private fun tokenKey(id: String) = stringPreferencesKey("ep_token_$id")

    /** 首次启动：把已配对的地址与令牌迁成 home 端点。只迁一次。 */
    private suspend fun migrateIfNeeded() {
        val p = store.data.first()
        if (p[MIGRATED] == true) return
        val session = sessions.current()
        // ConnectionHolder 里有当前会话的真实令牌（SessionStore 启动时写进去的），
        // 迁完就与 SessionStore 无关了：EndpointSwitch 自己维护 holder。
        val token = holder.get()?.token
        if (session != null && token != null) save(homeEndpoint(session.baseUrl), token)
        store.edit { it[MIGRATED] = true }
    }

    private fun homeEndpoint(baseUrl: String) =
        Endpoint("home", EndpointKind.Home, baseUrl.trimEnd('/'), "home", sendsToCloud = false)

    private companion object {
        val ENDPOINTS = stringPreferencesKey("endpoints_v1")
        val RUN_LOC = stringPreferencesKey("run_location")
        val CLOUD_OK = booleanPreferencesKey("cloud_for_household")
        val CLOUD_OK_AT = stringPreferencesKey("cloud_consent_at")
        val HOME_CLOUD = booleanPreferencesKey("home_sends_to_cloud")
        val MIGRATED = booleanPreferencesKey("endpoints_migrated")
        const val KIND_HOME = "home"
        const val KIND_LOCAL = "local"
        val RECORDS = ListSerializer(EndpointRecord.serializer())
    }
}
