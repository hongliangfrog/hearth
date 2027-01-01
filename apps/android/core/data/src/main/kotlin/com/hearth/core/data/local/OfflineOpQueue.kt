package com.hearth.core.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

/**
 * 离线待同步操作队列（docs/shengji/UPGRADE_REQUIREMENTS.md D-3b）：
 * 主机不可达时，端侧/本机只解析、只排队，不执行任何写操作；联网后在 SyncWorker
 * 里经 POST /api/v1/sync/queue 回放，写操作照常经过家里的授权与审计。
 *
 * clientOpId 用 UUID：服务端按它幂等，同一操作重放不会执行第二次。
 */
@Entity(tableName = "offline_op")
data class OfflineOpEntity(
    @PrimaryKey val clientOpId: String,
    /** reminder / capture / signals（与服务端 sync/queue 的 kind 一致） */
    val kind: String,
    /** payload 的 JSON 字符串，与服务端各 kind 的入参一致 */
    val payloadJson: String,
    /** 操作发生时间（离线期间的真实时间），回放时原样带给服务端 */
    val occurredAt: String,
    val attempts: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
)

@Dao
interface OfflineOpDao {
    /** clientOpId 相同的重复入队（重试路径）只保留第一次。 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun enqueue(item: OfflineOpEntity)

    @Query("SELECT * FROM offline_op ORDER BY createdAt LIMIT :limit")
    suspend fun batch(limit: Int): List<OfflineOpEntity>

    @Query("DELETE FROM offline_op WHERE clientOpId IN (:ids)")
    suspend fun delete(ids: List<String>)

    @Query("UPDATE offline_op SET attempts = attempts + 1 WHERE clientOpId IN (:ids)")
    suspend fun bumpAttempts(ids: List<String>)

    /** 反复失败的操作丢弃（例如输入格式非法，重试也不会成功），避免阻塞队列。 */
    @Query("DELETE FROM offline_op WHERE attempts >= :max")
    suspend fun dropPoisoned(max: Int)

    @Query("SELECT COUNT(*) FROM offline_op")
    suspend fun count(): Int
}
