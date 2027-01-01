package com.hearth.core.signals.device

import com.hearth.core.data.repository.StewardRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 手机敏感能力使用审计（需求 23.7）：通话记录、位置、读屏、截屏、短信、麦克风……每次使用记一条，
 * 批量上报到家里（POST /api/v1/device/usage），在“出网与使用记录”页可查。上报失败的留到下次。
 */
@Singleton
class DeviceUsageLog @Inject constructor(private val repo: StewardRepository) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val pending = ArrayDeque<UsageEntry>()

    data class UsageEntry(val capability: String, val reason: String?, val actor: String, val at: String)

    fun record(capability: String, reason: String?, actor: String = "steward") {
        scope.launch {
            lock.withLock {
                pending.addLast(UsageEntry(capability, reason?.take(200), actor, Instant.now().toString()))
                while (pending.size > 500) pending.removeFirst()
            }
            flush()
        }
    }

    suspend fun flush() {
        val batch = lock.withLock { pending.toList().also { pending.clear() } }
        if (batch.isEmpty()) return
        repo.reportUsage(batch.map { com.hearth.core.network.DeviceUsageItem(it.capability, it.reason, it.actor, it.at) })
            .onFailure { lock.withLock { batch.asReversed().forEach { pending.addFirst(it) } } }
    }
}
