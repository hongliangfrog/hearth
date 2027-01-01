package com.hearth.core.data.repository

import com.hearth.core.data.local.ReminderDao
import com.hearth.core.data.local.SignalDao
import com.hearth.core.data.local.toEntity
import com.hearth.core.data.local.toModel
import com.hearth.core.data.session.SessionStore
import com.hearth.core.model.AuditEntry
import com.hearth.core.model.ConfirmationResult
import com.hearth.core.model.Conversation
import com.hearth.core.model.EngineEvent
import com.hearth.core.model.Fact
import com.hearth.core.model.FactDomain
import com.hearth.core.model.EngineInfo
import com.hearth.core.model.HearthException
import com.hearth.core.model.Me
import com.hearth.core.model.Memory
import com.hearth.core.model.Message
import com.hearth.core.model.PendingAction
import com.hearth.core.model.ProviderStatus
import com.hearth.core.model.Reminder
import com.hearth.core.model.ReminderStatus
import com.hearth.core.model.Repeat
import com.hearth.core.model.Settings
import com.hearth.core.network.ChatStream
import com.hearth.core.network.ConfirmBody
import com.hearth.core.network.CreateConversationBody
import com.hearth.core.network.CreateReminderBody
import com.hearth.core.network.PatchFactBody
import com.hearth.core.network.HearthApi
import com.hearth.core.network.SettingsPatch
import com.hearth.core.network.UpdateReminderBody
import com.hearth.core.network.apiCall
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import javax.inject.Inject
import javax.inject.Singleton

/*
 * 仓库层：界面只依赖这里，不直接接触 Retrofit。
 * 所有方法返回 Result，失败时为 HearthException（文案可直接展示）。
 */

@Singleton
class AuthRepository @Inject constructor(
    private val api: HearthApi,
    private val session: SessionStore,
    private val reminderDao: ReminderDao,
    private val signalDao: SignalDao,
    private val json: Json,
) {
    /**
     * 配对：规范化地址 → 用令牌调用 /me 校验 → 保存会话。
     * 校验时通过请求头显式携带令牌，保存之前不改变当前连接。
     */
    suspend fun pair(rawUrl: String, rawToken: String): Result<Me> {
        val input = rawToken.trim()
        val url = normalizeUrl(rawUrl)
            ?: return Result.failure(HearthException("invalid_url", "服务器地址格式不对，例如 https://hearth.xxx.ts.net"))
        // 主人亲手填的家里地址：放行出网守卫。否则端侧 / 云端大脑模式（EgressGuard.strict）下配对请求被拦，
        // 永远报「连不上家里的 Hearth」——拓扑 C 下这是唯一的主模式，等于没法接家庭枢纽（系统收敛 J1 走查发现）
        com.hearth.core.network.EgressGuard.allow(com.hearth.core.network.EgressGuard.hostOf(url))
        // 家人配对：输入的是管理员生成的邀请码，先兑换成设备令牌
        val token = if (input.startsWith("hth_")) {
            input
        } else {
            if (input.length < 6) {
                return Result.failure(HearthException("invalid_token", "请输入邀请码，或以 hth_ 开头的设备令牌"))
            }
            redeemInvite(url, input).getOrElse { return Result.failure(it) }
        }
        // 先临时切到新地址校验，失败则还原为原来的连接
        val holder = session.connection()
        val previous = holder.get()
        holder.set(url, token)
        return apiCall(json) { api.me("Bearer $token") }
            .onSuccess { me -> session.signIn(url, token, me) }
            .onFailure {
                if (previous == null) holder.clear() else holder.set(previous.baseUrl.toString(), previous.token)
            }
    }

    /** 兑换邀请码（不需要令牌）。兑换期间临时指向目标地址，结束后由 pair 统一设置或还原。 */
    private suspend fun redeemInvite(url: String, code: String): Result<String> {
        val holder = session.connection()
        val previous = holder.get()
        holder.set(url, "")
        return apiCall(json) {
            api.redeemInvite(com.hearth.core.network.RedeemBody(code = code, deviceName = android.os.Build.MODEL ?: "手机")).token
        }.onFailure {
            if (previous == null) holder.clear() else holder.set(previous.baseUrl.toString(), previous.token)
        }
    }

    suspend fun refreshMe(): Result<Me> = apiCall(json) { api.me() }.onSuccess { session.updateMe(it) }

    suspend fun signOut() {
        reminderDao.clear()
        // 未上传的信号属于当前家庭，退出时一并清除
        signalDao.clear()
        session.signOut()
    }

    companion object {
        fun normalizeUrl(raw: String): String? {
            // 先判协议再去尾部斜杠：否则 "http://" 被削成 "http:"，误拼成 "https://http"
            var s = raw.trim()
            if (s.isEmpty()) return null
            if (!s.startsWith("http://") && !s.startsWith("https://")) s = "https://$s"
            val url = s.toHttpUrlOrNull() ?: return null
            return url.toString().trimEnd('/')
        }
    }
}

