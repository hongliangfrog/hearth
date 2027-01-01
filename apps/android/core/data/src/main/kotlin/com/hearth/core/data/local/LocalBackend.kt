package com.hearth.core.data.local

import android.content.Context
import com.hearth.core.data.agent.LocalAgent
import com.hearth.core.data.agent.LocalChatStore
import com.hearth.core.data.brain.Ingestor
import com.hearth.core.data.brain.LocalRecords
import com.hearth.core.data.brain.RawItem
import com.hearth.core.data.knowledge.Chunk
import com.hearth.core.data.knowledge.LocalKnowledge
import com.hearth.core.data.knowledge.LocalReminder
import com.hearth.core.data.mirror.MirrorRepeat
import com.hearth.core.data.offline.QuickReminderParser
import com.hearth.core.data.ondevice.OnDevicePrefs
import com.hearth.core.data.session.SessionStore
import com.hearth.core.network.LocalBackendHandler
import com.hearth.core.network.LocalBackendSlot
import com.hearth.core.network.localResponse
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/*
 * 本机后端（端侧模式的「家里的 Hearth」）：App 的每个页面照旧调 /api/v1/...，
 * 连接指向 hearth.local 时由这里就地回答，数据全在手机上——断网、没配对都能用。
 *
 * 已在本机实现：会话与搜索、提醒（增删改、稍后、重复）、记忆、今日简报、快速交代（文字 / 图片）、
 * 后台交代的事（由端侧大脑执行）、本机日历窗口、短信与通知信号入库、离线队列回放、导出。
 * 其余只读接口返回空结果（页面显示空态）；只有家里才能做的写操作（家庭成员、财务导入、自主管家复盘等）
 * 明确返回「需要家里的 Hearth」，不假装成功。
 */
