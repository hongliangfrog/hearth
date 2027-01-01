package com.hearth.core.data.local

import android.util.Base64
import com.hearth.core.data.brain.LocalRecords
import com.hearth.core.data.knowledge.LocalKnowledge
import com.hearth.core.data.ondevice.OnDevicePrefs
import com.hearth.core.data.security.TokenCipher
import com.hearth.core.data.session.SessionStore
import com.hearth.core.network.EgressGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * 家庭枢纽（拓扑 C，契约 X3）：手机是主本，家里的 Hearth 存一份副本、一份加密备份、一份大模型调用摘要。
 *
 * - 只在已配对、连得上、对方声明支持（/api/v1/me 的 contracts）时才做；任何一步失败都不影响手机使用，下个周期再来（D1）。
 * - 副本：记录（含提醒）和资料片段按 updatedAt 游标增量推，服务器 2xx 后才前移游标；每次附上现存 id 全集，删除也能同步。
 *   日记包导入的片段（source = journal）不进副本：它们本来就来自家里的电脑。
 * - 审计：AuditTrail 里攒下的调用摘要（没有正文）推上去，成功后删掉。
 * - 备份（D2）：每天一份，AES-256-GCM 加密后上传，家里只见密文；密钥随机生成，用 Keystore 包着存在本机，并托管一份到家里
 *   （只有管理员令牌能存取）。换机：重新配对后，本机还是空的、家里有备份，就自动取回并恢复（只加不改，重复恢复不出重复）。
 * 不加任何按钮和弹窗（铁律 A）：结果写在后台任务日志和已有的状态文字里。
 */
