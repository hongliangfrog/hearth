package com.hearth.core.data.brain

import android.content.ContentValues
import com.hearth.core.data.security.SecureDbFactory
import com.hearth.core.data.security.SecureOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import net.zetetic.database.sqlcipher.SQLiteDatabase
import javax.inject.Inject
import javax.inject.Singleton

/*
 * 管家的通用记录库（ODA_TODO_V2 M2-4 统一上下文的结构化部分，M5 全部对象）。
 *
 * 一张表存所有「管家做出来的东西」，按 kind 区分，新能力加 kind、不加表：
 *   matter 事务 ｜ goal 目标 ｜ plan 计划 ｜ decision 决策备忘 ｜ review 复盘 ｜ insight 洞察与建议
 *   pending 待你确认 ｜ fact 档案事实 ｜ txn 收支流水 ｜ audit 审计 ｜ feedback 有用/没用反馈
 *   push 已推送 ｜ task 后台交代的事 ｜ trait 管家对你的了解 ｜ queue 待处理队列 ｜ briefing 最新简报
 * 页面由 LocalBackend 从这里读出来渲染。加密存储（SQLCipher），见 SecureDb。
 */
data class Rec(
    val id: String,
    val kind: String,
    val status: String = "open",
    val title: String,
    val body: String = "",
    /** 相关时间：事务截止、收支发生、计划里程碑等 */
    val dueMillis: Long? = null,
    val amountCents: Long? = null,
    /** sms / notification / screen / journal / chat / agent / import / mail / album / file / owner */
    val source: String = "agent",
    /** 出处：来源条目 id 或一小段原文，界面上「点开看来源」用 */
    val sourceRef: String? = null,
    /** 去重键：同 kind 下相同的只留一条 */
    val dedupe: String? = null,
    val data: JsonObject = JsonObject(emptyMap()),
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
) {
    fun s(key: String): String? = (data[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    fun l(key: String): Long? = (data[key] as? JsonPrimitive)?.longOrNull
    fun arr(key: String): JsonArray = data[key] as? JsonArray ?: JsonArray(emptyList())
    fun withData(vararg kv: Pair<String, JsonElement>): Rec = copy(data = JsonObject(data + kv), updatedAt = System.currentTimeMillis())
}

fun jstr(v: String?): JsonElement = if (v == null) JsonNull else JsonPrimitive(v)
fun jnum(v: Number?): JsonElement = if (v == null) JsonNull else JsonPrimitive(v)

@Singleton
class LocalRecords @Inject constructor(factory: SecureDbFactory, private val json: Json) {
    private val db = object : SecureOpenHelper(factory, "hearth-r2.db", 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE rec(id TEXT PRIMARY KEY, kind TEXT NOT NULL, status TEXT NOT NULL, title TEXT NOT NULL, body TEXT NOT NULL,
                   due INTEGER, amount INTEGER, source TEXT NOT NULL, source_ref TEXT, dedupe TEXT, data TEXT NOT NULL,
                   created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""",
            )
            db.execSQL("CREATE INDEX rec_kind ON rec(kind, status, due)")
            db.execSQL("CREATE INDEX rec_dedupe ON rec(kind, dedupe)")
            db.execSQL("CREATE INDEX rec_time ON rec(kind, created_at)")
        }
    }

    private fun cv(r: Rec) = ContentValues().apply {
        put("id", r.id); put("kind", r.kind); put("status", r.status); put("title", r.title); put("body", r.body)
        put("due", r.dueMillis); put("amount", r.amountCents); put("source", r.source); put("source_ref", r.sourceRef)
        put("dedupe", r.dedupe); put("data", json.encodeToString(JsonObject.serializer(), r.data))
        put("created_at", r.createdAt); put("updated_at", r.updatedAt)
    }

    private fun read(c: android.database.Cursor) = Rec(
        id = c.getString(0), kind = c.getString(1), status = c.getString(2), title = c.getString(3), body = c.getString(4),
        dueMillis = if (c.isNull(5)) null else c.getLong(5), amountCents = if (c.isNull(6)) null else c.getLong(6),
        source = c.getString(7), sourceRef = c.getString(8), dedupe = c.getString(9),
        data = runCatching { json.parseToJsonElement(c.getString(10)) as JsonObject }.getOrDefault(JsonObject(emptyMap())),
        createdAt = c.getLong(11), updatedAt = c.getLong(12),
    )

    private val cols = "id,kind,status,title,body,due,amount,source,source_ref,dedupe,data,created_at,updated_at"

    /** 写入一条；带 dedupe 的同 kind 已存在则不写，返回 false。 */
    suspend fun put(r: Rec): Boolean = withContext(Dispatchers.IO) {
        val w = db.writableDatabase
        if (r.dedupe != null) {
            val exists = w.rawQuery("SELECT 1 FROM rec WHERE kind=? AND dedupe=? LIMIT 1", arrayOf(r.kind, r.dedupe)).use { it.moveToFirst() }
            if (exists) return@withContext false
        }
        w.insertWithOnConflict("rec", null, cv(r), SQLiteDatabase.CONFLICT_REPLACE)
        true
    }

    suspend fun upsert(r: Rec) {
        withContext(Dispatchers.IO) { db.writableDatabase.insertWithOnConflict("rec", null, cv(r), SQLiteDatabase.CONFLICT_REPLACE) }
    }

    suspend fun get(id: String): Rec? = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery("SELECT $cols FROM rec WHERE id=?", arrayOf(id)).use { if (it.moveToFirst()) read(it) else null }
    }

    suspend fun byDedupe(kind: String, dedupe: String): Rec? = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery("SELECT $cols FROM rec WHERE kind=? AND dedupe=? LIMIT 1", arrayOf(kind, dedupe)).use { if (it.moveToFirst()) read(it) else null }
    }

    suspend fun list(
        kind: String,
        status: String? = null,
        limit: Int = 200,
        sinceCreated: Long? = null,
        dueFrom: Long? = null,
        dueTo: Long? = null,
        order: String = "updated_at DESC",
    ): List<Rec> = withContext(Dispatchers.IO) {
        val where = StringBuilder("kind=?")
        val args = mutableListOf(kind)
        if (status != null) { where.append(" AND status=?"); args += status }
        if (sinceCreated != null) { where.append(" AND created_at>=?"); args += sinceCreated.toString() }
        if (dueFrom != null) { where.append(" AND due>=?"); args += dueFrom.toString() }
        if (dueTo != null) { where.append(" AND due<=?"); args += dueTo.toString() }
        db.readableDatabase.rawQuery("SELECT $cols FROM rec WHERE $where ORDER BY $order LIMIT $limit", args.toTypedArray()).use { c ->
            buildList { while (c.moveToNext()) add(read(c)) }
        }
    }

    suspend fun update(id: String, f: (Rec) -> Rec): Rec? {
        val cur = get(id) ?: return null
        val next = f(cur).copy(updatedAt = System.currentTimeMillis())
        upsert(next)
        return next
    }

    suspend fun delete(id: String) {
        withContext(Dispatchers.IO) { db.writableDatabase.delete("rec", "id=?", arrayOf(id)) }
    }

    suspend fun count(kind: String, status: String? = null, sinceCreated: Long? = null): Int = withContext(Dispatchers.IO) {
        val where = StringBuilder("kind=?")
        val args = mutableListOf(kind)
        if (status != null) { where.append(" AND status=?"); args += status }
        if (sinceCreated != null) { where.append(" AND created_at>=?"); args += sinceCreated.toString() }
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM rec WHERE $where", args.toTypedArray()).use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    /** 清理：某 kind 里早于 olderThan 的删掉（审计、推送记录、wake 等不无限增长）。 */
    suspend fun purge(kind: String, olderThan: Long) {
        withContext(Dispatchers.IO) { db.writableDatabase.delete("rec", "kind=? AND created_at<?", arrayOf(kind, olderThan.toString())) }
    }

    suspend fun clearKind(kind: String) {
        withContext(Dispatchers.IO) { db.writableDatabase.delete("rec", "kind=?", arrayOf(kind)) }
    }

    /** 导出（M7 一键导出）：全部记录的 JSON（行格式与家里副本相同，见 X3Payloads.recRow）。 */
    suspend fun exportAll(): JsonArray = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery("SELECT $cols FROM rec WHERE kind NOT IN ($NOT_EXPORTED) ORDER BY created_at", null).use { c ->
            JsonArray(buildList { while (c.moveToNext()) add(com.hearth.core.data.local.X3Payloads.recRow(read(c))) })
        }
    }

    /** 家里副本（契约 X3）：updatedAt 晚于 cursor 的记录，按 updatedAt 升序。 */
    suspend fun changedSince(cursor: Long, limit: Int): List<Rec> = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery(
            "SELECT $cols FROM rec WHERE kind NOT IN ($NOT_EXPORTED) AND updated_at>? ORDER BY updated_at, id LIMIT $limit", arrayOf(cursor.toString()),
        ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }
    }

    /** 本机现存的全部记录 id（副本据此删除手机上已经删掉的行）。 */
    suspend fun exportedIds(): List<String> = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery("SELECT id FROM rec WHERE kind NOT IN ($NOT_EXPORTED)", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
    }

    /** 记录总数（换机后判断是不是一台空手机）。 */
    suspend fun total(): Int = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM rec WHERE kind NOT IN ($NOT_EXPORTED)", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    private companion object {
        /** 不导出、不进副本的：本机流水（审计、推送记录、待处理队列、上行队列） */
        const val NOT_EXPORTED = "'audit','push','queue','upq'"
    }
}
