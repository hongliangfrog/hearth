package com.hearth.core.data.agent

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.hearth.core.data.security.TokenCipher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 手机端直连的云端模型（docs/AGENT_RUNTIMES.md 第 4 章）：任何 OpenAI 兼容的 chat/completions 接口。
 * API Key 用手机安全芯片中的密钥加密后保存，不上传到 Hearth，也不出现在日志里。
 */
data class CloudModelConfig(
    val enabled: Boolean = false,
    /** 例如 https://api.deepseek.com/v1 */
    val baseUrl: String = "",
    val model: String = "",
    /** 提供方名称（写入出网记录），例如 deepseek */
    val provider: String = "",
    val hasKey: Boolean = false,
) {
    val usable: Boolean get() = enabled && baseUrl.isNotBlank() && model.isNotBlank() && hasKey
}

/** 常见提供方的预设，用户选一个再填 Key 即可。 */
data class CloudPreset(val id: String, val label: String, val baseUrl: String, val model: String)

val CLOUD_PRESETS = listOf(
    CloudPreset("deepseek", "DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
    CloudPreset("qwen", "通义千问", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus"),
    CloudPreset("moonshot", "Kimi", "https://api.moonshot.cn/v1", "kimi-latest"),
    CloudPreset("zhipu", "智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", "glm-4-plus"),
)

@Singleton
class CloudModelStore @Inject constructor(
    private val store: DataStore<Preferences>,
    private val cipher: TokenCipher,
    private val json: kotlinx.serialization.json.Json,
    /** 出厂默认（打开即用）：没有保存过任何配置时用千问直连 */
    private val defaults: DefaultCloudModel,
) {
    val config: Flow<CloudModelConfig> = store.data.map { p ->
        // 从未配置过：用出厂默认（内置千问），让 App 打开即可用
        if (p[BASE_URL] == null && p[MODEL] == null) return@map defaults.config
        CloudModelConfig(
            enabled = p[ENABLED] ?: false,
            baseUrl = p[BASE_URL].orEmpty(),
            model = p[MODEL].orEmpty(),
            provider = p[PROVIDER].orEmpty(),
            hasKey = p[KEY] != null || defaults.apiKey != null,
        )
    }

    suspend fun current(): CloudModelConfig = config.first()

    /** 解密后的 API Key，只在发请求时取用；未配置过时用出厂默认 Key。 */
    suspend fun apiKey(): String? =
        store.data.first()[KEY]?.let(cipher::decrypt) ?: defaults.apiKey

    suspend fun save(baseUrl: String, model: String, provider: String, apiKey: String?) = store.edit {
        it[BASE_URL] = baseUrl.trim().trimEnd('/')
        it[MODEL] = model.trim()
        it[PROVIDER] = provider.trim()
        // 空 Key 表示保持不变
        if (!apiKey.isNullOrBlank()) it[KEY] = cipher.encrypt(apiKey.trim())
    }

    suspend fun setEnabled(value: Boolean) = store.edit { it[ENABLED] = value }

    /**
     * 连接测试（docs/shengji/UPGRADE_REQUIREMENTS.md C-1）。
     *
     * 填了模型名就真发一次对话（`max_tokens` 给到最小），而不是只拉 `/models`：后者只能证明
     * 地址与 Key 可达，证明不了「账号还有没有钱、这个模型名用不用得了」。百炼欠费时
     * `/models` 照样回 200，主人点「测试连接」看到「成功」，转头聊天却挂——问题被推得更远。
     * 代价：点一次测试多烧几个 token。没填模型名才退回列清单。返回人话结果，不抛异常。
     */
    suspend fun test(baseUrl: String, apiKey: String?, model: String? = null): String {
        val url = baseUrl.trim().trimEnd('/')
        if (!url.startsWith("https://") && !url.startsWith("http://")) return "地址需要以 http(s):// 开头"
        val key = apiKey?.trim()?.takeIf { it.isNotEmpty() } ?: this.apiKey()
        if (key.isNullOrBlank()) return "请先填写 API Key"
        val want = model?.trim()?.takeIf { it.isNotEmpty() }
        val client = OkHttpClient.Builder()
            .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val body = want?.let {
            buildJsonObject {
                put("model", it)
                put("max_tokens", 8)
                put(
                    "messages",
                    buildJsonArray { addJsonObject { put("role", "user"); put("content", "你好") } },
                )
            }.let { o -> json.encodeToString(JsonObject.serializer(), o).toRequestBody("application/json".toMediaType()) }
        }
        return withContext(Dispatchers.IO) {
            // 同步 execute() 必须在 IO 线程：调用方（ViewModel）跑在主线程上，直接发会撞
            // NetworkOnMainThreadException（它没有 message，会被当成“没原因的失败”，见 W13.8）
            try {
                client.newCall(
                    okhttp3.Request.Builder()
                        .url(if (want != null) "$url/chat/completions" else "$url/models")
                        .header("Authorization", "Bearer $key")
                        .apply { if (body != null) post(body) }
                        .build(),
                ).execute().use { res ->
                    val raw = runCatching { res.body?.string() }.getOrNull().orEmpty()
                    when {
                        res.isSuccessful && want != null -> "连接成功，$want 可以对话"
                        res.isSuccessful -> {
                            val names = runCatching { json.decodeFromString(ModelListBody.serializer(), raw) }.getOrNull()
                                ?.data
                                ?.map { it.id }
                            if (names.isNullOrEmpty()) "连接成功，但没有返回模型列表（填上模型名可以验能不能真对话）"
                            else "连接成功。可用模型（前 5）：${names.take(5).joinToString()}"
                        }
                        else -> CloudErrors.message(res.code, CloudErrors.detail(raw), want)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: java.io.IOException) {
                "连不上：${e.message?.take(80) ?: "网络错误"}"
            }
        }
    }

    suspend fun clear() = store.edit {
        it.remove(ENABLED)
        it.remove(BASE_URL)
        it.remove(MODEL)
        it.remove(PROVIDER)
        it.remove(KEY)
    }

    private companion object {
        val ENABLED = booleanPreferencesKey("cloud_enabled")
        val BASE_URL = stringPreferencesKey("cloud_base_url")
        val MODEL = stringPreferencesKey("cloud_model")
        val PROVIDER = stringPreferencesKey("cloud_provider")
        val KEY = stringPreferencesKey("cloud_key_enc")
    }
}

/** /models 响应（OpenAI 兼容）。 */
@kotlinx.serialization.Serializable
data class ModelListBody(val data: List<ModelRef> = emptyList()) {
    @kotlinx.serialization.Serializable
    data class ModelRef(val id: String)
}
