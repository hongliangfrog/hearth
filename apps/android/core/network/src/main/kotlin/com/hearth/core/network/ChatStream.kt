package com.hearth.core.network

import com.hearth.core.model.CardParser
import com.hearth.core.model.EngineEvent
import com.hearth.core.model.HearthException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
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

/**
 * 对话流：POST /api/v1/conversations/{id}/messages，以 SSE 接收 EngineEvent。
 * 取消 Flow 的收集会关闭连接，服务端随之取消本轮对话。
 */
class ChatStream(
    baseClient: OkHttpClient,
    private val json: Json,
) {
    // 本地模型生成较慢：读超时放宽到 10 分钟（服务端每 15 秒发一次心跳注释）
    private val client = baseClient.newBuilder()
        .readTimeout(10, TimeUnit.MINUTES)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    /** images：对话里附的图片，(base64, mimeType)，最多 3 张（docs/BENCHMARK.md T4）。 */
    fun send(conversationId: String, content: String, images: List<Pair<String, String>> = emptyList()): Flow<EngineEvent> = callbackFlow {
        val fields = mutableMapOf<String, kotlinx.serialization.json.JsonElement>("content" to JsonPrimitive(content))
        if (images.isNotEmpty()) {
            fields["images"] = kotlinx.serialization.json.JsonArray(
                images.take(3).map { (data, mime) -> JsonObject(mapOf("data" to JsonPrimitive(data), "mimeType" to JsonPrimitive(mime))) },
            )
        }
        val body = json.encodeToString(JsonObject.serializer(), JsonObject(fields))
        val request = Request.Builder()
            .url(PLACEHOLDER_BASE_URL + "api/v1/conversations/$conversationId/messages")
            .header("Accept", "text/event-stream")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()

        val listener = object : EventSourceListener() {
            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                val event = parse(type, data) ?: return
                trySend(event)
                if (event is EngineEvent.Done || event is EngineEvent.Error) close()
            }

            override fun onClosed(eventSource: EventSource) {
                close()
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                val error = when {
                    response != null && !response.isSuccessful -> {
                        val raw = runCatching { response.body?.string() }.getOrNull()
                        val message = raw?.let { runCatching { json.parseToJsonElement(it).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull }.getOrNull() }
                        HearthException("http_${response.code}", message ?: defaultMessage(response.code), response.code)
                    }
                    t != null -> t.toHearthException(json)
                    else -> HearthException("stream_closed", "连接中断，请重试")
                }
                close(error)
            }
        }

        val source = EventSources.createFactory(client).newEventSource(request, listener)
        awaitClose { source.cancel() }
    }

    private fun parse(type: String?, data: String): EngineEvent? {
        val obj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: return null
        fun str(key: String) = obj[key]?.jsonPrimitive?.contentOrNull
        return when (type ?: str("type")) {
            "text" -> str("delta")?.let { EngineEvent.Text(it) }
            "tool_call" -> EngineEvent.ToolCall(str("id") ?: "", str("name") ?: "tool")
            "tool_result" -> EngineEvent.ToolResult(
                id = str("id") ?: "",
                ok = obj["ok"]?.jsonPrimitive?.booleanOrNull ?: true,
                summary = str("summary"),
                card = obj["card"]?.let { runCatching { json.decodeFromJsonElement(com.hearth.core.model.ActionCard.serializer(), it) }.getOrNull() },
            )
            "suggestions" -> EngineEvent.Suggestions(
                obj["items"]?.let { el ->
                    runCatching { el.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull } }.getOrNull()
                }.orEmpty().take(3),
            )
            // 本轮结果卡（需求 11.3）：字段缺失走默认值，解不了就当成没有这张卡
            "result_card" -> obj["card"]?.let {
                runCatching { json.decodeFromJsonElement(com.hearth.core.model.ResultCardDto.serializer(), it) }.getOrNull()
            }?.let(EngineEvent::ResultCard)
            // 呈现卡（R06 M3）：引擎 card_present 入库后随 SSE 下发；手动按字段分派，解不了就跳过
            "card" -> obj["card"]?.let { CardParser.parseCard(it.jsonObject) }?.let(EngineEvent::Card)
            "done" -> {
                val usage = obj["usage"]?.jsonObject
                EngineEvent.Done(usage?.get("inputTokens")?.jsonPrimitive?.intOrNull, usage?.get("outputTokens")?.jsonPrimitive?.intOrNull)
            }
            "error" -> EngineEvent.Error(
                code = str("code") ?: "error",
                message = str("message") ?: "出了点问题",
                retryable = obj["retryable"]?.jsonPrimitive?.booleanOrNull ?: true,
            )
            else -> null // 未知事件忽略，保证向前兼容
        }
    }
}
