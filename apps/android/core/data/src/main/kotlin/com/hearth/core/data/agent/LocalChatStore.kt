package com.hearth.core.data.agent

import android.content.ContentValues
import android.content.Context
import com.hearth.core.data.security.SecureDbFactory
import com.hearth.core.data.security.SecureOpenHelper
import net.zetetic.database.sqlcipher.SQLiteDatabase
import com.hearth.core.model.Conversation
import com.hearth.core.model.Message
import com.hearth.core.model.MessageRole
import com.hearth.core.model.MessageStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** 会话的种类（智能体团队，docs/AGENT_TEAM_DESIGN.md 第 6 节）。 */
object ThreadKind {
    /** 和一位智能体的长会话，id 为 `agent:<智能体 id>` */
    const val AGENT = "agent"
    /** 群聊，id 为 `group:<uuid>` */
    const val GROUP = "group"
    /** 升级前按话题建的老会话：归档，只读、能搜 */
    const val TOPIC = "topic"
}

/** 一条消息的种类。 */
object MsgKind {
    const val TEXT = "text"
    /** 智能体主动发来的（晨报、到期催办、晚间饮食小结…） */
    const val PROACTIVE = "proactive"
    /** 群聊里大总管的小结卡（meta 里是提议清单） */
    const val SUMMARY = "summary"
    /** 系统提示行（谁加入了群聊） */
    const val SYSTEM = "system"
}

/** 会话列表里的一行。 */
data class ChatThread(
    val id: String,
    val kind: String,
    val title: String,
    val agentId: String?,
    val members: List<String>,
    val pinned: Boolean,
    val unread: Int,
    val preview: String?,
    val createdAt: String,
    val updatedAt: String,
)

/** 带发送者和种类的消息（群聊、小结卡用）。 */
data class ChatMsg(
    val id: String,
    val convId: String,
    val role: String,
    val content: String,
    val status: String,
    val createdAt: String,
    val sender: String?,
    val kind: String,
    val meta: String?,
)

/** 搜索命中的一条。 */
data class ChatHit(val convId: String, val title: String, val kind: String, val snippet: String, val at: String)

/*
 * 本机会话存储（THREE_MODE M1 / ONDEVICE_TODO P2）：端侧管家的对话只存在这台手机上，
 * 杀进程、断网、没配对都不丢；不上传家里的主机。
 * v2（智能体团队）：会话分私聊 / 群聊 / 归档，消息带发送者、种类和附加数据。升级前先把库文件复制一份。
 */
@Singleton
class LocalChatStore @Inject constructor(factory: SecureDbFactory, @ApplicationContext context: Context) {
    init {
        // 升级前备份（v1 → v2 要改表结构）：库文件和 wal 一起复制，只做一次
        runCatching {
            val f = context.getDatabasePath(DB_NAME)
            val bak = File(f.path + ".bak-v1")
            if (f.isFile && !bak.exists()) {
                f.copyTo(bak)
                listOf("-wal", "-shm").forEach { s -> File(f.path + s).takeIf { it.isFile }?.copyTo(File(bak.path + s), overwrite = true) }
            }
        }
    }

