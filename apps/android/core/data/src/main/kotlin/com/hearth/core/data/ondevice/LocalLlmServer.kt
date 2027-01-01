package com.hearth.core.data.ondevice

import android.content.Context
import android.util.Log
import com.hearth.core.model.HearthException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

/*
 * 手机本机推理服务（ONDEVICE_VL_RAG_AGENT.md §4、§5.1）。
 *
 * llama.cpp 官方 llama-server 以 libllama-server.so 的名义打进 APK（Android 10 起 App 数据目录不可执行，
 * nativeLibraryDir 可以），App 以子进程启动它，再用现有 OpenAI 兼容客户端（DeviceAgent）去连。
 *
 * 安全：只听 127.0.0.1；每次启动随机端口 + 随机 --api-key（同一台手机的其他 App 也能连回环地址）。
 * 资源：同一时刻只常驻一个对话模型；空闲 10 分钟停进程释放内存；进程挂了下一轮自动重启。
 * 参数来自 2026-10-17 Magic 6 实测（docs/shengji/D0-results-BVL-AN00.md）：4 线程最快，6/8 线程会用到小核反而变慢。
 */
data class LocalEndpoint(val baseUrl: String, val apiKey: String, val packId: String)

sealed interface ServerStatus {
    data object Stopped : ServerStatus
    data class Starting(val packId: String) : ServerStatus
    data class Running(val packId: String, val port: Int) : ServerStatus
    data class Failed(val reason: String) : ServerStatus
}

