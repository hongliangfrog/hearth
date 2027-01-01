package com.hearth.core.data.endpoint

/*
 * 端点切换（docs/R05_PLAN.md W11.1，任务 17.1 / 17.2）。
 *
 * 职责：探一下两个端点在不在 → 交给纯函数 route() 判 → 判过了才把 ConnectionHolder 指向它。
 * 网络层的 ConnectionInterceptor 每次请求都读 holder，所以「按轮切换」就是改 holder，
 * 不需要重建 Retrofit（这一点是本项目现成的事实，见 core/network/Interceptors.kt）。
 *
 * 探测只发两个 GET：家里打 /api/v1/me（有 HTTP 响应就算活着），本机打 127.0.0.1:8700/healthz。
 * 探测客户端自己 new 一个 OkHttpClient，因为共享客户端带 ConnectionInterceptor，
 * 会把探测地址改写成「当前」端点，探不到真实结果。
 */

import com.hearth.core.network.ConnectionHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** 顶栏与设置页要看的：现在用哪个端点、上一次是不是被挡了。 */
data class EndpointStatus(
    /** 当前实际在用的端点（null = 还没切成功） */
    val kind: EndpointKind? = null,
    val label: String = "",
    val homeReachable: Boolean = false,
    val localReachable: Boolean = false,
    /** 被挡时给主人看的原因，通了就清空 */
    val blockedReason: String? = null,
    val pref: RunLocation = RunLocation.Auto,
    /** 当前这个端点处理时会不会把内容送到云端模型（顶栏与提示要用） */
    val sendsToCloud: Boolean = false,
) {
    /** 顶栏文案：没切成功就显示「去哪儿都不通」。 */
    val chipLabel: String get() = if (kind == null) "未连接" else label
}

@Singleton
class EndpointSwitch @Inject constructor(
    private val store: EndpointStore,
    private val holder: ConnectionHolder,
    private val json: Json,
) {
    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    private val _status = MutableStateFlow(EndpointStatus())
    val status: StateFlow<EndpointStatus> = _status.asStateFlow()

    /**
     * 按轮决定用哪个端点并切好连接。返回 Blocked 时**不改 holder**，
     * 调用方（对话页 / 工具执行）必须把 reason 原样给主人看，不能换个端点重试。
     */
    suspend fun applyForTurn(needsHouseholdData: Boolean = true): RouteResult {
        val config = store.config()
        // 可达 = 地址有、令牌有、探测通过。缺任何一样都不算「能去」，
        // 免得判过了才在切连接时才发现没令牌。
        val homeOk = config.home?.let { probeReady(it) } == true
        val localOk = config.local?.let { probeReady(it) } == true
        // 家里的模型出不出网，只有家活着的时候才去问；问不到就不动上次的结论
        if (homeOk && config.home != null) store.setHomeSendsToCloud(modelsReachCloud(config.home))
        val fresh = store.config()
        val home = fresh.home
        val input = RouteInput(
            pref = fresh.pref,
            cloudForHouseholdData = fresh.cloudForHouseholdData,
            homeReachable = homeOk,
            localReachable = localOk,
            needsHouseholdData = needsHouseholdData,
            homeSendsToCloud = home?.sendsToCloud ?: true,
            localSendsToCloud = true,
        )
        val result = route(input)
        _status.update {
            it.copy(
                homeReachable = input.homeReachable,
                localReachable = input.localReachable,
                pref = fresh.pref,
                kind = (result as? RouteResult.Use)?.kind,
                label = (result as? RouteResult.Use)?.kind?.let { k -> fresh.of(k)?.label ?: "" } ?: "",
                blockedReason = (result as? RouteResult.Blocked)?.reason,
                sendsToCloud = (result as? RouteResult.Use)?.kind?.let { k -> fresh.of(k)?.sendsToCloud } == true,
            )
        }
        when (result) {
            is RouteResult.Use -> {
                val endpoint = fresh.of(result.kind) ?: return RouteResult.Blocked(NO_CONFIGURED)
                val token = store.token(endpoint.id) ?: return RouteResult.Blocked(NO_TOKEN)
                withContext(Dispatchers.IO) { holder.set(endpoint.baseUrl, token) }
            }

            is RouteResult.Blocked -> Unit
        }
        return result
    }

    /** 设置页与顶栏用：重新探一次并切好，然后返回状态。 */
    suspend fun refresh(needsHouseholdData: Boolean = true): EndpointStatus {
        applyForTurn(needsHouseholdData)
        return _status.value
    }

    /** 主人换了档位后马上让顶栏跟上。 */
    suspend fun setRunLocation(pref: RunLocation) {
        store.setRunLocation(pref)
        _status.update { it.copy(pref = pref) }
    }

    suspend fun setCloudConsent(agree: Boolean) = store.setCloudConsent(agree)

    /** 配好本机端点（Termux 里的 Phone_Core 起来之后调用）。 */
    suspend fun saveLocal(baseUrl: String, token: String) {
        store.save(Endpoint("local", EndpointKind.Local, baseUrl, "local", sendsToCloud = true), token)
    }

    /** 令牌在不在 + 探测过不过。 */
    private suspend fun probeReady(endpoint: Endpoint): Boolean =
        endpoint.usable && store.token(endpoint.id) != null && probe(endpoint)

    private suspend fun probe(endpoint: Endpoint): Boolean = withContext(Dispatchers.IO) {
        val url = endpoint.baseUrl.trimEnd('/') + if (endpoint.kind == EndpointKind.Home) "/api/v1/me" else "/healthz"
        val request = Request.Builder().url(url).apply {
            val token = store.token(endpoint.id)
            if (!token.isNullOrEmpty()) header("Authorization", "Bearer $token")
        }.build()
        runCatching {
            // 家里返 401 也算活着（地址对、服务在跑），本机端点则要求 2xx
            probeClient.newCall(request).execute().use { res ->
                if (endpoint.kind == EndpointKind.Home) res.code != 401 && res.isSuccessful else res.isSuccessful
            }
        }.getOrDefault(false)
    }

    /** 家里的模型清单里有没有会出网的（诊断接口的 models[].effectiveZone == "cloud"）。 */
    private suspend fun modelsReachCloud(home: Endpoint): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(home.baseUrl.trimEnd('/') + "/api/v1/diagnostics")
            .apply { store.token(home.id)?.let { header("Authorization", "Bearer $it") } }
            .build()
        runCatching {
            probeClient.newCall(request).execute().use { res ->
                if (!res.isSuccessful) return@use true
                val body = json.parseToJsonElement(res.body?.string() ?: "").jsonObject
                val models = body["models"]?.jsonArray ?: return@use true
                // 拿不到 models 就当会出网：未知时不放行家庭数据（需求 17.4）
                models.any { (it.jsonObject["effectiveZone"] ?: it.jsonObject["zone"])?.jsonPrimitive?.contentOrNull == "cloud" }
            }
        }.getOrDefault(true)
    }

    private companion object {
        const val NO_CONFIGURED = "这个端点还没配对，请在设置里填写服务器地址或重新配对"
        const val NO_TOKEN = "这个端点没有可用令牌，需要重新配对"
    }
}
