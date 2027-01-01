package com.hearth.core.data.sync

import com.hearth.core.data.local.OfflineOpDao
import com.hearth.core.data.local.OfflineOpEntity
import com.hearth.core.model.HearthException
import com.hearth.core.network.HearthApi
import com.hearth.core.network.QueuedOp
import com.hearth.core.network.SyncQueueBody
import com.hearth.core.network.SyncQueueResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 离线待同步操作（docs/shengji/UPGRADE_REQUIREMENTS.md D-3b、D-6）。
 *
 * 主机不可达时，本机把「建提醒 / 随手交代 / 信号」解析成操作先落本机队列；
 * 联网后由 SyncWorker 调 [flush] 回放。服务端按 clientOpId 幂等，写操作照常
 * 经过家里的授权与审计——离线不产生绕过授权的旁路。
 */
@Singleton
class OfflineOps @Inject constructor(
    private val dao: OfflineOpDao,
    private val api: HearthApi,
    private val json: Json,
) {
    /** 排队一条操作。同一条（clientOpId 相同）重复入队只保留第一次。 */
    suspend fun enqueue(kind: String, payload: JsonObject, clientOpId: String, occurredAt: String) {
        dao.enqueue(
            OfflineOpEntity(
                clientOpId = clientOpId,
                kind = kind,
                payloadJson = json.encodeToString(JsonObject.serializer(), payload),
                occurredAt = occurredAt,
            ),
        )
    }

    suspend fun count(): Int = dao.count()

    /**
     * 回放队列：批量交给服务端；成功的删除，网络类失败保留重试，
     * 服务端明确拒绝（4xx，非限流）的计入失败次数，超过 [MAX_ATTEMPTS] 丢弃（毒丸）。
     */
    suspend fun flush(): Result<Int> {
        val batch = dao.batch(BATCH)
        if (batch.isEmpty()) return Result.success(0)
        return try {
            val body = SyncQueueBody(
                batch.map { op ->
                    QueuedOp(
                        clientOpId = op.clientOpId,
                        kind = op.kind,
                        payload = json.parseToJsonElement(op.payloadJson).let {
                            it as? JsonObject ?: JsonObject(emptyMap())
                        },
                    )
                },
            )
            api.replayQueue(body).results.let { results -> Result.success(consume(batch, results)) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val he = e as? HearthException ?: HearthException.network(e)
            // 连不上家里：整批保留，下次再试
            if (he.isNetwork || he.isUnauthorized) Result.failure(he)
            else Result.failure(he)
        }
    }

    /** 按服务端逐条结果处理本批：ok 删除，error 计失败次数并丢弃毒丸。 */
    private suspend fun consume(batch: List<OfflineOpEntity>, results: List<SyncQueueResult>): Int {
        val byId = batch.associateBy { it.clientOpId }
        val ok = results.filter { it.status == "ok" }.mapNotNull { r -> byId[r.clientOpId]?.clientOpId }
        val failed = results.filter { it.status == "error" }.mapNotNull { r -> byId[r.clientOpId]?.clientOpId }
        // 服务端没回结果的操作（理论上不会发生）也计入失败次数
        val missing = batch.map { it.clientOpId } - results.map { it.clientOpId }.toSet()
        if (ok.isNotEmpty()) dao.delete(ok)
        val bump = (failed + missing).distinct()
        if (bump.isNotEmpty()) dao.bumpAttempts(bump)
        dao.dropPoisoned(MAX_ATTEMPTS)
        return ok.size
    }

    private companion object {
        const val BATCH = 100
        const val MAX_ATTEMPTS = 5
    }
}