@Singleton
class ChatRepository @Inject constructor(
    private val api: HearthApi,
    private val stream: ChatStream,
    private val json: Json,
) {
    suspend fun conversations(): Result<List<Conversation>> = apiCall(json) { api.conversations().conversations }

    suspend fun create(engine: String? = null): Result<Conversation> =
        apiCall(json) { api.createConversation(CreateConversationBody(engine)) }

    suspend fun messages(conversationId: String): Result<List<Message>> =
        apiCall(json) { api.messages(conversationId).messages }

    /** 流式发送。取消收集即中断本轮对话。 */
    fun send(conversationId: String, content: String, images: List<Pair<String, String>> = emptyList()): Flow<EngineEvent> =
        stream.send(conversationId, content, images)

    /** 删除会话（聊天列表左滑）。 */
    suspend fun delete(conversationId: String): Result<Unit> = apiCall(json) { api.deleteConversation(conversationId) }

    /** 在自己的对话里搜索（docs/BENCHMARK.md T7）。 */
    suspend fun search(query: String): Result<List<com.hearth.core.model.ConversationHit>> =
        apiCall(json) { api.searchConversations(query).results }

    /** 新建一个“手机直连云端”的会话（引擎 device）。 */
    suspend fun createDevice(): Result<Conversation> = apiCall(json) { api.createDeviceConversation() }
}

@Singleton
class InboxRepository @Inject constructor(
    private val api: HearthApi,
    private val json: Json,
) {
    suspend fun pending(): Result<List<PendingAction>> = apiCall(json) { api.inbox().confirmations }

    suspend fun decide(id: String, approve: Boolean): Result<ConfirmationResult> =
        apiCall(json) { api.confirm(id, ConfirmBody(approve)) }
}

@Singleton
class ReminderRepository @Inject constructor(
    private val api: HearthApi,
    private val dao: ReminderDao,
    private val json: Json,
    private val offlineOps: com.hearth.core.data.sync.OfflineOps,
) {
    /** 本机缓存的提醒（离线也能看）。 */
    val cached: Flow<List<Reminder>> = dao.observeAll().map { list -> list.map { it.toModel() } }

    /** 从服务端拉取全部提醒并刷新缓存。 */
    suspend fun sync(): Result<List<Reminder>> = apiCall(json) { api.reminders("all").reminders }
        .onSuccess { list -> dao.replaceAll(list.map { it.toEntity() }) }

    suspend fun upcoming(): Result<List<Reminder>> = apiCall(json) { api.reminders("upcoming").reminders }

    suspend fun create(title: String, localDue: String, repeat: Repeat, note: String?): Result<Reminder> =
        apiCall(json) {
            api.createReminder(
                CreateReminderBody(
                    title = title,
                    due = localDue,
                    repeat = repeat.name.lowercase(),
                    note = note?.takeIf { it.isNotBlank() },
                ),
            )
        }
            .onSuccess { dao.upsert(listOf(it.toEntity())) }
            .onFailure { e ->
                // 家里连不上：先把这条提醒记进离线队列（docs/shengji/UPGRADE_REQUIREMENTS.md D-3b），
                // 联网后由 SyncWorker 回放；服务端会建提醒并写入管家日志。
                if (e is HearthException && e.isNetwork) {
                    offlineOps.enqueue(
                        kind = "reminder",
                        payload = kotlinx.serialization.json.buildJsonObject {
                            put("title", kotlinx.serialization.json.JsonPrimitive(title))
                            put("due", kotlinx.serialization.json.JsonPrimitive(localDue))
                            put("repeat", kotlinx.serialization.json.JsonPrimitive(repeat.name.lowercase()))
                            note?.takeIf { it.isNotBlank() }?.let {
                                put("note", kotlinx.serialization.json.JsonPrimitive(it))
                            }
                        },
                        clientOpId = java.util.UUID.randomUUID().toString(),
                        occurredAt = java.time.Instant.now().toString(),
                    )
                }
            }

    suspend fun setStatus(id: String, status: ReminderStatus): Result<Reminder> =
        apiCall(json) { api.updateReminder(id, UpdateReminderBody(status = status.name.lowercase())) }
            .onSuccess { dao.upsert(listOf(it.toEntity())) }

    /** 稍后提醒：服务端把到期时间推迟 minutes 分钟。 */
    suspend fun snooze(id: String, minutes: Int): Result<Reminder> =
        apiCall(json) { api.updateReminder(id, UpdateReminderBody(snoozeMinutes = minutes)) }
            .onSuccess { dao.upsert(listOf(it.toEntity())) }

    suspend fun activeCached(): List<Reminder> = dao.active().map { it.toModel() }
}

