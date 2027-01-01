package com.hearth.core.data.brain

import com.hearth.core.data.ondevice.OnDevicePrefs
import com.hearth.core.data.session.SessionStore
import com.hearth.core.network.EgressGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.Instant
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * "家里优先"（ODA M6）：开关打开、联网、且能连到家里的 Hearth 时，把攒下的信号送给家里的管家处理
 * （家里算力强、有长期记忆）；连不上就静默回到本机，什么都不丢——信号早已在本机入库并抽取过。
 *
 * 只做上行（信号）和取回家里的建议（outbox）。家里的 /llm/v1 作为"升级大脑"尚未验证，所以不依赖它。
 */
@Singleton
class HomeBridge @Inject constructor(
    private val session: SessionStore,
    private val prefs: OnDevicePrefs,
    private val records: LocalRecords,
    private val json: Json,
) {
    private val client by lazy { OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build() }
    private val jsonType = "application/json".toMediaType()

    suspend fun reachable(): Boolean = withContext(Dispatchers.IO) {
        val (url, token) = session.homeConnection() ?: return@withContext false
        EgressGuard.allow(EgressGuard.hostOf(url))
        runCatching {
            client.newCall(Request.Builder().url(url.trimEnd('/') + "/api/v1/me").header("Authorization", "Bearer $token").build()).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    /** 送出上行队列。返回成功送出的条数；连不上返回 0。 */
    suspend fun syncUp(): Int = withContext(Dispatchers.IO) {
        if (!prefs.current().homeFirst) return@withContext 0
        val (url, token) = session.homeConnection() ?: return@withContext 0
        EgressGuard.allow(EgressGuard.hostOf(url))
        val batch = records.list("upq", "open", 40, order = "created_at ASC")
        if (batch.isEmpty()) return@withContext 0
        val signals = JsonArray(
            batch.map { r ->
                buildJsonObject {
                    put("sourceId", "oda:" + r.id)
                    put("source", if (r.source == "sms") "sms" else "notification")
                    r.s("sender")?.let { put("sender", it) }
                    put("text", r.body.take(1500))
                    put("receivedAt", Instant.ofEpochMilli(r.l("at") ?: r.createdAt).toString())
                }
            },
        )
        val ok = runCatching {
            val req = Request.Builder().url(url.trimEnd('/') + "/api/v1/signals").header("Authorization", "Bearer $token")
                .post(JsonObject(mapOf("signals" to signals)).toString().toRequestBody(jsonType)).build()
            client.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
        if (!ok) return@withContext 0
        batch.forEach { records.update(it.id) { r -> r.copy(status = "sent") } }
        batch.size
    }

    /** 取回家里想对你说的话（outbox），转成本机的"洞察"，经价值闸再展示。返回新增条数。 */
    suspend fun pullOutbox(insights: Insights): Int = withContext(Dispatchers.IO) {
        if (!prefs.current().homeFirst) return@withContext 0
        val (url, token) = session.homeConnection() ?: return@withContext 0
        val since = prefs.lastRun("homeOutbox")
        val body = runCatching {
            val req = Request.Builder().url(url.trimEnd('/') + "/api/v1/outbox" + if (since > 0) "?since=" + Instant.ofEpochMilli(since) else "")
                .header("Authorization", "Bearer $token").build()
            client.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null }
        }.getOrNull() ?: return@withContext 0
        val items = (runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()?.get("items") as? JsonArray).orEmpty()
        var n = 0
        for (e in items) {
            val o = e as? JsonObject ?: continue
            val title = (o["title"] as? JsonPrimitive)?.contentOrNull ?: continue
            val id = (o["id"] as? JsonPrimitive)?.contentOrNull ?: continue
            val r = insights.add(
                "home", "home", title, (o["body"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                listOf("家里的管家" to "outbox $id"), emptyList(), dedupeExtra = id,
            )
            if (r != null) n++
        }
        prefs.markRun("homeOutbox")
        n
    }

    // ---------------------------------------------------------------- 家里的机器人（契约 I4 / X3 robot-*）
    /** 机器人调用结果：ok 时 body 是 hearthd 返回的 JSON；失败时 message 是给主人看的人话。 */
    data class RobotReply(val ok: Boolean, val body: JsonObject? = null, val message: String = "")

    suspend fun robotStatus(): RobotReply = robot("GET", "/api/v1/robot/status", null)
    suspend fun robotPlan(instruction: String, context: String?): RobotReply =
        robot("POST", "/api/v1/robot/plan", buildJsonObject { put("instruction", instruction.take(200)); context?.takeIf { it.isNotBlank() }?.let { put("context", it.take(500)) } })
    suspend fun robotRun(planId: String, pendingId: String): RobotReply =
        robot("POST", "/api/v1/robot/run", buildJsonObject { put("plan_id", planId); put("pending_id", pendingId.take(80)) })
    suspend fun robotStop(): RobotReply = robot("POST", "/api/v1/robot/stop", JsonObject(emptyMap()))

    private suspend fun robot(method: String, path: String, body: JsonObject?): RobotReply = withContext(Dispatchers.IO) {
        val (url, token) = session.homeConnection() ?: return@withContext RobotReply(false, message = "这台手机还没和家里的 Hearth 配对，机器人要经家里转达")
        EgressGuard.allow(EgressGuard.hostOf(url))
        runCatching {
            val b = Request.Builder().url(url.trimEnd('/') + path).header("Authorization", "Bearer $token")
            if (body != null) b.method(method, body.toString().toRequestBody(jsonType)) else b.get()
            client.newCall(b.build()).execute().use { resp ->
                val o = runCatching { json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject }.getOrNull()
                if (resp.isSuccessful && o != null) RobotReply(true, o)
                else RobotReply(false, o, (o?.get("message") as? JsonPrimitive)?.contentOrNull ?: when (resp.code) {
                    404 -> "家里的 Hearth 版本较旧，还不支持机器人"
                    503 -> "家里的机器人现在连不上"
                    else -> "机器人没办成（${resp.code}）"
                })
            }
        }.getOrElse { RobotReply(false, message = "连不上家里的 Hearth（可能不在家里网络里），机器人这会儿用不了") }
    }
}
