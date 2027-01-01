package com.hearth.core.data.local

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import com.hearth.core.model.Reminder
import com.hearth.core.model.ReminderStatus
import com.hearth.core.model.Repeat
import kotlinx.coroutines.flow.Flow

/**
 * 本机提醒缓存：用于离线查看和本机闹钟提醒。只缓存提醒，不缓存对话和记忆。
 */
@Entity(tableName = "reminder")
data class ReminderEntity(
    @PrimaryKey val id: String,
    val title: String,
    val note: String?,
    val dueAt: String,
    val repeat: String,
    val status: String,
    val updatedAt: String,
)

fun ReminderEntity.toModel() = Reminder(
    id = id,
    title = title,
    note = note,
    dueAt = dueAt,
    repeat = runCatching { Repeat.valueOf(repeat) }.getOrDefault(Repeat.None),
    status = runCatching { ReminderStatus.valueOf(status) }.getOrDefault(ReminderStatus.Active),
    updatedAt = updatedAt,
)

fun Reminder.toEntity() = ReminderEntity(id, title, note, dueAt, repeat.name, status.name, updatedAt)

/** 使用抽象类而不是接口：带实现的 @Transaction 方法在抽象类中由 Room 可靠地包裹事务。 */
@Dao
abstract class ReminderDao {
    @Query("SELECT * FROM reminder ORDER BY dueAt")
    abstract fun observeAll(): Flow<List<ReminderEntity>>

    @Query("SELECT * FROM reminder WHERE status = 'Active' ORDER BY dueAt")
    abstract suspend fun active(): List<ReminderEntity>

    @Upsert
    abstract suspend fun upsert(items: List<ReminderEntity>)

    @Query("DELETE FROM reminder")
    abstract suspend fun clear()

    /** 用服务端的完整列表替换本地缓存。 */
    @Transaction
    open suspend fun replaceAll(items: List<ReminderEntity>) {
        clear()
        upsert(items)
    }
}

@Database(entities = [ReminderEntity::class, SignalEntity::class, OfflineOpEntity::class], version = 3, exportSchema = true)
abstract class HearthDatabase : RoomDatabase() {
    abstract fun reminders(): ReminderDao
    abstract fun signals(): SignalDao
    abstract fun offlineOps(): OfflineOpDao
}
