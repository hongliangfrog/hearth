package com.hearth.core.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import com.hearth.core.model.RawSignal

/**
 * 待上传的信号（离线队列）。采集到后先落本机，联网时批量上传，服务端按 sourceId 幂等去重。
 * 上传成功即删除，本机不长期保存原文。
 */
@Entity(tableName = "signal_outbox")
data class SignalEntity(
    /** 来源 + 来源内 ID，例如 sms:1234、notif:com.cmb.pb:0:tag:1727400000000 */
    @PrimaryKey val sourceId: String,
    val source: String,
    val sender: String?,
    val title: String?,
    val text: String,
    val receivedAt: String,
    val attempts: Int = 0,
)

fun SignalEntity.toModel() = RawSignal(sourceId, source, sender, title, text, receivedAt)

fun RawSignal.toEntity() = SignalEntity(sourceId, source, sender, title, text, receivedAt)

@Dao
interface SignalDao {
    /** 同一来源 ID 重复采集（例如通知更新）时保留第一次的内容。 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun enqueue(items: List<SignalEntity>)

    @Query("SELECT * FROM signal_outbox ORDER BY receivedAt LIMIT :limit")
    suspend fun batch(limit: Int): List<SignalEntity>

    @Query("DELETE FROM signal_outbox WHERE sourceId IN (:ids)")
    suspend fun delete(ids: List<String>)

    @Query("UPDATE signal_outbox SET attempts = attempts + 1 WHERE sourceId IN (:ids)")
    suspend fun bumpAttempts(ids: List<String>)

    /** 反复失败（例如内容被服务端拒绝）的信号丢弃，避免阻塞队列。 */
    @Query("DELETE FROM signal_outbox WHERE attempts >= :max")
    suspend fun dropPoisoned(max: Int)

    @Query("SELECT COUNT(*) FROM signal_outbox")
    suspend fun count(): Int

    @Query("DELETE FROM signal_outbox")
    suspend fun clear()
}