@Singleton
class HomeHub @Inject constructor(
    private val session: SessionStore,
    private val prefs: OnDevicePrefs,
    private val records: LocalRecords,
    private val knowledge: LocalKnowledge,
    private val audit: AuditTrail,
    private val backend: Provider<LocalBackend>,
    private val cipher: TokenCipher,
    private val json: Json,
) {
    private val client by lazy { OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).build() }
    private val jsonType = "application/json".toMediaType()

    data class Report(val replica: Int = 0, val audits: Int = 0, val backup: String = "", val restored: String = "", val skipped: String = "") {
        override fun toString() = if (skipped.isNotEmpty()) "家庭枢纽：$skipped" else
            "家庭枢纽：副本 $replica 条，审计摘要 $audits 条" + (if (backup.isNotEmpty()) "，$backup" else "") + (if (restored.isNotEmpty()) "，$restored" else "")
    }

    suspend fun sync(now: Long = System.currentTimeMillis()): Report = withContext(Dispatchers.IO) {
        val (url, token) = session.homeConnection() ?: return@withContext Report(skipped = "未配对")
        EgressGuard.allow(EgressGuard.hostOf(url))
        val me = get(url, token, "/api/v1/me") ?: return@withContext Report(skipped = "家里连不上，下次再同步")
        val contracts = (me["contracts"] as? JsonObject).orEmpty()
        if (contracts["replica"] == null) return@withContext Report(skipped = "家里的 Hearth 版本较旧，不支持副本")
        val device = deviceId()
        var restored = ""
        if (contracts["backup"] != null) restored = runCatching { restoreIfEmpty(url, token) }.getOrElse { "恢复失败：${it.message}" }
        val replica = runCatching { pushReplica(url, token, device) }.getOrDefault(-1)
        val audits = runCatching { pushAudit(url, token, device) }.getOrDefault(-1)
        val backup = if (contracts["backup"] != null && now - prefs.lastRun("homeBackup") > BACKUP_EVERY_MS) runCatching { backup(url, token, device) }.getOrElse { "备份失败：${it.message}" } else ""
        Report(replica.coerceAtLeast(0), audits.coerceAtLeast(0), backup, restored)
    }

    // ---------------------------------------------------------------- 副本
    private suspend fun pushReplica(url: String, token: String, device: String): Int {
        var sent = 0
        // 记录
        var cursor = prefs.lastRun("replicaRec")
        while (true) {
            val batch = records.changedSince(cursor, BATCH)
            if (batch.isEmpty()) break
            // 健康信息（饮食记录、健康档案）只存在手机上，不同步到家里（docs/AGENT_TEAM_DESIGN.md 第 8 节）
            val ops = batch.filter { it.kind !in com.hearth.core.data.nutrition.LOCAL_ONLY_KINDS }.map { X3Payloads.op("rec", it.id, it.updatedAt, device, X3Payloads.recRow(it)) }
            if (ops.isNotEmpty() && !post(url, token, "/api/v1/replica/push", X3Payloads.push(device, ops))) return -1
            cursor = batch.maxOf { it.updatedAt }
            prefs.markRun("replicaRec", cursor)
            sent += batch.size
            if (batch.size < BATCH) break
        }
        // 提醒（本机提醒表；在副本里是 kind = reminder 的 rec）
        val remCursor = prefs.lastRun("replicaRem")
        val reminders = knowledge.reminders().map(X3Payloads::reminderRec)
        val remChanged = reminders.filter { it.updatedAt > remCursor }.sortedBy { it.updatedAt }
        for (part in remChanged.chunked(BATCH)) {
            if (!post(url, token, "/api/v1/replica/push", X3Payloads.push(device, part.map { X3Payloads.op("rec", it.id, it.updatedAt, device, X3Payloads.recRow(it)) }))) return -1
            prefs.markRun("replicaRem", part.maxOf { it.updatedAt })
            sent += part.size
        }
        // 资料片段（不含日记包导入的）
        val chunkCursor = prefs.lastRun("replicaChunk")
        val chunks = knowledge.everything().filter { it.source != "journal" }
        val chunkChanged = chunks.filter { it.createdAt > chunkCursor }.sortedBy { it.createdAt }
        for (part in chunkChanged.chunked(BATCH)) {
            if (!post(url, token, "/api/v1/replica/push", X3Payloads.push(device, part.map { X3Payloads.op("chunk", it.id, it.createdAt, device, X3Payloads.chunkRow(it)) }))) return -1
            prefs.markRun("replicaChunk", part.maxOf { it.createdAt })
            sent += part.size
        }
        // 现存 id 全集：手机上删掉的，副本里也删
        post(url, token, "/api/v1/replica/push", X3Payloads.push(device, emptyList(), records.exportedIds() + reminders.map { it.id }, chunks.map { it.id }))
        return sent
    }

    private fun pushAudit(url: String, token: String, device: String): Int {
        var sent = 0
        while (true) {
            val lines = audit.peek(BATCH)
            if (lines.isEmpty()) break
            val ops = lines.mapIndexedNotNull { i, l ->
                val o = runCatching { json.parseToJsonElement(l).jsonObject }.getOrNull() ?: return@mapIndexedNotNull null
                val at = runCatching { Instant.parse((o["at"] as JsonPrimitive).content).toEpochMilli() }.getOrDefault(System.currentTimeMillis())
                X3Payloads.op("audit", "a-$at-$i-${l.hashCode().toUInt().toString(16)}", at, device, o)
            }
            if (ops.isNotEmpty() && !post(url, token, "/api/v1/replica/push", X3Payloads.push(device, ops))) return -1
            audit.drop(lines.size)
            sent += ops.size
            if (lines.size < BATCH) break
        }
        return sent
    }

    // ---------------------------------------------------------------- 备份
    private suspend fun backupKey(url: String, token: String): ByteArray {
        prefs.secret(KEY_PREF)?.let(cipher::decrypt)?.let { return Base64.decode(it, Base64.NO_WRAP) }
        val key = ByteArray(32).also(SecureRandom()::nextBytes)
        val b64 = Base64.encodeToString(key, Base64.NO_WRAP)
        prefs.setSecret(KEY_PREF, cipher.encrypt(b64))
        // 托管到家里（只有管理员能存；家人手机存不了就只留本机一份，换机需本人同一台手机的备份文件）
        put(url, token, "/api/v1/backup/key", X3Payloads.backupKey(b64, Instant.now()))
        return key
    }

    private suspend fun backup(url: String, token: String, device: String): String {
        val plain = backend.get().exportBackup().toString().toByteArray(Charsets.UTF_8)
        val key = backupKey(url, token)
        val iv = ByteArray(12).also(SecureRandom()::nextBytes)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }
        val sealed = c.doFinal(plain)
        val sha = MessageDigest.getInstance("SHA-256").digest(sealed).joinToString("") { "%02x".format(it) }
        val meta = X3Payloads.backupMeta(Base64.encodeToString(iv, Base64.NO_WRAP), Instant.now(), plain.size, sha, device)
        if (!put(url, token, "/api/v1/backup/blob", X3Payloads.backupBlob(meta, Base64.encodeToString(sealed, Base64.NO_WRAP)))) return "备份没传上去，下次再试"
        prefs.markRun("homeBackup")
        return "已加密备份到家里（${plain.size / 1024} KB）"
    }

    /** 换机：本机几乎是空的，且这台手机从没恢复过 → 取家里最新备份恢复（只加不改）。 */
    private suspend fun restoreIfEmpty(url: String, token: String): String {
        if (prefs.lastRun("homeRestore") > 0) return ""
        if (records.total() >= EMPTY_BELOW || knowledge.everything().any { it.source != "journal" }) {
            prefs.markRun("homeRestore"); return ""
        }
        val blob = get(url, token, "/api/v1/backup/blob/latest") ?: run { prefs.markRun("homeRestore"); return "" }
        val keyB64 = prefs.secret(KEY_PREF)?.let(cipher::decrypt)
            ?: get(url, token, "/api/v1/backup/key")?.get("keyB64")?.jsonPrimitive?.contentOrNull
            ?: return "家里有备份，但取不到密钥（需要管理员手机）"
        val meta = blob["meta"]!!.jsonObject
        val sealed = Base64.decode(blob["cipherB64"]!!.jsonPrimitive.content, Base64.NO_WRAP)
        val iv = Base64.decode(meta["ivB64"]!!.jsonPrimitive.content, Base64.NO_WRAP)
        val plain = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(Base64.decode(keyB64, Base64.NO_WRAP), "AES"), GCMParameterSpec(128, iv))
        }.doFinal(sealed)
        val root = json.parseToJsonElement(String(plain, Charsets.UTF_8)).jsonObject
        val r = backend.get().restore(root)
        if (prefs.secret(KEY_PREF) == null) prefs.setSecret(KEY_PREF, cipher.encrypt(keyB64))
        prefs.markRun("homeRestore")
        return "已从家里的备份恢复：记录 ${r.records}、提醒 ${r.reminders}、资料 ${r.chunks}"
    }

    // ---------------------------------------------------------------- HTTP
    private fun get(url: String, token: String, path: String): JsonObject? = runCatching {
        client.newCall(Request.Builder().url(url.trimEnd('/') + path).header("Authorization", "Bearer $token").build()).execute().use {
            if (it.isSuccessful) json.parseToJsonElement(it.body?.string().orEmpty()).jsonObject else null
        }
    }.getOrNull()

    private fun post(url: String, token: String, path: String, body: JsonObject): Boolean = send(url, token, path, body, "POST")
    private fun put(url: String, token: String, path: String, body: JsonObject): Boolean = send(url, token, path, body, "PUT")
    private fun send(url: String, token: String, path: String, body: JsonObject, method: String): Boolean = runCatching {
        val req = Request.Builder().url(url.trimEnd('/') + path).header("Authorization", "Bearer $token").method(method, body.toString().toRequestBody(jsonType)).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) android.util.Log.w("ODA-HUB", "$method $path -> ${resp.code}")
            // 推送被整批拒（400）多半是本机数据不合契约：记一条日志，游标不动，修好后重推
            resp.isSuccessful && (path != "/api/v1/replica/push" || (json.parseToJsonElement(resp.body?.string() ?: "{}").jsonObject["rejected"]?.let { r -> (r as? kotlinx.serialization.json.JsonArray)?.size } ?: 0) == 0)
        }
    }.getOrDefault(false)

    private suspend fun deviceId(): String {
        prefs.secret(DEVICE_PREF)?.let { return it }
        val id = "dev-" + ByteArray(5).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        prefs.setSecret(DEVICE_PREF, id)
        return id
    }

    private companion object {
        const val BATCH = 400
        const val BACKUP_EVERY_MS = 20L * 3600_000
        const val EMPTY_BELOW = 5
        const val KEY_PREF = "homeBackupKey"
        const val DEVICE_PREF = "hubDeviceId"
        @Suppress("unused") private val keepIntOrNull = JsonPrimitive(0).intOrNull
    }
}
