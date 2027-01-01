package com.hearth.core.data.agent

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.hearth.core.data.security.TokenCipher
import com.hearth.core.model.EngineEvent
import com.hearth.core.model.HearthException
import com.hearth.core.network.HearthApi
import com.hearth.core.network.TurnBody
import com.hearth.core.network.apiCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 手机上运行的 DeepSeek Harness（docs/PHONE_AGENT.md）。
 *
 * dsh 需要 Node.js ≥ 22.19，App 内无法嵌入，因此运行在同一台手机的 Termux 中：
 *   App ──127.0.0.1:<port>（配对密钥）──► hearth-phone-dsh 桥 ──stdio──► dsh（云端模型 + 家里 Hearth 的 MCP 工具）
 *
 * 本类负责：保存桥的端口与配对密钥（加密）、检查状态、发起一轮对话（SSE，与 Hearth 对话接口的事件相同），
 * 并把完成的一轮记录到家里 Hearth 的会话中。
 */
data class PhoneHarnessConfig(val port: Int = 8765, val paired: Boolean = false)

@Serializable
private data class TurnRequest(
    val conversationId: String,
    val input: String,
    val history: List<HistoryItem>,
)

@Serializable
private data class HistoryItem(val role: String, val content: String)

@Singleton
class PhoneHarness @Inject constructor(
    private val store: DataStore<Preferences>,
    private val cipher: TokenCipher,
    private val hearth: HearthApi,
    private val json: Json,
) {
    /** 本机回环：独立客户端，不经过 Hearth 的地址改写与令牌拦截器。 */
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .build()

    val config: Flow<PhoneHarnessConfig> = store.data.map { p ->
        PhoneHarnessConfig(port = p[PORT] ?: 8765, paired = p[SECRET] != null)
    }

    suspend fun pair(port: Int, secret: String) = store.edit {
        it[PORT] = port
        it[SECRET] = cipher.encrypt(secret.trim())
    }

    suspend fun unpair() = store.edit {
        it.remove(PORT)
        it.remove(SECRET)
    }

    private suspend fun secret(): String? = store.data.first()[SECRET]?.let(cipher::decrypt)
    private suspend fun port(): Int = store.data.first()[PORT] ?: 8765

    /** 桥是否在运行：返回 null 表示正常，否则为可展示的原因。 */
    suspend fun check(): String? = withContext(Dispatchers.IO) {
        val secret = secret() ?: return@withContext "还没有配对"
        val req = Request.Builder().url("http://127.0.0.1:${port()}/health").header("Authorization", "Bearer $secret").build()
        runCatching {
            client.newCall(req).execute().use { r ->
                when (r.code) {
                    200 -> null
                    401 -> "配对密钥不正确，请重新粘贴"
                    503 -> "DeepSeek Harness 没有就绪：${r.body?.string()?.take(160)}"
                    else -> "桥返回 ${r.code}"
                }
            }
        }.getOrElse { "连不上手机上的 DeepSeek Harness：请在 Termux 中运行 hearth-phone-dsh" }
    }

    /**
     * 通过手机上的 dsh 跑一轮。conversationId 为家里 Hearth 的会话（引擎 device），
     * dsh 以它为会话 ID，因此上下文在 dsh 与 Hearth 中一致。
     */
    fun send(conversationId: String, history: List<DeviceAgent.Turn>, input: String): Flow<EngineEvent> {
        var answer = StringBuilder()
        var status = "complete"
        return callbackFlow {
            val secret = secret() ?: throw HearthException("phone_dsh_not_paired", "还没有和手机上的 DeepSeek Harness 配对")
            val body = json.encodeToString(
                TurnRequest.serializer(),
                TurnRequest(conversationId, input, history.takeLast(20).map { HistoryItem(it.role, it.content) }),
            )
            val request = Request.Builder()
                .url("http://127.0.0.1:${port()}/turn")
                .header("Authorization", "Bearer $secret")
                .header("Accept", "text/event-stream")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            val listener = object : EventSourceListener() {
                override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                    val e = parse(data) ?: return
                    if (e is EngineEvent.Text) answer.append(e.delta)
                    if (e is EngineEvent.TextReset) answer = StringBuilder()
                    if (e is EngineEvent.ToolCall) answer = StringBuilder() // 工具调用前的文字不算最终回答
                    if (e is EngineEvent.Error) status = "error"
                    trySend(e)
                    if (e is EngineEvent.Done || e is EngineEvent.Error) close()
                }

                override fun onClosed(eventSource: EventSource) {
                    close()
                }

                override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                    status = "error"
                    close(
                        when {
                            response?.code == 401 -> HearthException("phone_dsh_unauthorized", "配对密钥不正确，请在设置里重新配对", 401)
                            response != null -> HearthException("phone_dsh_${response.code}", "手机上的 DeepSeek Harness 返回 ${response.code}", response.code)
                            else -> HearthException("phone_dsh_offline", "连不上手机上的 DeepSeek Harness：请在 Termux 中运行 hearth-phone-dsh")
                        },
                    )
                }
            }
            val source = EventSources.createFactory(client).newEventSource(request, listener)
            awaitClose { source.cancel() }
        }.onCompletion { cause ->
            if (cause is kotlinx.coroutines.CancellationException) status = "cancelled"
            // 记录到家里的会话（家里连不上时静默失败，本机界面照常显示）
            withContext(NonCancellable) {
                apiCall(json) {
                    hearth.recordTurn(conversationId, TurnBody(input = input, output = answer.toString(), status = status, model = "deepseek-harness", provider = "phone-dsh"))
                }
            }
        }.flowOn(Dispatchers.IO)
    }

    private fun parse(data: String): EngineEvent? {
        val o = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: return null
        fun str(k: String) = o[k]?.jsonPrimitive?.contentOrNull
        return when (str("type")) {
            "text" -> str("delta")?.let { EngineEvent.Text(it) }
            "tool_call" -> EngineEvent.ToolCall(str("id").orEmpty(), str("name") ?: "tool")
            "tool_result" -> EngineEvent.ToolResult(str("id").orEmpty(), o["ok"]?.jsonPrimitive?.booleanOrNull ?: true, str("summary"))
            "done" -> EngineEvent.Done(null, null)
            "error" -> EngineEvent.Error(str("code") ?: "error", str("message") ?: "出了点问题", o["retryable"]?.jsonPrimitive?.booleanOrNull ?: true)
            else -> null
        }
    }

    /** 让 App 帮用户生成 Termux 中的安装配置命令所需的 MCP 令牌（作用域 mcp + device）。 */
    suspend fun issueHearthToken(): Result<String> = apiCall(json) { hearth.issuePhoneEngineToken().token }

    private companion object {
        val PORT = intPreferencesKey("phone_dsh_port")
        val SECRET = stringPreferencesKey("phone_dsh_secret_enc")
    }
}
