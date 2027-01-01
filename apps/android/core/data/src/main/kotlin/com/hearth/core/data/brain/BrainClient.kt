package com.hearth.core.data.brain

import com.hearth.core.data.agent.CloudModelStore
import com.hearth.core.data.agent.DeviceAgent
import com.hearth.core.data.ondevice.BRAIN_CLOUD
import com.hearth.core.data.ondevice.LocalLlmServer
import com.hearth.core.data.ondevice.ModelPackStore
import com.hearth.core.data.ondevice.MODEL_PACKS
import com.hearth.core.data.ondevice.OnDevicePrefs
import com.hearth.core.data.signals.PrivacyGuard
import com.hearth.core.model.HearthException
import com.hearth.core.network.EgressGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * 大脑的统一入口（ODA M3）：本机千问 3.5（2B / 4B）或你配置的云端模型，调用方不关心是哪个。
 * 对话（LocalAgent）、抽取、复盘、决策备忘、看图批处理、后台任务都走这里，所以"换大脑"只改一处。
 *
 * 云端大脑的隐私规则：出网前文字过 PrivacyGuard 打码；调用方负责只放 family 级以下的资料（private 永不出手机）。
 */
@Singleton
class BrainClient @Inject constructor(
    private val prefs: OnDevicePrefs,
    private val server: LocalLlmServer,
    private val cloud: CloudModelStore,
    private val packs: ModelPackStore,
    private val device: Provider<DeviceAgent>,
    private val power: PowerGuard,
) {
    data class Brain(val baseUrl: String, val model: String, val key: String, val label: String, val cloud: Boolean)

    /** 不启动模型，只判断当前大脑是否可用（后台任务先问一句再决定要不要干）。 */
    suspend fun available(): Boolean {
        val s = prefs.current()
        if (s.brain == BRAIN_CLOUD) return cloud.current().usable
        val pack = MODEL_PACKS.firstOrNull { it.id == s.chatPack } ?: return false
        return server.supported && packs.state.value.ready(pack)
    }

    suspend fun brain(forceCloud: Boolean = false): Brain {
        val s = prefs.current()
        if (forceCloud || s.brain == BRAIN_CLOUD) {
            val cfg = cloud.current()
            if (!cfg.usable) throw HearthException("cloud_not_configured", "大脑选了云端模型，但还没配置：设置 → 大脑与模型 → 云端模型")
            val key = cloud.apiKey() ?: throw HearthException("cloud_key", "云端模型的 Key 读取失败，请重新填写")
            EgressGuard.allow(EgressGuard.hostOf(cfg.baseUrl))
            return Brain(cfg.baseUrl, cfg.model, key, cfg.model, cloud = true)
        }
        val ep = server.ensureChat(s.chatPack)
        return Brain(ep.baseUrl, ep.packId, ep.apiKey, ep.packId, cloud = false)
    }

    /**
     * 一次性补全（无工具、无检索）。background = 后台任务：设备过热、低内存、没电时直接拒绝，推迟到条件好时再做。
     * 带 images 时走多模态（本机 2B 看图约 20 秒，所以只用于你明确交给它的图和攒批）。
     */
    suspend fun complete(
        system: String,
        user: String,
        maxTokens: Int = 400,
        images: List<String> = emptyList(),
        background: Boolean = false,
        timeoutMs: Long = 120_000,
        forceCloud: Boolean = false,
        /** 这次调用的云端模型（讨论模式让几位用不同模型）；只在百炼 / Token Plan 上换 */
        model: String? = null,
        /** 这次调用会带上私密资料（日记、短信原文等）：云端大脑且主人没允许时拒绝 */
        privateData: Boolean = false,
    ): String = withContext(Dispatchers.IO) {
        if (privateData && !privateAllowed(forceCloud)) throw HearthException("private_local_only", "私密资料不发给云端（设置里可允许，出网前会打码）")
        // 电量 / 过热只约束本机模型（它烧的是这台手机的算力）；云端大脑不受限（D3）。先判断再拉起本机模型，免得没电时白启动
        if (background && !backgroundOk(forceCloud)) throw HearthException("power", "设备过热或电量低，推迟到条件好时再做")
        val b = brain(forceCloud).let { if (model != null && it.cloud && searchCapable(it.baseUrl)) it.copy(model = model, label = model) else it }
        // 出云打码（X4 / D3）：系统提示里也常带资料，一起处理；结果里的记号换回原文
        val cm = PrivacyGuard.CloudMask()
        val text = if (b.cloud) PrivacyGuard.forCloud(user, cm) else user
        val sys = if (b.cloud) PrivacyGuard.forCloud(system, cm) else system
        val messages = mutableListOf<JsonObject>()
        messages += buildJsonObject { put("role", "system"); put("content", sys) }
        messages += if (images.isEmpty()) buildJsonObject { put("role", "user"); put("content", text) } else buildJsonObject {
            put("role", "user")
            put(
                "content",
                JsonArray(
                    listOf(buildJsonObject { put("type", "text"); put("text", text) }) + images.map { b64 ->
                        buildJsonObject {
                            put("type", "image_url")
                            put("image_url", buildJsonObject { put("url", "data:image/jpeg;base64,$b64") })
                        }
                    },
                ),
            )
        }
        val out = StringBuilder()
        withTimeout(timeoutMs) {
            if (!b.cloud) server.touch()
            device.get().streamStep(b.baseUrl, b.model, b.key, messages, null, maxTokens) { out.append(it) }
        }
        cm.unmask(out.toString().trim())
    }

    /**
     * 联网搜索：只把这一句搜索词（先打码）发给云端千问，开 enable_search 强制搜索，让它整理成要点 + 来源网址。
     * 主人的对话、资料都不随搜索词出去——本机大脑时也能用。只支持阿里云百炼（别家接口不认 enable_search，
     * 会拿记忆硬答，宁可说做不到）。实测（20261029，Token Plan / qwen3.8-flash）：一次 10~20 秒。
     */
    suspend fun webSearch(query: String, timeoutMs: Long = 60_000): String = withContext(Dispatchers.IO) {
        val cfg = cloud.current()
        if (!cfg.usable) throw HearthException("cloud_not_configured", "联网搜索要用云端模型：设置 → 大脑与模型 → 云端模型")
        if (!searchCapable(cfg.baseUrl)) throw HearthException("search_unsupported", "现在配的云端模型不支持联网搜索（需要阿里云百炼 / 千问）")
        val b = brain(forceCloud = true)
        // 不告诉今天几号，模型会把「2026年10月31日」当成一年后、说查不到（真机 20261030）
        // 只给日期还不够（实测 8 次里 4 次仍说「一年后查不到」）；再说明今年的内容就是最新的：8 次里 7 次正常
        val today = java.time.LocalDate.now().let {
            "今天是 $it 星期" + "一二三四五六日"[it.dayOfWeek.value - 1] + "。现在的日期以这句为准，搜索结果里 ${it.year} 年的内容就是最新的，不是未来。"
        }
        val messages = listOf(
            buildJsonObject { put("role", "system"); put("content", today + SEARCH_SYSTEM) },
            buildJsonObject { put("role", "user"); put("content", query) },
        )
        val out = StringBuilder()
        withTimeout(timeoutMs) {
            device.get().streamStep(b.baseUrl, b.model, b.key, messages, null, 900, extra = SEARCH_EXTRA) { out.append(it) }
        }
        out.toString().trim()
    }

    /** 让模型只输出 JSON 并宽松解析（取第一个 { 到最后一个 }）。解析不了返回 null，调用方走规则兜底。 */
    suspend fun completeJson(system: String, user: String, maxTokens: Int = 500, background: Boolean = false, privateData: Boolean = false): JsonObject? {
        val raw = complete("$system\n只输出一个 JSON 对象，不要解释，不要代码块标记。", user, maxTokens, background = background, privateData = privateData)
        val a = raw.indexOf('{')
        val z = raw.lastIndexOf('}')
        if (a < 0 || z <= a) return null
        return runCatching { kotlinx.serialization.json.Json.parseToJsonElement(raw.substring(a, z + 1)) as? JsonObject }.getOrNull()
    }

    fun answerBudget(): Int = power.maxAnswerTokens()

    /** 后台任务现在能不能用大脑：云端随时可以；本机模型要不过热、不低内存、充电中或电量 ≥ 50%。 */
    suspend fun backgroundOk(forceCloud: Boolean = false): Boolean =
        BackgroundPolicy.ok(cloud = forceCloud || isCloud(), powerOk = power.backgroundInferenceOk(), charging = true, heavy = false)

    /**
     * 重的后台任务（抽取一批、提炼记忆）：本机模型还要求在充电（原来由调度器的「充电 + 空闲」约束保证，
     * 那个约束对云端大脑也生效，导致云端模式下这两件事几乎不跑——D3）。
     */
    suspend fun heavyBackgroundOk(): Boolean =
        BackgroundPolicy.ok(cloud = isCloud(), powerOk = power.backgroundInferenceOk(), charging = power.charging(), heavy = true)

    /** 当前大脑是否能看私密资料：本机大脑永远可以；云端要主人允许。 */
    suspend fun privateAllowed(forceCloud: Boolean = false): Boolean {
        val s = prefs.current()
        val cloud = forceCloud || s.brain == BRAIN_CLOUD
        return !cloud || s.cloudPrivate
    }

    /** 检索时允许的最高敏感级别（与 privateAllowed 一致）。 */
    suspend fun maxSensitivity(): String = if (privateAllowed()) "private" else "family"

    suspend fun isCloud(): Boolean = prefs.current().brain == BRAIN_CLOUD

    companion object {
        /** 阿里云百炼（含 Token Plan、DashScope 兼容模式）才认 enable_search */
        fun searchCapable(baseUrl: String): Boolean = Regex("aliyuncs\\.com|dashscope", RegexOption.IGNORE_CASE).containsMatchIn(baseUrl)

        // enable_source（返回来源列表）实测一次要 2 分钟，不开；来源网址让模型写在正文里
        private val SEARCH_EXTRA = buildJsonObject {
            put("enable_search", true)
            put("search_options", buildJsonObject { put("forced_search", true); put("search_strategy", "turbo") })
        }
        private const val SEARCH_SYSTEM =
            "你是联网搜索助手。只根据这次联网搜索到的内容回答，不要凭记忆补充，也不要用历史规律、往年同期去估算；搜索结果里没有的数字就说没查到。" +
                "先用一句话给结论，再列 2~5 条要点，前后不能矛盾；数字、日期、价格照原样写。" +
                "出处只写搜索结果里出现的网站名或网址，写在最后一行「来源：」后面；没有就不写，不要编来源。"
    }
}

@Suppress("unused")
private val keepImports = JsonPrimitive("")
