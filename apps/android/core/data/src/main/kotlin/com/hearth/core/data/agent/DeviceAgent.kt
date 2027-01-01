package com.hearth.core.data.agent

import com.hearth.core.model.EngineEvent
import com.hearth.core.model.HearthException
import com.hearth.core.network.AgentToolDef
import com.hearth.core.network.HearthApi
import com.hearth.core.network.TurnBody
import com.hearth.core.network.apiCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 手机端智能体（docs/AGENT_RUNTIMES.md 第 4 章）：模型在云端，工具在家里。
 *
 *   用户输入 → [Hearth 情境快照] → 云端模型（流式，带工具定义）
 *     ↳ 模型要求调用工具 → POST Hearth /api/v1/agent/tools/{name}（同一授权管线）→ 结果交回模型 → …
 *     ↳ 模型给出最终回答 → 记录到 Hearth 会话（/turns），出网记录可见
 *
 * 只实现最小的循环：工具定义、情境、授权都来自 Hearth，模型来自用户配置。
 * 家里连不上时退化为纯对话（不下发工具），并明确告诉用户管家看不到家里的数据。
 */
@Singleton
class DeviceAgent @Inject constructor(
    private val hearth: HearthApi,
    private val models: CloudModelStore,
    private val usage: DeviceUsageReporter,
    private val json: Json,
    /** Lazy：LocalAgent 反过来用本类的 streamStep，避免构造期循环依赖 */
    private val localAgent: dagger.Lazy<LocalAgent>,
    @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context,
    /** 每次调用模型记一行（出网记录、用量页读它；不含内容） */
    private val egress: com.hearth.core.data.local.EgressLog,
) {
    @Volatile private var traceDir: java.io.File? = null
    init {
        // 调试包（可调试标志为真）才打请求日志；release 构建此标志为假
        DEBUG_TRACE = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        // 荣耀等机型会过滤 logcat（D8）：请求全文另写一份到 外部文件目录/trace/req.jsonl，adb pull 下来和电脑回放逐项比对
        if (DEBUG_TRACE) traceDir = context.getExternalFilesDir("trace")
    }
    /** 云端请求使用独立的客户端：不经过 Hearth 的地址改写与令牌拦截器，避免把 Hearth 令牌发给第三方。 */
    private val cloud = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .addInterceptor(com.hearth.core.network.EgressInterceptor())
        .build()

    data class Turn(val role: String, val content: String)

    /**
     * 跑一轮对话。history 为本会话此前的消息（正序）。
     * 结束后（成功或失败）把本轮记录到 Hearth 会话；Hearth 不可达时只在本机显示。
     */
    fun send(conversationId: String?, history: List<Turn>, input: String, images: List<String> = emptyList()): Flow<EngineEvent> = flow {
        // 端侧管家打开时：模型、检索、工具全在这台手机上（docs/shengji/ONDEVICE_VL_RAG_AGENT.md）
        if (localAgent.get().enabled()) {
            emitAll(localAgent.get().send(conversationId, history, input, images))
            return@flow
        }
        val cfg = models.current()
        if (!cfg.usable) throw HearthException("device_agent_not_configured", "还没有配置手机直连的云端模型，请在设置里填写")
        val key = models.apiKey() ?: throw HearthException("device_agent_key", "云端模型的 Key 读取失败，请在设置里重新填写")

        // 家里的工具与情境：拿不到时降级为纯对话
        val tools = apiCall(json) { hearth.agentTools() }.getOrNull()
        val homeReachable = tools != null
        var context = if (homeReachable) apiCall(json) { hearth.agentContext(input) }.getOrNull()?.text.orEmpty() else ""
        // 出网前守卫（docs/shengji/UPGRADE_REQUIREMENTS.md D-3d/C-3）：secret 级内容
        // （身份证、银行卡、密钥、密码赋值）无论交给谁都没有用处，在手机上先打码
        val guardedInput = com.hearth.core.data.signals.PrivacyGuard.scrub(input)
        // 出云打码（X4 / D3）：手机号留尾 4 位、地址留到街道；回答和工具参数里的记号换回原文
        val cm = com.hearth.core.data.signals.PrivacyGuard.CloudMask()
        context = com.hearth.core.data.signals.PrivacyGuard.forCloud(context, cm)
        val redacted = guardedInput.masked.size

        val messages = mutableListOf<JsonObject>()
        messages += msg("system", systemPrompt(homeReachable, tools?.scope ?: "off", context))
        history.takeLast(MAX_HISTORY).forEach { messages += msg(it.role, com.hearth.core.data.signals.PrivacyGuard.forCloud(it.content, cm)) }
        messages += msg("user", com.hearth.core.data.signals.PrivacyGuard.forCloud(input, cm))

        val toolDefs = tools?.tools.orEmpty()
        var answer = StringBuilder()
        var status = "complete"
        var tokensIn = 0L
        var tokensOut = 0L
        var rounds = 0
        try {
            withTimeout(TURN_TIMEOUT_MS) {
                var round = 0
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val unmask = com.hearth.core.data.signals.PrivacyGuard.StreamUnmasker(cm)
                    val step = streamStep(cfg.baseUrl, cfg.model, key, messages, toolDefs.takeIf { round < MAX_TOOL_ROUNDS }) { delta ->
                        val shown = unmask.feed(delta)
                        if (shown.isNotEmpty()) { answer.append(shown); emit(EngineEvent.Text(shown)) }
                    }
                    unmask.flush().takeIf { it.isNotEmpty() }?.let { answer.append(it); emit(EngineEvent.Text(it)) }
                    tokensIn += step.tokensIn
                    tokensOut += step.tokensOut
                    rounds++
                    if (step.toolCalls.isEmpty()) break
                    // 模型要求调用工具：把 assistant 的 tool_calls 原样放回，再逐个执行
                    messages += buildJsonObject {
                        put("role", "assistant")
                        put("content", step.text.ifEmpty { null }?.let(::JsonPrimitive) ?: JsonNull)
                        put("tool_calls", buildJsonArray {
                            step.toolCalls.forEach { c ->
                                add(buildJsonObject {
                                    put("id", c.id)
                                    put("type", "function")
                                    put("function", buildJsonObject {
                                        put("name", c.name)
                                        put("arguments", c.arguments.ifBlank { "{}" })
                                    })
                                })
                            }
                        })
                    }
                    for (c in step.toolCalls) {
                        emit(EngineEvent.ToolCall(c.id, c.name))
                        val args = runCatching { json.parseToJsonElement(cm.unmask(c.arguments.ifBlank { "{}" })).jsonObject }.getOrNull()
                        val result = if (args == null) {
                            "参数不是合法的 JSON：${c.arguments.take(200)}"
                        } else {
                            apiCall(json) { hearth.runAgentTool(c.name, args) }
                                .fold({ it.text }, { e -> "工具调用失败：${e.message}" })
                        }
                        emit(EngineEvent.ToolResult(c.id, ok = !result.startsWith("工具调用失败"), summary = null))
                        messages += buildJsonObject {
                            put("role", "tool")
                            put("tool_call_id", c.id)
                            put("content", com.hearth.core.data.signals.PrivacyGuard.forCloud(result.take(MAX_TOOL_RESULT), cm))
                        }
                    }
                    // 本步的文字（通常是“我查一下”）不算最终回答
                    answer = StringBuilder()
                    round++
                }
            }
            emit(EngineEvent.Done(null, null))
        } catch (e: HearthException) {
            status = "error"
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 超时是 CancellationException 的子类，先单独处理
            if (e is kotlinx.coroutines.TimeoutCancellationException) {
                status = "error"
                throw HearthException("device_agent_timeout", "云端模型处理超时，请重试")
            }
            status = "cancelled"
            throw e
        } catch (e: IOException) {
            status = "error"
            throw HearthException("device_agent_network", CloudErrors.network(e, cloud = true))
        } finally {
            // 记下本轮直连用量（本机先攒着，家里可达时批量上报进全家预算；不含对话内容）
            if (tokensIn + tokensOut > 0) {
                runCatching {
                    usage.record(
                        DeviceUsageEntry(
                            provider = cfg.provider.ifBlank { "custom" },
                            model = cfg.model,
                            tokensIn = tokensIn,
                            tokensOut = tokensOut,
                            calls = rounds.coerceAtLeast(1),
                            redacted = redacted,
                            at = java.time.Instant.now().toString(),
                        ),
                    )
                }
            }
            // 取消时也要记下本轮（NonCancellable：协程已取消仍能完成这次请求）
            if (conversationId != null && homeReachable) withContext(NonCancellable) {
                apiCall(json) {
                    hearth.recordTurn(
                        conversationId,
                        TurnBody(input = input, output = answer.toString(), status = status, model = cfg.model, provider = cfg.provider.ifBlank { null }),
                    )
                }
            }
        }
    }.flowOn(Dispatchers.IO)

    private fun systemPrompt(homeReachable: Boolean, scope: String, context: String): String = buildString {
        append("你是这个家的管家，通过 Hearth 管理家里的事务。回答简洁，使用中文。")
        when {
            !homeReachable -> append("\n现在连不上家里的 Hearth：你看不到家里的任何数据，也不能操作。涉及家里的问题，请如实说明，并建议稍后再试。")
            scope == "off" || scope == "chat" -> append("\n主人没有授权你在手机上使用家里的工具：只能聊天，涉及家里数据的问题请建议主人在家里的管家那里问。")
            scope == "read" -> append("\n你可以用工具查看家里的简报、事务、账目和目标，但不能修改。需要修改时，告诉主人在 App 里操作或交给家里的管家。")
            else -> append("\n需要家里的数据时先用工具查，不要猜；工具返回“需要用户确认”时如实转告，不要重复调用。")
        }
        if (context.isNotBlank()) append("\n\n").append(context)
    }

    private fun msg(role: String, content: String) = buildJsonObject {
        put("role", role)
        put("content", content)
    }

    // ---------------- 流式调用 ----------------

    internal data class ToolCall(val id: String, val name: String, val arguments: String)
    internal data class StepResult(val text: String, val toolCalls: List<ToolCall>, val tokensIn: Long = 0, val tokensOut: Long = 0)

    /** 发一次 chat/completions（SSE），边收边回调文字；返回本步的完整文字与工具调用。端侧管家（LocalAgent）共用这一段。 */
    internal suspend fun streamStep(
        baseUrl: String,
        model: String,
        key: String,
        messages: List<JsonObject>,
        tools: List<AgentToolDef>?,
        maxTokens: Int? = null,
        /** 追加到请求体的字段（联网搜索的 enable_search / search_options） */
        extra: JsonObject? = null,
        onText: suspend (String) -> Unit,
    ): StepResult {
        val body = buildJsonObject {
            put("model", model)
            put("stream", true)
            maxTokens?.let { put("max_tokens", it) }
            // 管家要的是稳定、准确，不是文采：低温度让工具选择和事实复述更一致（电脑回放器实测同一题三次结果不同）
            put("temperature", 0.3)
            // 日常对话关深度思考（与服务端 models.yaml 的 qwen-fast 对齐）：秒级响应、不多烧 reasoning token。非百炼服务会忽略此字段
            put("enable_thinking", false)
            put("messages", JsonArray(messages))
            if (!tools.isNullOrEmpty()) {
                put("tools", JsonArray(tools.map { t -> buildJsonObject { put("type", "function"); put("function", t.function) } }))
            }
            // 百炼流式默认不回 token 数；要了才有最后一个带 usage 的分片（用量页按它算，2026-11-01 实测带工具调用也正常）。
            // 只对百炼开：别家兼容接口不一定认这个字段
            if (baseUrl.contains("aliyuncs.com")) put("stream_options", buildJsonObject { put("include_usage", true) })
            extra?.forEach { (k, v) -> put(k, v) }
        }
        val t0 = System.currentTimeMillis()
        val loopback = Regex("//(127\\.0\\.0\\.1|localhost)[:/]").containsMatchIn(baseUrl)
        val purpose = when {
            extra != null -> "search"
            !tools.isNullOrEmpty() -> "chat"
            else -> "other"
        }
        if (DEBUG_TRACE) {
            // 仅调试包：把发给模型的内容写到 logcat（tag ODA-REQ），真机和电脑回放对不上时用来逐字比对。不含密钥。
            val sys = messages.firstOrNull { (it["role"] as? JsonPrimitive)?.contentOrNull == "system" }?.get("content")?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            val user = messages.lastOrNull { (it["role"] as? JsonPrimitive)?.contentOrNull == "user" }?.get("content")?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            android.util.Log.i("ODA-REQ", "model=$model msgs=${messages.size} tools=${tools?.size ?: 0} sysLen=${sys.length} user=${user.take(80)}")
            android.util.Log.i("ODA-REQ", "SYS<<" + sys.chunked(900).joinToString("\n") + ">>")
            messages.takeLast(6).forEach { m -> android.util.Log.i("ODA-REQ", "MSG " + m.toString().take(400)) }
            traceDir?.let { dir -> runCatching { RequestTrace.append(dir, RequestTrace.line(model, messages, tools, if (Regex("//(127\\.0\\.0\\.1|localhost)[:/]").containsMatchIn(baseUrl)) "device" else "cloud")) } }
        }
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/chat/completions")
            .header("Authorization", "Bearer $key")
            .header("Accept", "text/event-stream")
            .post(json.encodeToString(JsonObject.serializer(), body).toRequestBody("application/json".toMediaType()))
            .build()

        val text = StringBuilder()
        val calls = sortedMapOf<Int, Triple<StringBuilder, StringBuilder, StringBuilder>>() // index → (id, name, args)
        var tokensIn = 0L
        var tokensOut = 0L
        var result = "failed"
        try {
            cloud.newCall(request).execute().use { res ->
                if (!res.isSuccessful) {
                    val detail = runCatching { res.body?.string() }.getOrNull()?.let { CloudErrors.detail(it) }
                    throw HearthException("device_agent_http_${res.code}", cloudError(res.code, detail, model), res.code)
                }
                val source = res.body?.source() ?: throw IOException("空响应")
                while (!source.exhausted()) {
                    currentCoroutineContext().ensureActive()
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    val chunk = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: continue
                    // 用量：多数 OpenAI 兼容服务在最后一个 chunk 带 usage（可能为 null，防御式解析）。
                    // 取最后一次给的数：有的服务每个分片都带累计值，加起来会多算
                    (chunk["usage"] as? JsonObject)?.let { u ->
                        (u["prompt_tokens"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.let { tokensIn = it }
                        (u["completion_tokens"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.let { tokensOut = it }
                    }
                    // 百炼等服务的尾分片里 choices[].delta 可能是 null，不能当成错误
                    val choice = (chunk["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: continue
                    val delta = choice["delta"] as? JsonObject ?: continue
                    delta["content"]?.stringOrNull()?.takeIf { it.isNotEmpty() }?.let {
                        text.append(it)
                        onText(it)
                    }
                    (delta["tool_calls"] as? JsonArray)?.forEach { tc ->
                        val o = tc as? JsonObject ?: return@forEach
                        val index = o["index"]?.jsonPrimitive?.intOrNull ?: 0
                        val slot = calls.getOrPut(index) { Triple(StringBuilder(), StringBuilder(), StringBuilder()) }
                        o["id"]?.stringOrNull()?.let { slot.first.append(it) }
                        val fn = o["function"] as? JsonObject
                        fn?.get("name")?.stringOrNull()?.let { slot.second.append(it) }
                        fn?.get("arguments")?.stringOrNull()?.let { slot.third.append(it) }
                    }
                }
            }
            result = "ok"
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw e // 超时算失败（result 保持 failed）
        } catch (e: kotlinx.coroutines.CancellationException) {
            result = "stopped" // 主人点了停止、离开页面
            throw e
        } finally {
            val host = runCatching { java.net.URI(baseUrl).host }.getOrNull() ?: baseUrl.take(60)
            egress.record(com.hearth.core.data.local.EgressLog.Call(t0, model, host, !loopback, tokensIn, tokensOut, System.currentTimeMillis() - t0, result, purpose))
        }
        return StepResult(
            text.toString(),
            calls.values
                .filter { it.second.isNotEmpty() }
                .mapIndexed { i, (id, name, args) -> ToolCall(id.toString().ifEmpty { "call_$i" }, name.toString(), args.toString()) },
            tokensIn,
            tokensOut,
        )
    }

    private fun JsonElement.stringOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull

    private fun cloudError(code: Int, detail: String?, model: String): String = CloudErrors.message(code, detail, model)

    private companion object {
        /** 调试包才打请求日志（release 构建里 BuildConfig 不存在此开关，用 ApplicationInfo 判断更稳，见下） */
        @Volatile var DEBUG_TRACE: Boolean = false
        const val MAX_TOOL_ROUNDS = 6
        const val MAX_HISTORY = 20
        const val MAX_TOOL_RESULT = 8000
        const val TURN_TIMEOUT_MS = 120_000L
    }
}