    private val db = object : SecureOpenHelper(factory, DB_NAME, 2, plainOldName = "hearth-chat.db") {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE conv(id TEXT PRIMARY KEY, title TEXT, created_at TEXT NOT NULL, updated_at TEXT NOT NULL,
                   kind TEXT NOT NULL DEFAULT 'topic', agent_id TEXT, members TEXT, pinned INTEGER NOT NULL DEFAULT 0,
                   unread INTEGER NOT NULL DEFAULT 0, preview TEXT)""",
            )
            db.execSQL(
                """CREATE TABLE msg(id TEXT PRIMARY KEY, conv_id TEXT NOT NULL, role TEXT NOT NULL, content TEXT NOT NULL,
                   status TEXT NOT NULL, created_at TEXT NOT NULL, sender TEXT, kind TEXT NOT NULL DEFAULT 'text', meta TEXT)""",
            )
            db.execSQL("CREATE INDEX msg_conv ON msg(conv_id, created_at)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                // 老会话全部记成 topic（归档）；之后按智能体的会话另建
                db.execSQL("ALTER TABLE conv ADD COLUMN kind TEXT NOT NULL DEFAULT 'topic'")
                db.execSQL("ALTER TABLE conv ADD COLUMN agent_id TEXT")
                db.execSQL("ALTER TABLE conv ADD COLUMN members TEXT")
                db.execSQL("ALTER TABLE conv ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE conv ADD COLUMN unread INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE conv ADD COLUMN preview TEXT")
                db.execSQL("ALTER TABLE msg ADD COLUMN sender TEXT")
                db.execSQL("ALTER TABLE msg ADD COLUMN kind TEXT NOT NULL DEFAULT 'text'")
                db.execSQL("ALTER TABLE msg ADD COLUMN meta TEXT")
            }
        }
    }

    // ================= 老接口（访客、家里模式、评测脚本仍在用）=================

    suspend fun conversations(): List<Conversation> = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery("SELECT id,title,created_at,updated_at FROM conv ORDER BY updated_at DESC LIMIT 200", null).use { c ->
            buildList { while (c.moveToNext()) add(Conversation(id = c.getString(0), engineId = "device", title = c.getString(1), createdAt = c.getString(2), updatedAt = c.getString(3))) }
        }
    }

    suspend fun exists(id: String): Boolean = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery("SELECT 1 FROM conv WHERE id=?", arrayOf(id)).use { it.moveToFirst() }
    }

    suspend fun title(id: String): String? = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery("SELECT title FROM conv WHERE id=?", arrayOf(id)).use { if (it.moveToFirst()) it.getString(0) else null }
    }

    suspend fun messages(id: String): List<Message> = messagesFull(id).map { m ->
        Message(
            id = m.id,
            conversationId = id,
            role = if (m.role == "user") MessageRole.User else MessageRole.Assistant,
            content = m.content,
            status = when (m.status) {
                "error" -> MessageStatus.Error
                "cancelled" -> MessageStatus.Cancelled
                else -> MessageStatus.Complete
            },
            createdAt = m.createdAt,
        )
    }

    /** 改会话标题（自动起的短标题；智能体私聊的标题固定是名字，不改）。 */
    suspend fun rename(convId: String, title: String) = withContext(Dispatchers.IO) {
        db.writableDatabase.update("conv", ContentValues().apply { put("title", title.take(40)) }, "id=? AND kind IN ('topic','group')", arrayOf(convId))
    }

    /**
     * 记下一轮问答；会话不存在就建（话题会话，标题先取第一句话，LocalAgent 随后换成短标题）。返回是不是新建的会话。
     * sender：回答的智能体 id（私聊里是这位智能体）。
     */
    suspend fun appendTurn(convId: String, input: String, output: String, status: String, sender: String? = null, meta: String? = null): Boolean = withContext(Dispatchers.IO) {
        val w = db.writableDatabase
        val now = Instant.now().toString()
        w.beginTransaction()
        try {
            val has = w.rawQuery("SELECT 1 FROM conv WHERE id=?", arrayOf(convId)).use { it.moveToFirst() }
            if (!has) {
                w.insert("conv", null, ContentValues().apply {
                    put("id", convId); put("title", input.lineSequence().first().take(40)); put("created_at", now); put("updated_at", now)
                    put("kind", kindOfId(convId)); agentOfId(convId)?.let { put("agent_id", it) }
                })
            }
            w.insert("msg", null, row(convId, "user", input, "complete", now, null, MsgKind.TEXT, null))
            // 助手消息时间戳 +1ms，保证排序稳定
            w.insert("msg", null, row(convId, "assistant", output, status, Instant.now().plusMillis(1).toString(), sender, MsgKind.TEXT, meta))
            w.update("conv", ContentValues().apply { put("updated_at", now); put("preview", previewOf(output, null)) }, "id=?", arrayOf(convId))
            w.setTransactionSuccessful()
            !has
        } finally {
            w.endTransaction()
        }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        db.writableDatabase.delete("msg", "conv_id=?", arrayOf(id))
        db.writableDatabase.delete("conv", "id=?", arrayOf(id))
    }

    // ================= 智能体团队 =================

    /** 会话列表：私聊 + 群聊（不含归档）。置顶在前，其余按最后一条消息时间。 */
    suspend fun threads(includeTopics: Boolean = false): List<ChatThread> = withContext(Dispatchers.IO) {
        val where = if (includeTopics) "" else "WHERE kind IN ('agent','group')"
        db.readableDatabase.rawQuery(
            "SELECT id,kind,title,agent_id,members,pinned,unread,preview,created_at,updated_at FROM conv $where ORDER BY pinned DESC, updated_at DESC LIMIT 300",
            null,
        ).use { c -> buildList { while (c.moveToNext()) add(threadAt(c)) } }
    }

    /** 归档的老会话（升级前按话题建的）。 */
    suspend fun topics(): List<ChatThread> = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery(
            "SELECT id,kind,title,agent_id,members,pinned,unread,preview,created_at,updated_at FROM conv WHERE kind='topic' ORDER BY updated_at DESC LIMIT 500",
            null,
        ).use { c -> buildList { while (c.moveToNext()) add(threadAt(c)) } }
    }

    suspend fun thread(id: String): ChatThread? = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery(
            "SELECT id,kind,title,agent_id,members,pinned,unread,preview,created_at,updated_at FROM conv WHERE id=?",
            arrayOf(id),
        ).use { c -> if (c.moveToFirst()) threadAt(c) else null }
    }

    /** 保证每位上岗的智能体都有一个私聊；新建时发一条自我介绍。返回新建了几个。 */
    suspend fun ensureAgentThread(agentId: String, name: String, intro: String, pinned: Boolean): Boolean = withContext(Dispatchers.IO) {
        val id = agentThreadId(agentId)
        val w = db.writableDatabase
        val has = w.rawQuery("SELECT 1 FROM conv WHERE id=?", arrayOf(id)).use { it.moveToFirst() }
        if (has) {
            // 名字改了（AGENT.md 更新）跟着改；置顶只在新建时按定义（之后主人自己改的不动）
            w.update("conv", ContentValues().apply { put("title", name) }, "id=?", arrayOf(id))
            return@withContext false
        }
        val now = Instant.now().toString()
        w.beginTransaction()
        try {
            w.insert("conv", null, ContentValues().apply {
                put("id", id); put("title", name); put("created_at", now); put("updated_at", now); put("kind", ThreadKind.AGENT)
                put("agent_id", agentId); put("pinned", if (pinned) 1 else 0); put("unread", if (intro.isBlank()) 0 else 1); put("preview", previewOf(intro, null))
            })
            if (intro.isNotBlank()) w.insert("msg", null, row(id, "assistant", intro, "complete", now, agentId, MsgKind.TEXT, null))
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
        true
    }

    /** 建群：成员是智能体 id（大总管默认在群里）。返回群 id。 */
    suspend fun createGroup(title: String, members: List<String>, systemLine: String): String = withContext(Dispatchers.IO) {
        val id = "group:" + UUID.randomUUID().toString()
        val now = Instant.now().toString()
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            w.insert("conv", null, ContentValues().apply {
                put("id", id); put("title", title.take(40)); put("created_at", now); put("updated_at", now); put("kind", ThreadKind.GROUP)
                put("members", members.distinct().joinToString(",")); put("preview", systemLine)
            })
            w.insert("msg", null, row(id, "system", systemLine, "complete", now, null, MsgKind.SYSTEM, null))
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
        id
    }

    /** 记一条消息（群聊里每位智能体一条、小结卡、主动消息）。unread = 主人不在这个会话里时 +1。返回消息 id。 */
    suspend fun appendMessage(
        convId: String,
        role: String,
        content: String,
        sender: String? = null,
        kind: String = MsgKind.TEXT,
        meta: String? = null,
        status: String = "complete",
        unread: Boolean = false,
        /** 列表里显示的最后一句（群聊带说话人名字）；空则取 content 开头 */
        preview: String? = null,
    ): String = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val now = Instant.now().toString()
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            val has = w.rawQuery("SELECT 1 FROM conv WHERE id=?", arrayOf(convId)).use { it.moveToFirst() }
            if (!has) {
                w.insert("conv", null, ContentValues().apply {
                    put("id", convId); put("title", content.lineSequence().first().take(40)); put("created_at", now); put("updated_at", now)
                    put("kind", kindOfId(convId)); agentOfId(convId)?.let { put("agent_id", it) }
                })
            }
            w.insert("msg", null, ContentValues().apply {
                put("id", id); put("conv_id", convId); put("role", role); put("content", content); put("status", status); put("created_at", now)
                put("sender", sender); put("kind", kind); put("meta", meta)
            })
            w.execSQL(
                "UPDATE conv SET updated_at=?, preview=?, unread=unread+? WHERE id=?",
                arrayOf<Any?>(now, preview?.take(60) ?: previewOf(content, null), if (unread) 1 else 0, convId),
            )
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
        id
    }

    suspend fun messagesFull(id: String, limit: Int = 400): List<ChatMsg> = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery(
            "SELECT id,role,content,status,created_at,sender,kind,meta FROM (SELECT rowid AS r,* FROM msg WHERE conv_id=? ORDER BY created_at DESC, rowid DESC LIMIT $limit) ORDER BY created_at, r",
            arrayOf(id),
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(ChatMsg(c.getString(0), id, c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getString(6) ?: MsgKind.TEXT, c.getString(7)))
            }
        }
    }

    suspend fun message(msgId: String): ChatMsg? = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery("SELECT id,role,content,status,created_at,sender,kind,meta,conv_id FROM msg WHERE id=?", arrayOf(msgId)).use { c ->
            if (c.moveToFirst()) ChatMsg(c.getString(0), c.getString(8), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getString(6) ?: MsgKind.TEXT, c.getString(7)) else null
        }
    }

    suspend fun updateMeta(msgId: String, meta: String) = withContext(Dispatchers.IO) {
        db.writableDatabase.update("msg", ContentValues().apply { put("meta", meta) }, "id=?", arrayOf(msgId))
    }

    suspend fun markRead(convId: String) = withContext(Dispatchers.IO) {
        db.writableDatabase.update("conv", ContentValues().apply { put("unread", 0) }, "id=?", arrayOf(convId))
    }

    suspend fun setPinned(convId: String, pinned: Boolean) = withContext(Dispatchers.IO) {
        db.writableDatabase.update("conv", ContentValues().apply { put("pinned", if (pinned) 1 else 0) }, "id=?", arrayOf(convId))
    }

    /**
     * 自动化测试收尾用：删掉 [sinceIso] 之后投进私聊、群聊、且 [match] 命中的消息（评测注入的假短信触发的主动消息、
     * 走查发的测试句），再重算这些会话的最后一句和未读。归档的老会话不动。返回删了几条。
     * 真机 20261101：评测的假诈骗短信在财务管家的会话里留了 11 条「这条短信像诈骗」。
     */
    suspend fun deleteMessagesSince(sinceIso: String, match: (ChatMsg) -> Boolean): Int = withContext(Dispatchers.IO) {
        val w = db.writableDatabase
        val hits = w.rawQuery(
            "SELECT m.id,m.role,m.content,m.status,m.created_at,m.sender,m.kind,m.meta,m.conv_id FROM msg m JOIN conv c ON c.id=m.conv_id WHERE m.created_at>=? AND c.kind IN (?,?)",
            arrayOf(sinceIso, ThreadKind.AGENT, ThreadKind.GROUP),
        ).use { c ->
            buildList { while (c.moveToNext()) add(ChatMsg(c.getString(0), c.getString(8), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getString(6) ?: MsgKind.TEXT, c.getString(7))) }
        }.filter(match)
        if (hits.isEmpty()) return@withContext 0
        w.beginTransaction()
        try {
            hits.forEach { w.delete("msg", "id=?", arrayOf(it.id)) }
            hits.groupBy { it.convId }.forEach { (conv, gone) ->
                val last = w.rawQuery("SELECT content FROM msg WHERE conv_id=? ORDER BY created_at DESC, rowid DESC LIMIT 1", arrayOf(conv)).use { c -> if (c.moveToFirst()) c.getString(0) else null }
                w.execSQL(
                    "UPDATE conv SET preview=?, unread=MAX(0, unread-?) WHERE id=?",
                    arrayOf<Any?>(last?.let { previewOf(it, null) } ?: "", gone.count { it.role == "assistant" }, conv),
                )
            }
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
        hits.size
    }

    /** 清空一个私聊的记录（会话本身留着）。返回删了几条。 */
    suspend fun clear(convId: String): Int = withContext(Dispatchers.IO) {
        val n = db.writableDatabase.delete("msg", "conv_id=?", arrayOf(convId))
        db.writableDatabase.update("conv", ContentValues().apply { put("preview", ""); put("unread", 0) }, "id=?", arrayOf(convId))
        n
    }

    /**
     * 清掉的东西（撤销用）：消息原样（id、时间、发送者都在），列表里原来的最后一句和未读数；
     * 整个会话删掉的（群聊）还有会话那一行。
     */
    data class Removed(
        val convId: String,
        val messages: List<ChatMsg>,
        val preview: String?,
        val unread: Int,
        /** 整个会话删了才有：conv 表那一行，撤销时原样放回 */
        val conv: ChatThread? = null,
    )

    /**
     * 左滑清空 / 删除：当场就清，清掉的交回来，提示条上点「撤销」用 [restore] 放回。
     * 以前是「先在列表上藏起来，提示条消失才真清」：提示条还在时点进会话，看到的还是老消息；
     * 那 10 秒里 App 被关掉或被系统杀掉，记录就一直留着（真机 20261101：主人说左滑清空失效）。
     * [deleteThread] = true 时连会话一起删（群聊）。
     */
    suspend fun removeForUndo(convId: String, deleteThread: Boolean): Removed = withContext(Dispatchers.IO) {
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            val conv = w.rawQuery(
                "SELECT id,kind,title,agent_id,members,pinned,unread,preview,created_at,updated_at FROM conv WHERE id=?",
                arrayOf(convId),
            ).use { c -> if (c.moveToFirst()) threadAt(c) else null }
            val msgs = w.rawQuery(
                "SELECT id,role,content,status,created_at,sender,kind,meta FROM msg WHERE conv_id=? ORDER BY created_at, rowid",
                arrayOf(convId),
            ).use { c ->
                buildList {
                    while (c.moveToNext()) add(ChatMsg(c.getString(0), convId, c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getString(6) ?: MsgKind.TEXT, c.getString(7)))
                }
            }
            w.delete("msg", "conv_id=?", arrayOf(convId))
            if (deleteThread) w.delete("conv", "id=?", arrayOf(convId))
            else w.update("conv", ContentValues().apply { put("preview", ""); put("unread", 0) }, "id=?", arrayOf(convId))
            w.setTransactionSuccessful()
            Removed(convId, msgs, conv?.preview, conv?.unread ?: 0, conv.takeIf { deleteThread })
        } finally {
            w.endTransaction()
        }
    }

    /**
     * 撤销清空 / 删除：会话和消息按原来的 id、时间放回。清空以后又来了新消息的，新消息留着，
     * 列表里的最后一句用新的，未读数加回去；没来新消息就恢复原来的最后一句和未读数。
     */
    suspend fun restore(r: Removed) = withContext(Dispatchers.IO) {
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            r.conv?.let { t ->
                w.execSQL(
                    "INSERT OR IGNORE INTO conv(id,kind,title,agent_id,members,pinned,unread,preview,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    arrayOf<Any?>(t.id, t.kind, t.title, t.agentId, t.members.joinToString(",").ifEmpty { null }, if (t.pinned) 1 else 0, t.unread, t.preview, t.createdAt, t.updatedAt),
                )
            }
            val newer = w.rawQuery("SELECT COUNT(*) FROM msg WHERE conv_id=?", arrayOf(r.convId)).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            r.messages.forEach { m ->
                w.execSQL(
                    "INSERT OR IGNORE INTO msg(id,conv_id,role,content,status,created_at,sender,kind,meta) VALUES(?,?,?,?,?,?,?,?,?)",
                    arrayOf<Any?>(m.id, r.convId, m.role, m.content, m.status, m.createdAt, m.sender, m.kind, m.meta),
                )
            }
            if (r.conv == null) {
                if (newer == 0) w.execSQL("UPDATE conv SET preview=?, unread=? WHERE id=?", arrayOf<Any?>(r.preview ?: "", r.unread, r.convId))
                else w.execSQL("UPDATE conv SET unread=unread+? WHERE id=?", arrayOf<Any?>(r.unread, r.convId))
            }
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
    }

    /** 在所有会话（含归档）里搜文字。 */
    suspend fun search(q: String, limit: Int = 40): List<ChatHit> = withContext(Dispatchers.IO) {
        val like = "%" + q.replace("%", "").replace("_", "") + "%"
        db.readableDatabase.rawQuery(
            """SELECT m.conv_id, c.title, c.kind, m.content, m.created_at FROM msg m JOIN conv c ON c.id=m.conv_id
               WHERE m.content LIKE ? AND m.kind != 'system' ORDER BY m.created_at DESC LIMIT $limit""",
            arrayOf(like),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val text = c.getString(3)
                    val i = text.indexOf(q).coerceAtLeast(0)
                    val snippet = (if (i > 20) "…" else "") + text.substring((i - 20).coerceAtLeast(0), (i + 60).coerceAtMost(text.length)).replace('\n', ' ')
                    add(ChatHit(c.getString(0), c.getString(1) ?: "对话", c.getString(2) ?: ThreadKind.TOPIC, snippet, c.getString(4)))
                }
            }
        }.distinctBy { it.convId }
    }

    /**
     * 一位智能体私聊里最近 [days] 天的问答摘录（给大总管看「同事最近的对话」）：每条只取开头，最多 [max] 轮。
     * 不另跑总结任务、不多花一次模型调用。
     */
    suspend fun recentExchanges(convId: String, days: Int = 3, max: Int = 4): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        val since = Instant.now().minusSeconds(days * 86_400L).toString()
        val rows = db.readableDatabase.rawQuery(
            "SELECT role,content,kind FROM msg WHERE conv_id=? AND created_at>=? ORDER BY created_at DESC, rowid DESC LIMIT ${max * 2 + 2}",
            arrayOf(convId, since),
        ).use { c -> buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getString(1), c.getString(2))) } }.reversed()
        val out = ArrayList<Pair<String, String>>()
        var pendingUser: String? = null
        for ((role, content, kind) in rows) {
            when {
                role == "user" -> pendingUser = content
                kind == MsgKind.PROACTIVE -> out += "（主动发给你）" to content
                pendingUser != null -> { out += pendingUser!! to content; pendingUser = null }
            }
        }
        out.takeLast(max).map { (q, a) -> q.replace('\n', ' ').take(60) to a.substringBefore("\n\n—— 参考：").replace('\n', ' ').take(120) }
    }

    private fun threadAt(c: android.database.Cursor) = ChatThread(
        id = c.getString(0), kind = c.getString(1) ?: ThreadKind.TOPIC, title = c.getString(2) ?: "对话", agentId = c.getString(3),
        members = c.getString(4)?.split(',')?.filter { it.isNotBlank() }.orEmpty(), pinned = c.getInt(5) == 1, unread = c.getInt(6),
        preview = c.getString(7), createdAt = c.getString(8), updatedAt = c.getString(9),
    )

    private fun row(conv: String, role: String, content: String, status: String, at: String, sender: String?, kind: String, meta: String?) = ContentValues().apply {
        put("id", UUID.randomUUID().toString()); put("conv_id", conv); put("role", role); put("content", content); put("status", status); put("created_at", at)
        put("sender", sender); put("kind", kind); put("meta", meta)
    }

    companion object {
        const val DB_NAME = "hearth-chat2.db"
        fun agentThreadId(agentId: String) = "agent:$agentId"
        fun agentOfId(convId: String): String? = convId.takeIf { it.startsWith("agent:") }?.removePrefix("agent:")
        fun kindOfId(convId: String): String = when {
            convId.startsWith("agent:") -> ThreadKind.AGENT
            convId.startsWith("group:") -> ThreadKind.GROUP
            else -> ThreadKind.TOPIC
        }

        /** 列表里显示的最后一句：去掉出处、换行压成空格；群聊前面带说话的人。 */
        fun previewOf(text: String, sender: String?): String {
            val t = text.substringBefore("\n\n—— 参考：").replace(Regex("[*#`>]"), "").replace(Regex("\\s+"), " ").trim()
            return t.take(60)
        }
    }
}
