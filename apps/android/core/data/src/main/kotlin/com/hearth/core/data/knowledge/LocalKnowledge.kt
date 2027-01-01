package com.hearth.core.data.knowledge

import android.content.ContentValues
import android.content.Context
import com.hearth.core.data.security.SecureDbFactory
import com.hearth.core.data.security.SecureOpenHelper
import net.zetetic.database.sqlcipher.SQLiteDatabase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/*
 * 手机本地知识库（ONDEVICE §4 core/data/retrieval、FULL_SENSE U4 的手机热缓存）。
 *
 * 一张 chunk 表放所有来源：journal（日记包）/ screen（屏幕记忆）/ note（主人让记的事）。
 * 检索 = 时间区间 + 关键词（中文二元组）+ 向量（bge-small-zh，可缺）三路，RRF 融合（§5.3）。
 * 数据量小（几千段），全表扫描几十毫秒，不引入向量数据库。
 *
 * 单独的库文件 hearth-k2.db（SQLCipher 加密，见 SecureDb）：不动 Room 主库的迁移链。旧明文库 hearth-local.db 首次启动整表迁入后删除。
 */
data class Chunk(
    val id: String,
    val source: String,
    val title: String,
    val date: String,
    val sensitivity: String,
    val text: String,
    val createdAt: Long,
    val vec: FloatArray? = null,
)

/**
 * 命中的一段。strong = 真的相关（语义相似度够高，或多个关键词一起命中，或日期区间命中且内容有沾边），
 * 只有 strong 的才作为「参考」注入模型、展示给主人，避免问一句家常话就硬贴几条日记。
 */
/**
 * 嵌入服务不可用时（D10）：没有语义分，「强相关」的门槛对关键词放宽到命中 1 个词——
 * 否则检索坏了会被模型说成"没找到"。纯函数，可单测。
 */
fun usableHits(hits: List<Hit>, haveVector: Boolean): List<Hit> =
    if (haveVector) hits.filter { it.strong } else hits.filter { it.strong || it.matched >= 1 }.take(6)

data class Hit(val chunk: Chunk, val score: Double, val why: String, val cos: Double = 0.0, val matched: Int = 0, val strong: Boolean = false)

data class KnowledgeStats(val journal: Int = 0, val screen: Int = 0, val notes: Int = 0, val reminders: Int = 0)

data class LocalReminder(
    val id: String,
    val title: String,
    val dueMillis: Long,
    val repeat: String = "none",
    val note: String? = null,
    val status: String = "active",
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
) {
    val dueLocal: String get() = java.time.Instant.ofEpochMilli(dueMillis).atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
}