@Singleton
class MemoryRepository @Inject constructor(
    private val api: HearthApi,
    private val json: Json,
) {
    suspend fun search(query: String): Result<List<Memory>> = apiCall(json) { api.memories(query).memories }

    suspend fun delete(id: String): Result<Unit> = apiCall(json) { api.deleteMemory(id) }

    suspend fun create(content: String, tags: List<String>, shared: Boolean): Result<Memory> =
        apiCall(json) { api.createMemory(com.hearth.core.network.MemoryBody(content.trim(), tags, shared)) }

    suspend fun update(id: String, content: String, tags: List<String>, shared: Boolean): Result<Memory> =
        apiCall(json) { api.updateMemory(id, com.hearth.core.network.MemoryBody(content.trim(), tags, shared)) }
}

/** 事实账本（E3-15）：无本地缓存——账本必须实时，离线时页面直接显示错误态。 */
@Singleton
class FactRepository @Inject constructor(
    private val api: HearthApi,
    private val json: Json,
) {
    suspend fun completeness(): Result<List<FactDomain>> = apiCall(json) { api.factCompleteness().domains }

    suspend fun list(kind: String? = null, q: String? = null): Result<List<Fact>> =
        apiCall(json) { api.facts(kind = kind, q = q?.takeIf { it.isNotBlank() }?.take(40)).items }

    suspend fun detail(kind: String, id: String): Result<Fact> = apiCall(json) { api.fact(kind, id) }

    /** 主人纠正：改标题 / 到期 / 标"核对无误"（置信度到 1）/ 归档。body 由调用方组装。 */
    suspend fun correct(kind: String, id: String, body: PatchFactBody): Result<Fact> =
        apiCall(json) { api.patchFact(kind, id, body) }
}

@Singleton
class SystemRepository @Inject constructor(
    private val api: HearthApi,
    private val json: Json,
) {
    suspend fun engines(): Result<List<EngineInfo>> = apiCall(json) { api.engines().engines }

    suspend fun models(): Result<List<ProviderStatus>> = apiCall(json) { api.models().providers }

    suspend fun settings(): Result<Settings> = apiCall(json) { api.settings() }

    suspend fun setDefaultEngine(id: String): Result<Settings> = apiCall(json) { api.updateSettings(SettingsPatch(defaultEngine = id)) }

    suspend fun setLocalOnly(value: Boolean): Result<Settings> = apiCall(json) { api.updateSettings(SettingsPatch(localOnly = value)) }

    /** 管家人设：名字、风格、头像（仅管理员）。 */
    suspend fun setPersona(value: com.hearth.core.model.Persona): Result<Settings> =
        apiCall(json) { api.updateSettings(SettingsPatch(persona = value)) }

    /** 手机端云端智能体的家庭工具范围（仅管理员）：off / chat / read / all。 */
    suspend fun setDeviceAgentScope(scope: String): Result<Settings> =
        apiCall(json) { api.updateSettings(SettingsPatch(deviceAgentScope = scope)) }

    /** 出网记录：发往云端信任区的模型请求。 */
    suspend fun egress(): Result<List<AuditEntry>> = apiCall(json) { api.audit(zone = "cloud", action = "llm.", limit = 200).entries }

    // ---------------- docs/ENTERPRISE_ROUNDS.md ----------------

    /** 管家偏好：免打扰、每日上限、主动程度（R1.1，仅管理员）。 */
    suspend fun setButlerPrefs(value: com.hearth.core.model.ButlerPrefs): Result<Settings> =
        apiCall(json) { api.updateSettings(SettingsPatch(butlerPrefs = value)) }

    /** 暂停管家（R1.2）：minutes 为分钟数；"today" / "forever"；null 表示恢复。 */
    suspend fun pauseButler(minutes: Int?, mode: String? = null): Result<Settings> {
        val value: kotlinx.serialization.json.JsonElement = when {
            mode != null -> kotlinx.serialization.json.JsonPrimitive(mode)
            minutes != null -> kotlinx.serialization.json.JsonPrimitive(minutes)
            else -> kotlinx.serialization.json.JsonNull
        }
        return apiCall(json) { api.updateSettings(SettingsPatch(pause = value)) }
    }

    suspend fun usage(): Result<com.hearth.core.model.Usage> = apiCall(json) { api.usage() }

    suspend fun devices(): Result<List<com.hearth.core.model.PairedDevice>> = apiCall(json) { api.devices().devices }

    suspend fun removeDevice(id: String): Result<Unit> = apiCall(json) { api.removeDevice(id) }

    /** 导出我的数据（R3.1）：返回 JSON 原文，由界面通过 SAF 写入用户选择的文件。 */
    suspend fun exportData(): Result<ByteArray> = apiCall(json) { api.export().use { it.bytes() } }

    /** 清除管家的学习（R3.2）。 */
    suspend fun resetSteward(): Result<com.hearth.core.model.StewardResetResult> = apiCall(json) { api.resetSteward() }
}