@Singleton
class LocalLlmServer @Inject constructor(
    @ApplicationContext private val context: Context,
    private val packs: ModelPackStore,
    private val json: Json,
) {
    private class Proc(val process: Process, val port: Int, val key: String, val packId: String) {
        @Volatile var lastUsed = System.currentTimeMillis()
        val baseUrl get() = "http://127.0.0.1:$port/v1"
        fun alive() = runCatching { process.exitValue(); false }.getOrDefault(true)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val embedMutex = Mutex()
    @Volatile private var chat: Proc? = null
    @Volatile private var embedder: Proc? = null
    private var idleJob: Job? = null
    private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(300, TimeUnit.SECONDS).build()

    private val _status = MutableStateFlow<ServerStatus>(ServerStatus.Stopped)
    val status: StateFlow<ServerStatus> = _status.asStateFlow()

    val binary: File get() = File(context.applicationInfo.nativeLibraryDir, "libllama-server.so")
    val supported: Boolean get() = binary.isFile

    /** 拿到对话模型的地址；没启动就启动（首次加载 2B 约 3–6 秒）。 */
    suspend fun ensureChat(packId: String): LocalEndpoint = mutex.withLock {
        val pack = MODEL_PACKS.firstOrNull { it.id == packId } ?: throw HearthException("ondevice_pack", "未知的端侧模型：$packId", 0)
        chat?.let { p ->
            if (p.alive() && p.packId == packId) {
                p.lastUsed = System.currentTimeMillis()
                return@withLock LocalEndpoint(p.baseUrl, p.key, packId)
            }
            stopProc(p)
            chat = null
        }
        if (!supported) throw HearthException("ondevice_unsupported", "这台手机的安装包里没有端侧推理程序（只支持 arm64）", 0)
        packs.refresh()
        if (!packs.state.value.ready(pack)) throw HearthException("ondevice_not_installed", "端侧模型「${pack.label}」还没下载，请到 设置 → 大脑与模型 下载", 0)
        _status.value = ServerStatus.Starting(packId)
        val llm = packs.pathOf(pack.file(PackFileRole.LLM)!!)
        val args = mutableListOf(
            "-m", llm.absolutePath,
            "--jinja", "--reasoning", "off",
            "-c", pack.ctx.toString(), "-np", "1",
            "-t", "4", "-tb", "4",
            "-cram", "256",
            "--image-max-tokens", "256",
        )
        pack.file(PackFileRole.MMPROJ)?.let { f -> packs.pathOf(f).takeIf { it.isFile }?.let { args += listOf("--mmproj", it.absolutePath) } }
        val p = try {
            launch(packId, args, "chat")
        } catch (e: HearthException) {
            _status.value = ServerStatus.Failed(e.message ?: "启动失败")
            throw e
        }
        chat = p
        _status.value = ServerStatus.Running(packId, p.port)
        LocalLlmService.start(context)
        startIdleWatch()
        LocalEndpoint(p.baseUrl, p.key, packId)
    }

    /** 向量化（bge-small-zh，512 维，已归一化）。嵌入模型没装时返回 null，调用方退回关键词检索。 */
    suspend fun embed(texts: List<String>): List<FloatArray>? {
        if (texts.isEmpty()) return emptyList()
        val p = embedMutex.withLock {
            embedder?.takeIf { it.alive() }?.also { it.lastUsed = System.currentTimeMillis() } ?: run {
                if (!supported || !packs.isReady(EMBED_FILE)) return null
                embedder?.let(::stopProc)
                val args = listOf(
                    "-m", packs.pathOf(EMBED_FILE).absolutePath,
                    "--embedding", "--pooling", "cls",
                    "-c", "512", "-b", "512", "-ub", "512", "-np", "1", "-t", "2",
                )
                runCatching { launch(PACK_EMBED, args, "embed") }.getOrNull()?.also {
                    embedder = it
                    LocalLlmService.start(context)
                    startIdleWatch()
                } ?: return null
            }
        }
        return withContext(Dispatchers.IO) {
            runCatching {
                val body = buildJsonObject { put("input", JsonArray(texts.map { JsonPrimitive(it.take(460)) })) }
                val req = Request.Builder().url("${p.baseUrl}/embeddings")
                    .header("Authorization", "Bearer ${p.key}")
                    .post(json.encodeToString(JsonObject.serializer(), body).toRequestBody(JSON))
                    .build()
                http.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@runCatching null
                    val data = json.parseToJsonElement(res.body!!.string()).jsonObject["data"]!!.jsonArray
                    data.map { item ->
                        val arr = item.jsonObject["embedding"]!!.jsonArray
                        val v = FloatArray(arr.size) { i -> arr[i].jsonPrimitive.doubleOrNull?.toFloat() ?: 0f }
                        normalize(v)
                    }
                }
            }.getOrNull()
        }
    }

    /** 真机测速：短对话一轮，返回（首字毫秒，生成字/秒）。 */
    suspend fun bench(packId: String): Pair<Long, Double> = withContext(Dispatchers.IO) {
        val ep = ensureChat(packId)
        val body = buildJsonObject {
            put("max_tokens", 64)
            put("messages", JsonArray(listOf(buildJsonObject { put("role", "user"); put("content", "用两句话介绍你能帮家庭做什么") })))
        }
        val req = Request.Builder().url("${ep.baseUrl}/chat/completions")
            .header("Authorization", "Bearer ${ep.apiKey}")
            .post(json.encodeToString(JsonObject.serializer(), body).toRequestBody(JSON))
            .build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw HearthException("ondevice_bench", "测速失败（${res.code}）", res.code)
            val t = json.parseToJsonElement(res.body!!.string()).jsonObject["timings"]!!.jsonObject
            val promptMs = t["prompt_ms"]!!.jsonPrimitive.doubleOrNull ?: 0.0
            val tps = t["predicted_per_second"]!!.jsonPrimitive.doubleOrNull ?: 0.0
            promptMs.toLong() to tps
        }
    }

    fun touch() {
        chat?.lastUsed = System.currentTimeMillis()
    }

    suspend fun stopAll() = mutex.withLock {
        chat?.let(::stopProc)
        embedder?.let(::stopProc)
        chat = null
        embedder = null
        _status.value = ServerStatus.Stopped
        LocalLlmService.stop(context)
    }

    // ---------------- 进程 ----------------

    private suspend fun launch(packId: String, modelArgs: List<String>, tag: String): Proc = withContext(Dispatchers.IO) {
        val port = freePort()
        val key = randomKey()
        val logs = File(context.filesDir, "logs").apply { mkdirs() }
        val log = File(logs, "llama-$tag.log")
        if (log.length() > 2_000_000) log.delete()
        val cmd = listOf(binary.absolutePath) + modelArgs + listOf("--host", "127.0.0.1", "--port", port.toString(), "--api-key", key, "--no-ui")
        val process = ProcessBuilder(cmd)
            .directory(packs.dir)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            .start()
        val proc = Proc(process, port, key, packId)
        val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (!proc.alive()) {
                val tail = runCatching { log.readLines().takeLast(3).joinToString(" / ") }.getOrDefault("")
                throw HearthException("ondevice_start", "端侧模型启动失败：${tail.take(200)}", 0)
            }
            val ok = runCatching {
                http.newCall(Request.Builder().url("http://127.0.0.1:$port/health").build()).execute().use { it.code == 200 }
            }.getOrDefault(false)
            if (ok) return@withContext proc
            delay(300)
        }
        stopProc(proc)
        throw HearthException("ondevice_start", "端侧模型启动超时", 0)
    }

    private fun stopProc(p: Proc) {
        runCatching { p.process.destroy() }
        runCatching { if (!p.process.waitFor(2, TimeUnit.SECONDS)) p.process.destroyForcibly() }
    }

    private fun startIdleWatch() {
        if (idleJob?.isActive == true) return
        idleJob = scope.launch {
            while (isActive) {
                delay(30_000)
                val now = System.currentTimeMillis()
                mutex.withLock {
                    chat?.let { if (!it.alive() || now - it.lastUsed > IDLE_MS) { stopProc(it); chat = null; _status.value = ServerStatus.Stopped } }
                }
                embedMutex.withLock {
                    embedder?.let { if (!it.alive() || now - it.lastUsed > IDLE_MS) { stopProc(it); embedder = null } }
                }
                if (chat == null && embedder == null) {
                    LocalLlmService.stop(context)
                    Log.i(TAG, "端侧模型空闲，已释放内存")
                    break
                }
            }
        }
    }

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private fun randomKey(): String {
        val b = ByteArray(24)
        SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "LocalLlmServer"
        private const val IDLE_MS = 10 * 60_000L
        private const val START_TIMEOUT_MS = 180_000L
        private val JSON = "application/json".toMediaType()

        fun normalize(v: FloatArray): FloatArray {
            var s = 0.0
            for (x in v) s += x * x
            val n = sqrt(s).toFloat().takeIf { it > 0f } ?: return v
            for (i in v.indices) v[i] /= n
            return v
        }
    }
}