@Singleton
class LocalKnowledge @Inject constructor(factory: SecureDbFactory) {
    private val db = object : SecureOpenHelper(factory, "hearth-k2.db", 2, plainOldName = "hearth-local.db") {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE chunk(id TEXT PRIMARY KEY, source TEXT NOT NULL, title TEXT NOT NULL, date TEXT NOT NULL,
                   sensitivity TEXT NOT NULL, text TEXT NOT NULL, created_at INTEGER NOT NULL, vec BLOB, hash TEXT)""",
            )
            db.execSQL("CREATE INDEX chunk_source ON chunk(source, date)")
            db.execSQL("CREATE INDEX chunk_hash ON chunk(hash)")
            createReminderTable(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // v1 的提醒表只在开发期出现过（字段不同），直接重建
            if (oldVersion < 2) {
                db.execSQL("DROP TABLE IF EXISTS reminder")
                createReminderTable(db)
            }
        }

        private fun createReminderTable(db: SQLiteDatabase) = db.execSQL(
            """CREATE TABLE reminder(id TEXT PRIMARY KEY, title TEXT NOT NULL, due_millis INTEGER NOT NULL, repeat TEXT NOT NULL DEFAULT 'none',
               note TEXT, status TEXT NOT NULL DEFAULT 'active', created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""",
        )
    }

    private val _stats = MutableStateFlow(KnowledgeStats())
    val stats: StateFlow<KnowledgeStats> = _stats.asStateFlow()

    @Volatile private var cache: List<Chunk>? = null

    suspend fun refreshStats() = withContext(Dispatchers.IO) {
        val r = db.readableDatabase
        fun count(sql: String) = r.rawQuery(sql, null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        _stats.value = KnowledgeStats(
            journal = count("SELECT COUNT(*) FROM chunk WHERE source='journal'"),
            screen = count("SELECT COUNT(*) FROM chunk WHERE source='screen'"),
            notes = count("SELECT COUNT(*) FROM chunk WHERE source='note'"),
            reminders = count("SELECT COUNT(*) FROM reminder WHERE status='active' AND due_millis>${System.currentTimeMillis()}"),
        )
    }

    /** 写入一段；hash 相同的同来源内容已存在则跳过（屏幕记忆去重）。返回是否新写入。 */
    suspend fun put(chunk: Chunk, hash: String? = null): Boolean = withContext(Dispatchers.IO) {
        val w = db.writableDatabase
        if (hash != null) {
            val exists = w.rawQuery("SELECT 1 FROM chunk WHERE source=? AND hash=? LIMIT 1", arrayOf(chunk.source, hash)).use { it.moveToFirst() }
            if (exists) return@withContext false
        }
        w.insertWithOnConflict("chunk", null, values(chunk, hash), SQLiteDatabase.CONFLICT_REPLACE)
        cache = null
        true
    }

    suspend fun replaceSource(source: String, chunks: List<Chunk>) = withContext(Dispatchers.IO) {
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            w.delete("chunk", "source=?", arrayOf(source))
            chunks.forEach { w.insertWithOnConflict("chunk", null, values(it, null), SQLiteDatabase.CONFLICT_REPLACE) }
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
        cache = null
        refreshStats()
    }

    suspend fun deleteSource(source: String, title: String? = null) = withContext(Dispatchers.IO) {
        if (title == null) db.writableDatabase.delete("chunk", "source=?", arrayOf(source))
        else db.writableDatabase.delete("chunk", "source=? AND title=?", arrayOf(source, title))
        cache = null
        refreshStats()
    }

    /** 全部资料（备份用；不含向量，恢复后由 backfillVectors 补）。 */
    suspend fun everything(): List<Chunk> = withContext(Dispatchers.IO) { all() }

    suspend fun bySource(source: String): List<Chunk> = withContext(Dispatchers.IO) { all().filter { it.source == source } }

    suspend fun byId(id: String): Chunk? = withContext(Dispatchers.IO) { all().firstOrNull { it.id == id } }

    /**
     * 删掉正文里带某个标记的段（真机评测注入的短信都带「[eval-…]」）。返回删了几段。
     * 20261031：评测收尾只删了记录、没删时间线，假短信进了检索，「上周做了什么」「钱花哪了」答出了编的银行流水。
     */
    suspend fun deleteContaining(marker: String): Int = withContext(Dispatchers.IO) {
        val n = db.writableDatabase.delete("chunk", "instr(text, ?) > 0", arrayOf(marker))
        cache = null
        if (n > 0) refreshStats()
        n
    }

    suspend fun deleteId(id: String) = withContext(Dispatchers.IO) {
        db.writableDatabase.delete("chunk", "id=?", arrayOf(id))
        cache = null
        refreshStats()
    }

    /** 还没有向量的段（屏幕记忆、笔记是先存文字，嵌入模型可用时再补）。 */
    suspend fun withoutVectors(limit: Int = 64): List<Chunk> = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery("SELECT * FROM chunk WHERE vec IS NULL ORDER BY created_at DESC LIMIT $limit", null).use { c ->
            buildList { while (c.moveToNext()) add(read(c)) }
        }
    }

    suspend fun setVector(id: String, vec: FloatArray) = withContext(Dispatchers.IO) {
        db.writableDatabase.update("chunk", ContentValues().apply { put("vec", toBlob(vec)) }, "id=?", arrayOf(id))
        cache = null
    }

    private fun all(): List<Chunk> = cache ?: db.readableDatabase.rawQuery("SELECT * FROM chunk", null).use { c ->
        buildList { while (c.moveToNext()) add(read(c)) }
    }.also { cache = it }

    /**
     * 混合检索。maxSensitivity：DEVICE 模式可以看 private；出网场景（CLOUD）调用方要传 family。
     * 结果附 why（命中原因），便于在回答下方展示出处。
     */
    suspend fun search(
        query: String,
        queryVec: FloatArray?,
        today: LocalDate,
        k: Int = 5,
        sources: Set<String>? = null,
        maxSensitivity: String = "private",
    ): List<Hit> = withContext(Dispatchers.Default) {
        val allowed = RANK[maxSensitivity] ?: 2
        val pool = all().filter { (sources == null || it.source in sources) && (RANK[it.sensitivity] ?: 9) <= allowed }
        if (pool.isEmpty()) return@withContext emptyList()
        val range = TimeExpr.parse(query, today)
        val terms = Keywords.terms(query)

        val kw = pool.map { it to Keywords.score(terms, it.title + " " + it.text) }.filter { it.second > 0 }.sortedByDescending { it.second }
        val vec = if (queryVec != null) pool.mapNotNull { c -> c.vec?.let { c to dot(queryVec, it) } }.sortedByDescending { it.second } else emptyList()
        val time = if (range != null) pool.filter { c -> runCatching { range.contains(LocalDate.parse(c.date.take(10))) }.getOrDefault(false) } else emptyList()

        // RRF：每一路的名次 1/(60+rank) 相加；时间命中的段额外按关键词 / 向量内部名次排序
        val score = HashMap<String, Double>()
        val why = HashMap<String, MutableSet<String>>()
        fun add(list: List<Chunk>, weight: Double, tag: String) = list.forEachIndexed { i, c ->
            score[c.id] = (score[c.id] ?: 0.0) + weight / (60 + i + 1)
            why.getOrPut(c.id) { linkedSetOf() } += tag
        }
        add(kw.take(50).map { it.first }, 1.0, "关键词")
        add(vec.take(50).filter { it.second >= MIN_COS }.map { it.first }, 1.0, "语义")
        if (time.isNotEmpty()) {
            val inner = time.sortedByDescending { c -> (kw.firstOrNull { it.first.id == c.id }?.second ?: 0.0) + (vec.firstOrNull { it.first.id == c.id }?.second ?: 0.0) }
            add(inner.take(50), 2.0, range!!.label)
        }
        val byId = pool.associateBy { it.id }
        val cosById = vec.associate { it.first.id to it.second }
        val inTime = time.map { it.id }.toSet()
        // 「哪几次 / 怎么变 / 期间」类问题（同一件事跨好几天）：按天分散地多取几段、按时间排（问题自带时间范围的除外）
        val evolve = range == null && EVOLVE.containsMatchIn(query)
        val ranked = score.entries.sortedByDescending { it.value }.map { it.key }
        val top = if (evolve) {
            evolvePick(ranked.take(60), { id -> byId[id]?.date?.take(10).orEmpty() }, { id -> byId[id]?.let { Keywords.matched(terms, it.title + " " + it.text) } ?: 0 }, cosById, k)
        } else semanticAnchors(ranked.take(k), vec.take(ANCHORS).filter { it.second >= STRONG_COS }.map { it.first.id }, k)
        top.mapNotNull { id -> score[id]?.let { id to it } }.mapNotNull { (id, s) ->
            val c = byId[id] ?: return@mapNotNull null
            val cos = cosById[id] ?: 0.0
            val matched = Keywords.matched(terms, c.title + " " + c.text)
            val ratio = if (terms.isEmpty()) 0.0 else matched.toDouble() / terms.size
            val strong = cos >= STRONG_COS || (matched >= 2 && ratio >= 0.4) || (id in inTime && (matched >= 1 || cos >= 0.4)) || evolve
            Hit(c, s, why[id].orEmpty().joinToString("+"), cos, matched, strong)
        }
    }

    // ---------------- 本机提醒（LocalBackend 的 /reminders 与端侧管家的 reminder_* 共用） ----------------

    suspend fun addReminder(title: String, dueMillis: Long, repeat: String = "none", note: String? = null): LocalReminder = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val r = LocalReminder(UUID.randomUUID().toString(), title, dueMillis, repeat, note, "active", now, now)
        db.writableDatabase.insert("reminder", null, ContentValues().apply {
            put("id", r.id); put("title", r.title); put("due_millis", r.dueMillis); put("repeat", r.repeat)
            put("note", r.note); put("status", r.status); put("created_at", now); put("updated_at", now)
        })
        refreshStats()
        r
    }

    suspend fun reminder(id: String): LocalReminder? = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery("SELECT $R_COLS FROM reminder WHERE id=?", arrayOf(id)).use { c -> if (c.moveToFirst()) readReminder(c) else null }
    }

    suspend fun reminders(): List<LocalReminder> = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery("SELECT $R_COLS FROM reminder ORDER BY due_millis", null).use { c ->
            buildList { while (c.moveToNext()) add(readReminder(c)) }
        }
    }

    suspend fun upcomingReminders(limit: Int = 20): List<LocalReminder> =
        reminders().filter { it.status == "active" && it.dueMillis > System.currentTimeMillis() }.take(limit)

    suspend fun updateReminder(id: String, title: String? = null, dueMillis: Long? = null, status: String? = null) = withContext(Dispatchers.IO) {
        db.writableDatabase.update("reminder", ContentValues().apply {
            title?.let { put("title", it) }; dueMillis?.let { put("due_millis", it) }; status?.let { put("status", it) }
            put("updated_at", System.currentTimeMillis())
        }, "id=?", arrayOf(id))
        refreshStats()
    }

    suspend fun deleteReminder(id: String): Boolean = withContext(Dispatchers.IO) {
        (db.writableDatabase.delete("reminder", "id=?", arrayOf(id)) > 0).also { refreshStats() }
    }

    private fun readReminder(c: android.database.Cursor) = LocalReminder(
        c.getString(0), c.getString(1), c.getLong(2), c.getString(3) ?: "none", c.getString(4), c.getString(5) ?: "active", c.getLong(6), c.getLong(7),
    )

    // ---------------- 工具 ----------------

    private fun values(c: Chunk, hash: String?) = ContentValues().apply {
        put("id", c.id); put("source", c.source); put("title", c.title); put("date", c.date)
        put("sensitivity", c.sensitivity); put("text", c.text); put("created_at", c.createdAt)
        c.vec?.let { put("vec", toBlob(it)) }
        hash?.let { put("hash", it) }
    }

    private fun read(c: android.database.Cursor): Chunk {
        val blob = c.getBlob(c.getColumnIndexOrThrow("vec"))
        return Chunk(
            id = c.getString(c.getColumnIndexOrThrow("id")),
            source = c.getString(c.getColumnIndexOrThrow("source")),
            title = c.getString(c.getColumnIndexOrThrow("title")),
            date = c.getString(c.getColumnIndexOrThrow("date")),
            sensitivity = c.getString(c.getColumnIndexOrThrow("sensitivity")),
            text = c.getString(c.getColumnIndexOrThrow("text")),
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
            vec = blob?.let(::fromBlob),
        )
    }

    companion object {
        private const val R_COLS = "id,title,due_millis,repeat,note,status,created_at,updated_at"
        val RANK = mapOf("public" to 0, "family" to 1, "private" to 2)
        private const val MIN_COS = 0.35
        private const val STRONG_COS = 0.55
        /** 语义锚点：向量最像的前几段只要够强就保证入选（scripts/oda/pc_quality.py 的 ANCHORS 与此一致）。 */
        const val ANCHORS = 3

        /** 跨好几天的同一件事（与 scripts/oda/pc_quality.py 的 EVOLVE 一致）。 */
        val EVOLVE = Regex("怎么变|如何变|变化|变了|前后|经过|过程|从.{1,12}到|怎么涨|怎么降|涨上来|降下来|升级|一步步|进展|后来|最后.{0,4}(怎么|多少)|演变|来龙去脉|哪几次|几次|多少次|每次|期间|之后|以来")
        const val EVOLVE_EXTRA = 4
        const val EVOLVE_PER_DATE = 2
        const val EVOLVE_MIN_COS = 0.45

        /**
         * 经过类问题的挑段（F1 日记评测：跨段题证据召回 0.82 → 0.97，事实、列举不变）：按原排序挑 k + EVOLVE_EXTRA 段，
         * 同一天最多 EVOLVE_PER_DATE 段（不让一天的长日记把别的日子挤掉），只收和问题有关的
         * （关键词命中 ≥ 1 且 cos ≥ EVOLVE_MIN_COS，或 cos ≥ STRONG_COS），最后按日期排。纯函数，单测；与 pc_quality.evolve_pick 一致。
         */
        fun evolvePick(ranked: List<String>, dateOf: (String) -> String, matchedOf: (String) -> Int, cos: Map<String, Double>, k: Int): List<String> {
            val out = mutableListOf<String>()
            val per = HashMap<String, Int>()
            for (id in ranked) {
                if (out.size >= k + EVOLVE_EXTRA) break
                val d = dateOf(id)
                if ((per[d] ?: 0) >= EVOLVE_PER_DATE) continue
                val c = cos[id] ?: 0.0
                if ((matchedOf(id) >= 1 && c >= EVOLVE_MIN_COS) || c >= STRONG_COS) {
                    out += id
                    per[d] = (per[d] ?: 0) + 1
                }
            }
            return out.sortedBy(dateOf)
        }

        /**
         * RRF 会把「语义一路排前 3、关键词一路没进前 50」的段压到二十名开外（回放 h-ai-rel：语义第 3、cos 0.68，最终第 20）。
         * 够强的语义锚点替换掉末尾的非锚点段，其余顺序不动。纯函数，单测。
         */
        fun semanticAnchors(top: List<String>, anchors: List<String>, k: Int): List<String> {
            val out = top.toMutableList()
            for (a in anchors) {
                if (a in out || k <= anchors.size) continue
                val j = out.indexOfLast { it !in anchors }
                if (j >= 0) out[j] = a
            }
            return out
        }

        fun toBlob(v: FloatArray): ByteArray = ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { v.forEach { putFloat(it) } }.array()
        fun fromBlob(b: ByteArray): FloatArray {
            val buf = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            return FloatArray(b.size / 4) { buf.float }
        }
        fun dot(a: FloatArray, b: FloatArray): Double {
            if (a.size != b.size) return 0.0
            var s = 0.0
            for (i in a.indices) s += a[i] * b[i]
            return s
        }
    }
}

/** 中文关键词打分：去掉虚词后的二元组 + 英文数字整词，按命中数与词频的对数加权（纯函数，可单测）。 */
object Keywords {
    private val STOP = setOf("我们", "什么", "怎么", "哪里", "哪儿", "是不", "一下", "那个", "这个", "时候", "是什", "么时", "了吗", "的是", "一个", "没有", "可以", "吗？")
    private val STOP_CHARS = "的了吗呢吧啊呀么是在有和与及我你他她它们去过要会能把被就都也还又再"

    fun terms(q: String): List<String> {
        val out = linkedSetOf<String>()
        Regex("[A-Za-z0-9]{2,}").findAll(q).forEach { out += it.value.lowercase() }
        val han = q.filter { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
        for (i in 0 until han.length - 1) {
            val bi = han.substring(i, i + 2)
            if (bi in STOP || (bi[0] in STOP_CHARS && bi[1] in STOP_CHARS)) continue
            out += bi
        }
        return out.toList()
    }

    /** 命中了几个不同的查询词 */
    fun matched(terms: List<String>, text: String): Int {
        val lower = text.lowercase()
        return terms.count { lower.contains(it) }
    }

    fun score(terms: List<String>, text: String): Double {
        if (terms.isEmpty()) return 0.0
        val lower = text.lowercase()
        var hits = 0
        var s = 0.0
        for (t in terms) {
            var n = 0
            var from = 0
            while (true) {
                val i = lower.indexOf(t, from)
                if (i < 0) break
                n++
                from = i + t.length
            }
            if (n > 0) {
                hits++
                s += 1.0 + kotlin.math.ln(n.toDouble())
            }
        }
        return if (hits == 0) 0.0 else s * hits / terms.size
    }
}