@Singleton
class LocalBackend @Inject constructor(
    @ApplicationContext private val context: Context,
    private val knowledge: LocalKnowledge,
    private val chats: LocalChatStore,
    private val prefs: OnDevicePrefs,
    private val agent: Provider<LocalAgent>,
    private val json: Json,
    private val views: LocalViews,
    private val ingestor: Ingestor,
    private val records: LocalRecords,
    private val backup: LocalBackup,
    slot: LocalBackendSlot,
) : LocalBackendHandler {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val dueFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    init {
        slot.handler = this
    }

    override fun handle(request: Request): Response = runBlocking(Dispatchers.IO) {
        val path = request.url.encodedPath.removePrefix("/api/v1/").trimEnd('/')
        val seg = path.split('/')
        val method = request.method
        val body: JsonObject? = request.body?.let { b ->
            val buf = Buffer()
            b.writeTo(buf)
            runCatching { json.parseToJsonElement(buf.readUtf8()).jsonObject }.getOrNull()
        }
        fun q(name: String) = request.url.queryParameter(name)
        fun ok(e: JsonElement) = localResponse(request, 200, e.toString())

        when {
            path == "me" -> ok(me())
            path == "engines" -> ok(buildJsonObject {
                putJsonArray("engines") { add(buildJsonObject { put("id", "device"); put("isDefault", true); putJsonObject("health") { put("ok", true) } }) }
            })
            path == "stream" -> localResponse(request, 404, NEEDS_HOME)

            // ---- 会话 ----
            path == "conversations" && method == "GET" -> ok(buildJsonObject {
                put("conversations", JsonArray(chats.conversations().map { conv(it.id, it.title, it.createdAt, it.updatedAt) }))
            })
            (path == "conversations" || path == "agent/conversations") && method == "POST" ->
                Instant.now().toString().let { ok(conv(UUID.randomUUID().toString(), null, it, it)) }
            path == "conversations/search" -> ok(search(q("q").orEmpty()))
            seg.size == 3 && seg[0] == "conversations" && seg[2] == "messages" -> ok(buildJsonObject {
                put("messages", JsonArray(chats.messages(seg[1]).map { m ->
                    buildJsonObject {
                        put("id", m.id); put("conversationId", m.conversationId)
                        put("role", if (m.role == com.hearth.core.model.MessageRole.User) "user" else "assistant")
                        put("content", m.content); put("status", m.status.name.lowercase()); put("createdAt", m.createdAt)
                    }
                }))
            })
            seg.size == 3 && seg[0] == "conversations" && seg[2] == "turns" -> {
                chats.appendTurn(seg[1], body.str("input").orEmpty(), body.str("output").orEmpty(), body.str("status") ?: "complete")
                ok(buildJsonObject { put("id", UUID.randomUUID().toString()); put("role", "assistant"); put("content", body.str("output").orEmpty()); put("createdAt", Instant.now().toString()) })
            }

            // ---- 提醒 ----
            path == "reminders" && method == "GET" -> ok(buildJsonObject {
                val all = advanceRepeats()
                val list = if (q("range") == "upcoming") all.filter { it.status == "active" } else all
                put("reminders", JsonArray(list.map(::reminderJson)))
            })
            path == "reminders" && method == "POST" -> {
                val due = runCatching { java.time.LocalDateTime.parse(body.str("due").orEmpty(), dueFmt) }.getOrNull()
                    ?: return@runBlocking localResponse(request, 400, err("bad_due", "时间格式应为 YYYY-MM-DD HH:mm"))
                val r = knowledge.addReminder(body.str("title").orEmpty().ifBlank { "提醒" }, due.atZone(zone).toInstant().toEpochMilli(), body.str("repeat") ?: "none", body.str("note"))
                ok(reminderJson(r))
            }
            seg.size == 2 && seg[0] == "reminders" && method == "PATCH" -> {
                val r = knowledge.reminder(seg[1]) ?: return@runBlocking localResponse(request, 404, err("not_found", "提醒不存在"))
                val snooze = body?.get("snoozeMinutes")?.let { (it as? JsonPrimitive)?.intOrNull }
                knowledge.updateReminder(
                    r.id,
                    title = body.str("title"),
                    status = body.str("status"),
                    dueMillis = snooze?.let { System.currentTimeMillis() + it * 60_000L },
                )
                ok(reminderJson(knowledge.reminder(r.id)!!))
            }

            // ---- 记忆（= 本机笔记） ----
            path == "memories" && method == "GET" -> ok(buildJsonObject { put("memories", JsonArray(memories(q("q").orEmpty()).map(::memoryJson))) })
            path == "memories" && method == "POST" -> ok(memoryJson(saveMemory(null, body.str("content").orEmpty(), body.tags())))
            seg.size == 2 && seg[0] == "memories" && method == "PATCH" -> ok(memoryJson(saveMemory(seg[1], body.str("content").orEmpty(), body.tags())))
            seg.size == 2 && seg[0] == "memories" && method == "DELETE" -> {
                knowledge.deleteId(seg[1])
                ok(JsonObject(emptyMap()))
            }

            // ---- 今天 ----
            path == "calendar" && method == "PUT" -> {
                calendarFile.writeText(body?.toString() ?: "{}")
                ok(JsonObject(emptyMap()))
            }
            path == "calendar" -> ok(buildJsonObject { put("events", calendarEvents((q("days")?.toIntOrNull() ?: 1).toLong())) })

            // ---- 快速交代 ----
            path == "capture" -> ok(capture(body.str("text").orEmpty()))
            path == "capture/image" -> ok(captureImage(body.str("data").orEmpty(), body.str("note")))

            // ---- 交代的事（后台，由端侧大脑执行） ----
            path == "tasks" && method == "GET" -> ok(buildJsonObject { put("tasks", views.tasks()) })
            path == "tasks" && method == "POST" -> ok(views.taskJson(records.get(views.spawnTask(body.str("prompt").orEmpty(), body.str("title")))!!))
            seg.size == 3 && seg[0] == "tasks" && seg[2] == "cancel" -> {
                records.update(seg[1]) { it.copy(status = "cancelled") }
                ok(records.get(seg[1])?.let(views::taskJson) ?: JsonObject(emptyMap()))
            }

            // ---- 信号：短信 / 通知 / 观察 → 进本机知识库，管家可检索 ----
            path == "signals" -> ok(buildJsonObject { put("accepted", ingest(body?.get("signals"), "text", "sender")) })
            path == "observations" -> ok(buildJsonObject { put("accepted", ingest(body?.get("observations"), "text", "capability")) })

            // ---- 离线队列回放：本机就是权威，照单执行 ----
            path == "sync/queue" -> ok(replay(body))
            path == "sync" || path == "mirror" -> ok(buildJsonObject { put("serverTime", Instant.now().toString()) })
            path == "export" -> localResponse(request, 200, export().toString())

            // 事务、待确认、目标、计划、决策、复盘、洞察、档案、财务、管家日志、了解我、卡片、简报、设置、画像……
            // 都由 LocalViews 用本机记录渲染（D14：此前没接上，云端/本机大脑下这些页面一直是空的）
            else -> views.route(path, seg, method, body, ::q)?.let { r -> localResponse(request, r.code, r.body.toString()) }
                ?: fallback(request, path, seg, method)
        }
    }

    /** LocalViews 也不认识的路径：只读接口给空结果（页面显示空态），只有家里能做的写操作如实说明。 */
    private fun fallback(request: Request, path: String, seg: List<String>, method: String): Response {
        fun ok(e: JsonElement) = localResponse(request, 200, e.toString())
        return when {
            method == "GET" -> ok(EMPTY)
            path in NEEDS_HOME_WRITES || seg.firstOrNull() in NEEDS_HOME_PREFIX -> localResponse(request, 409, NEEDS_HOME)
            else -> ok(EMPTY) // 上报、反馈、已读之类：本机记不记都不影响功能
        }
    }

    /** 从备份文件恢复（分享入口调用）。提醒走本机提醒那条路，闹钟随缓存同步重排。 */
    suspend fun restore(root: JsonObject): LocalBackup.Report {
        val existing = knowledge.reminders().map { LocalBackup.reminderKey(it.title, it.dueMillis) }.toSet()
        return backup.restore(root, existing) { t, due, rep, note -> knowledge.addReminder(t, due, rep, note) }
    }

    // ---------------- 各接口 ----------------

    private fun me() = buildJsonObject {
        val s = SessionStore.localSession("我")
        putJsonObject("member") { put("id", s.member.id); put("householdId", s.household.id); put("name", s.member.name); put("role", "admin") }
        putJsonObject("household") { put("id", s.household.id); put("name", s.household.name); put("timezone", s.household.timezone) }
    }


    private fun conv(id: String, title: String?, created: String, updated: String) = buildJsonObject {
        put("id", id); put("engineId", "device"); title?.let { put("title", it) }; put("createdAt", created); put("updatedAt", updated)
    }

    private suspend fun search(q: String) = buildJsonObject {
        val needle = q.trim()
        put("results", JsonArray(if (needle.isEmpty()) emptyList() else chats.conversations().mapNotNull { c ->
            val hit = chats.messages(c.id).firstOrNull { it.content.contains(needle, ignoreCase = true) } ?: return@mapNotNull null
            buildJsonObject {
                put("conversation", conv(c.id, c.title, c.createdAt, c.updatedAt))
                put("snippet", hit.content.snippetAround(needle)); put("at", hit.createdAt)
            }
        }.take(30)))
    }

    /** 重复提醒：过了时间的推进到下一次（服务端原本做的事，本机照做）。 */
    private suspend fun advanceRepeats(): List<LocalReminder> {
        val now = System.currentTimeMillis()
        knowledge.reminders().forEach { r ->
            if (r.status == "active" && r.repeat != "none" && r.dueMillis < now) {
                MirrorRepeat.nextUpcoming(Instant.ofEpochMilli(r.dueMillis).toString(), r.repeat, now, zone)?.let { knowledge.updateReminder(r.id, dueMillis = it) }
            }
        }
        return knowledge.reminders()
    }

    private fun reminderJson(r: LocalReminder) = buildJsonObject {
        put("id", r.id); put("ownerMemberId", "local-me"); put("title", r.title); r.note?.let { put("note", it) }
        put("dueAt", Instant.ofEpochMilli(r.dueMillis).toString()); put("repeat", r.repeat); put("status", r.status)
        put("createdAt", Instant.ofEpochMilli(r.createdAt).toString()); put("updatedAt", Instant.ofEpochMilli(r.updatedAt).toString())
    }

    private suspend fun memories(q: String): List<Chunk> =
        knowledge.bySource("note").filter { q.isBlank() || it.text.contains(q, true) || it.title.contains(q, true) }.sortedByDescending { it.createdAt }

    private suspend fun saveMemory(id: String?, content: String, tags: List<String>): Chunk {
        val now = System.currentTimeMillis()
        val old = id?.let { knowledge.byId(it) }
        val c = Chunk(old?.id ?: "note:${UUID.randomUUID()}", "note", tags.joinToString(" ").ifBlank { "笔记" }, old?.date ?: LocalDate.now(zone).toString(), "private", content.trim(), old?.createdAt ?: now)
        knowledge.put(c)
        knowledge.refreshStats()
        return c
    }

    private fun memoryJson(c: Chunk) = buildJsonObject {
        put("id", c.id); put("ownerMemberId", "local-me"); put("visibility", "private"); put("content", c.text)
        putJsonArray("tags") { c.title.split(' ').filter { it.isNotBlank() && it != "笔记" }.forEach { add(JsonPrimitive(it)) } }
        put("source", "local"); put("createdAt", Instant.ofEpochMilli(c.createdAt).toString()); put("updatedAt", Instant.ofEpochMilli(c.createdAt).toString())
    }

    private val calendarFile get() = File(context.filesDir, "local-calendar.json")

    private fun calendarEvents(days: Long): JsonArray {
        val win = runCatching { json.parseToJsonElement(calendarFile.readText()).jsonObject }.getOrNull() ?: return JsonArray(emptyList())
        val start = LocalDate.now(zone).atStartOfDay(zone).toInstant()
        val end = start.plusSeconds(days * 86_400)
        return JsonArray((win["events"] as? JsonArray).orEmpty().filter { e ->
            val at = runCatching { Instant.parse((e as JsonObject).str("startAt")) }.getOrNull() ?: return@filter false
            !at.isBefore(start) && at.isBefore(end)
        })
    }

    private suspend fun capture(text: String): JsonObject {
        val t = text.trim()
        val parsed = QuickReminderParser.parse(t, ZonedDateTime.now(zone), zone)
        if (parsed != null) {
            val r = knowledge.addReminder(parsed.title, parsed.dueAt.toInstant().toEpochMilli(), parsed.repeat.name.lowercase())
            return buildJsonObject {
                put("kind", "reminder"); putJsonObject("matter") { put("id", r.id); put("title", r.title) }
                put("dueAt", Instant.ofEpochMilli(r.dueMillis).toString()); put("repeat", r.repeat)
            }
        }
        return views.capture(t)
    }

    private suspend fun captureImage(b64: String, note: String?): JsonObject {
        val transcript = runCatching {
            agent.get().oneShot("把这张图里有用的信息整理成一两句话：是什么、金额、日期或截止时间、需要我做什么。只输出整理后的内容。${note?.let { "\n主人补充：$it" }.orEmpty()}", listOf(b64))
        }.getOrElse { e -> return buildJsonObject { put("kind", "error"); put("transcript", "看图失败：${e.message}") } }
        return capture(transcript).let { r -> JsonObject(r + ("transcript" to JsonPrimitive(transcript))) }
    }

    // ---- 信号与队列 ----

    private suspend fun ingest(arr: JsonElement?, textKey: String, fromKey: String): Int {
        var n = 0
        (arr as? JsonArray).orEmpty().forEach { e ->
            val o = e as? JsonObject ?: return@forEach
            val text = o.str(textKey)?.takeIf { it.length >= 4 } ?: return@forEach
            val src = when (o.str("source")) { "sms" -> "sms"; "screen" -> "screen"; else -> "notification" }
            val r = ingestor.ingest(RawItem(src, o.str(fromKey) ?: o.str("source"), text, ref = o.str("title") ?: o.str("sender")))
            if (!r.dropped) n++
        }
        return n
    }
    private suspend fun replay(body: JsonObject?): JsonObject {
        val results = (body?.get("ops") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { op ->
            val id = op.str("clientOpId").orEmpty()
            val p = op["payload"] as? JsonObject
            val status = runCatching {
                when (op.str("kind")) {
                    "reminder" -> {
                        val due = java.time.LocalDateTime.parse(p.str("due").orEmpty(), dueFmt)
                        knowledge.addReminder(p.str("title").orEmpty().ifBlank { "提醒" }, due.atZone(zone).toInstant().toEpochMilli(), p.str("repeat") ?: "none", p.str("note"))
                        "applied"
                    }
                    "capture" -> { capture(p.str("text").orEmpty()); "applied" }
                    else -> "ignored"
                }
            }.getOrDefault("failed")
            buildJsonObject { put("clientOpId", id); put("status", status) }
        }
        return buildJsonObject { put("serverTime", Instant.now().toString()); put("results", JsonArray(results)) }
    }

    /** 完整备份（「导出我的数据」和家里的加密备份共用）。 */
    suspend fun exportBackup(): JsonObject = export()

    private suspend fun export() = buildJsonObject {
        put("exportedAt", Instant.now().toString())
        put("version", LocalBackup.VERSION)
        // 完整备份（V3 6.1）：全部资料（日记、屏幕记忆、短信通知、笔记）也带上，换机后「分享给 Hearth」即可恢复
        put("chunks", backup.chunksJson())
        put("records", records.exportAll())
        put("reminders", JsonArray(knowledge.reminders().map(::reminderJson)))
        put("notes", JsonArray(knowledge.bySource("note").map(::memoryJson)))
        put("conversations", JsonArray(chats.conversations().map { c ->
            buildJsonObject {
                put("id", c.id); put("title", c.title ?: "")
                put("messages", JsonArray(chats.messages(c.id).map { m -> buildJsonObject { put("role", m.role.name.lowercase()); put("content", m.content); put("at", m.createdAt) } }))
            }
        }))
    }

    // ---------------- 工具 ----------------

    private fun JsonObject?.str(k: String): String? = (this?.get(k) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    private fun JsonObject?.tags(): List<String> = (this?.get("tags") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    private fun String.snippetAround(n: String): String {
        val i = indexOf(n, ignoreCase = true).coerceAtLeast(0)
        return substring((i - 20).coerceAtLeast(0), (i + n.length + 40).coerceAtMost(length))
    }
    private fun err(code: String, msg: String) = """{"error":{"code":"$code","message":"$msg"}}"""

    companion object {
        /** 列表型响应的必填字段都给空值：没在本机实现的只读接口，页面照常显示空态而不是报错。 */
        private val EMPTY: JsonObject = buildJsonObject {
            listOf(
                "entries", "capabilities", "conversations", "engines", "confirmations", "matters", "members", "memories", "messages",
                "providers", "items", "facts", "reminders", "fields", "results", "domains", "runs", "notes", "wakes", "tasks", "plans",
                "goals", "events", "cards", "insights", "decisions", "reviews", "traits", "commands", "budgets", "devices", "subjects",
            ).forEach { putJsonArray(it) {} }
            put("serverTime", Instant.EPOCH.toString())
            put("atHome", false)
            put("accepted", 0)
            put("enabled", false)
        }
        private const val NEEDS_HOME = """{"error":{"code":"needs_home","message":"这项功能需要家里的 Hearth：设置 → 大脑与模型与手机直连 → 大脑 选「家里」"}}"""
        /** 只有家里能做的写操作 */
        private val NEEDS_HOME_WRITES = setOf("members", "pair/redeem", "steward/reset", "steward/wake", "advice", "autonomy/upgrade")
        private val NEEDS_HOME_PREFIX = setOf("advice")
    }
}
