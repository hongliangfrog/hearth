package com.hearth.core.data.session

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.hearth.core.data.security.TokenCipher
import com.hearth.core.model.Household
import com.hearth.core.model.Me
import com.hearth.core.model.Member
import com.hearth.core.network.ConnectionHolder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/** 已配对的会话：服务器、成员与家庭信息（令牌不在这里暴露）。 */
data class Session(
    val baseUrl: String,
    val member: Member,
    val household: Household,
)

sealed interface SessionState {
    data object Loading : SessionState
    data object SignedOut : SessionState
    data class SignedIn(val session: Session) : SessionState
}

/**
 * 会话存储：服务器地址与成员信息存明文，令牌经 Keystore 加密后存储。
 * 启动时恢复到 ConnectionHolder，网络层即可直接使用。
 */
@Singleton
class SessionStore @Inject constructor(
    private val store: DataStore<Preferences>,
    private val cipher: TokenCipher,
    private val holder: ConnectionHolder,
    private val json: Json,
) {
    val state: Flow<SessionState> = store.data.map { p ->
        // 端侧模式（大脑 = 本机 / 云端）：连接指向 hearth.local，所有页面由 LocalBackend 在本机回答。
        // 家里的配对信息原样保留，切回「家里」时立即恢复，不用重新配对。
        if ((p[com.hearth.core.data.ondevice.OnDevicePrefs.BRAIN] ?: com.hearth.core.data.ondevice.BRAIN_DEVICE) != com.hearth.core.data.ondevice.BRAIN_HOME) {
            holder.set(com.hearth.core.network.LOCAL_BACKEND_BASE_URL, "local")
            val name = p[ME]?.let { runCatching { json.decodeFromString(Me.serializer(), it) }.getOrNull() }?.member?.name ?: "我"
            return@map SessionState.SignedIn(localSession(name))
        }
        val url = p[BASE_URL]
        val token = p[TOKEN]?.let(cipher::decrypt)
        val me = p[ME]?.let { runCatching { json.decodeFromString(Me.serializer(), it) }.getOrNull() }
        if (url == null || token == null || me == null) {
            holder.clear()
            SessionState.SignedOut
        } else {
            holder.set(url, token)
            SessionState.SignedIn(Session(url, me.member, me.household))
        }
    }

    suspend fun current(): Session? = (state.first() as? SessionState.SignedIn)?.session

    /** 当前连接（供配对校验时临时切换）。 */
    fun connection(): ConnectionHolder = holder

    suspend fun signIn(baseUrl: String, token: String, me: Me) {
        // 大脑在手机（本机 / 云端）时，配对只是记下家里的地址给家庭枢纽用：页面和工具仍然由本机后端回答。
        // 以前这里无条件把连接切到家里，结果配对后提醒、记账都写到了家里，本机工具（reminder_list 等）看不到（J1 走查发现）
        val brainHome = (store.data.first()[com.hearth.core.data.ondevice.OnDevicePrefs.BRAIN] ?: com.hearth.core.data.ondevice.BRAIN_DEVICE) == com.hearth.core.data.ondevice.BRAIN_HOME
        if (brainHome) holder.set(baseUrl, token) else holder.set(com.hearth.core.network.LOCAL_BACKEND_BASE_URL, "local")
        store.edit {
            it[BASE_URL] = baseUrl
            it[TOKEN] = cipher.encrypt(token)
            it[ME] = json.encodeToString(Me.serializer(), me)
        }
    }

    /** 有没有配对过家里的 Hearth（与当前是否端侧模式无关）。 */
    /** 家里的地址和令牌（端侧模式下也能取，用于"家里优先"同步和升级给家里的大脑）；没配对返回 null。 */
    suspend fun homeConnection(): Pair<String, String>? = store.data.first().let { p ->
        val url = p[BASE_URL] ?: return@let null
        val token = p[TOKEN]?.let(cipher::decrypt) ?: return@let null
        url to token
    }
    suspend fun homePaired(): Boolean = store.data.first().let { it[BASE_URL] != null && it[TOKEN] != null }

    suspend fun updateMe(me: Me) {
        if (me.household.id == LOCAL_HOUSEHOLD_ID) return // 本机后端的「我」不覆盖家里的成员信息
        store.edit { it[ME] = json.encodeToString(Me.serializer(), me) }
    }

    suspend fun signOut() {
        holder.clear()
        store.edit {
            it.remove(BASE_URL)
            it.remove(TOKEN)
            it.remove(ME)
        }
        cipher.deleteKey()
    }

    companion object {
        const val LOCAL_HOUSEHOLD_ID = "local"
        fun localSession(name: String) = Session(
            com.hearth.core.network.LOCAL_BACKEND_BASE_URL,
            Member(id = "local-me", householdId = LOCAL_HOUSEHOLD_ID, name = name, role = com.hearth.core.model.MemberRole.Admin),
            Household(id = LOCAL_HOUSEHOLD_ID, name = "端侧管家", timezone = java.util.TimeZone.getDefault().id),
        )
        private val BASE_URL = stringPreferencesKey("base_url")
        private val TOKEN = stringPreferencesKey("token_enc")
        private val ME = stringPreferencesKey("me")
    }
}
