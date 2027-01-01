package com.hearth.core.data.agent

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.hearth.core.model.HearthException
import com.hearth.core.network.DeviceUsageBody
import com.hearth.core.network.HearthApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 手机直连云端的用量记账（docs/shengji/UPGRADE_REQUIREMENTS.md C-5）。
 *
 * 直连不经过家里的模型网关，为不让预算失控：
 * 1. 每轮直连把 token 用量记到本机（DataStore，最多 [MAX_PENDING] 条）；
 * 2. 家里可达时批量上报 POST /api/v1/usage/device，并入全家的月度预算与出网审计；
 * 3. 上报响应带预算状态，[exceeded] 为 true 时 DeviceModelRouter 会把直连降级到端侧模型。
 *
 * 上报的记录不含对话内容，只有 token 数、模型名与打码条数。
 */
@Serializable
data class DeviceUsageEntry(
    val provider: String,
    val model: String,
    val tokensIn: Long,
    val tokensOut: Long,
    val calls: Int = 1,
    val redacted: Int = 0,
    val at: String,
)

data class DeviceBudgetState(
    /** 主人设置的月度 token 预算；null 不设上限 */
    val tokens: Long?,
    val used: Long,
    val exceeded: Boolean,
)

@Singleton
class DeviceUsageReporter @Inject constructor(
    private val store: DataStore<Preferences>,
    private val api: HearthApi,
    private val json: Json,
) {
    val budget: Flow<DeviceBudgetState?> = store.data.map { p ->
        val tokens = p[BUDGET_TOKENS]
        val used = p[BUDGET_USED] ?: 0L
        if (tokens == null && p[BUDGET_EXCEEDED] == null) null
        else DeviceBudgetState(tokens = tokens, used = used, exceeded = p[BUDGET_EXCEEDED] ?: false)
    }

    /** 直连前检查：预算已知且超支时应降级到端侧模型。 */
    suspend fun exceeded(): Boolean = store.data.first()[BUDGET_EXCEEDED] ?: false

    suspend fun record(entry: DeviceUsageEntry) = store.edit { p ->
        val pending = decode(p[PENDING]) + entry
        p[PENDING] = encode(pending.takeLast(MAX_PENDING))
    }

    /** 家里可达时由调用方触发：把攒下的用量批量上报，并根据响应更新预算状态。 */
    suspend fun flush(): Result<Unit> {
        val pending = decode(store.data.first()[PENDING])
        return try {
            var last: com.hearth.core.network.DeviceUsageResponse? = null
            for (chunk in pending.chunked(REPORT_BATCH)) {
                val body = DeviceUsageBody(
                    provider = chunk.first().provider,
                    model = chunk.last().model,
                    tokensIn = chunk.sumOf { it.tokensIn },
                    tokensOut = chunk.sumOf { it.tokensOut },
                    calls = chunk.sumOf { it.calls },
                    redacted = chunk.sumOf { it.redacted },
                    at = chunk.last().at,
                )
                last = api.reportDeviceUsage(body)
            }
            last?.let { saveBudget(it) }
            // 全部上报成功才清空；失败保留，下次再报
            store.edit { it.remove(PENDING) }
            Result.success(Unit)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e as? HearthException ?: HearthException.network(e))
        }
    }

    private suspend fun saveBudget(res: com.hearth.core.network.DeviceUsageResponse) = store.edit { p ->
        p[BUDGET_TOKENS] = res.budget.tokens ?: -1L
        p[BUDGET_USED] = res.budget.used
        p[BUDGET_EXCEEDED] = res.budget.exceeded
    }

    private fun decode(raw: String?): List<DeviceUsageEntry> =
        raw?.let { runCatching { json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(DeviceUsageEntry.serializer()), it) }.getOrNull() } ?: emptyList()

    private fun encode(entries: List<DeviceUsageEntry>): String =
        json.encodeToString(kotlinx.serialization.builtins.ListSerializer(DeviceUsageEntry.serializer()), entries)

    companion object {
        /** 纯函数：预算判定。used >= tokens 且 tokens 已配置（非 null 且 > 0）即超支，应降级端侧。 */
        fun isExceeded(budgetTokens: Long?, used: Long): Boolean =
            budgetTokens != null && budgetTokens > 0 && used >= budgetTokens

        /** 本机最多攒这么多条；超出丢最旧的（极端离线场景下的上限） */
        private const val MAX_PENDING = 100
        private const val REPORT_BATCH = 20
        private val PENDING = stringPreferencesKey("device_usage_pending")
        private val BUDGET_TOKENS = longPreferencesKey("device_usage_budget_tokens")
        private val BUDGET_USED = longPreferencesKey("device_usage_budget_used")
        private val BUDGET_EXCEEDED = booleanPreferencesKey("device_usage_budget_exceeded")
    }
}
