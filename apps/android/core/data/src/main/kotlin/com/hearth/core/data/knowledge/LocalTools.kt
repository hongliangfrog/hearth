package com.hearth.core.data.knowledge

import com.hearth.core.data.ondevice.LocalLlmServer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** 本机闹钟由 App 模块实现（AlarmManager + 通知），core/data 只依赖这个接口。 */
interface LocalAlarmScheduler {
    fun schedule(id: String, title: String, atMillis: Long)
    fun cancel(id: String)
    /** 回读校验：系统里这颗闹钟是否真的排上了 */
    fun isScheduled(id: String): Boolean
}

/** 一次工具执行的结果。ok=false 时 text 是给模型看的失败原因，回复里必须如实转告。 */
/** stop = 这一轮到此为止（比如向主人提问，等回复）；undo = 撤销所需信息，写进审计。 */
data class ToolOutcome(val ok: Boolean, val text: String, val done: String? = null, val stop: Boolean = false, val undo: JsonObject? = null, /** 放进「待确认」的那条记录（提议） */ val pendingId: String? = null)

/*
 * 端侧管家的本地工具集（ONDEVICE §5.4–5.5，TODO P4-1）。
 *
 * 原则：少而准（2B 模型工具越多越容易调错）、参数扁平、写操作回读校验。
 * 付款、发消息不在工具里（硬规则：只走到确认页，由家里的管家或主人完成）。
 */
@Singleton
class LocalTools @Inject constructor(
    private val knowledge: LocalKnowledge,
    private val alarms: LocalAlarmScheduler,
    private val server: LocalLlmServer,
    private val reminders: com.hearth.core.data.repository.ReminderRepository,
) {
    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private fun fmtMillis(m: Long) = java.time.Instant.ofEpochMilli(m).atZone(java.time.ZoneId.systemDefault()).format(fmt)

    /** OpenAI function 定义。按问题挑子集（TinyAgent 做法），每轮最多给 4 个。 */
    fun definitions(query: String): List<JsonObject> {
        val wantReminder = Regex("提醒|闹钟|叫我|别忘|记得|几点|明[天早晚]|后天|下周").containsMatchIn(query)
        val wantList = Regex("有哪些提醒|提醒列表|待办|还有什么事|删[掉除]|取消").containsMatchIn(query)
        val wantNote = Regex("记[住下一]|帮我记|备忘|别忘了").containsMatchIn(query)
        val names = buildList {
            add("knowledge_search")
            if (wantReminder || wantList) { add("reminder_create"); add("reminder_list") }
            if (wantList) add("reminder_delete")
            if (wantNote || !wantReminder) add("note_save")
        }.distinct().take(4)
        return names.mapNotNull(DEFS::get)
    }

    suspend fun run(name: String, args: JsonObject, zone: ZoneId, maxSensitivity: String = "private"): ToolOutcome = when (name) {
        "knowledge_search" -> search(args.str("query").orEmpty(), args.str("source"), zone, maxSensitivity = maxSensitivity)
        "note_save" -> saveNote(args.str("content").orEmpty(), zone)
        "reminder_create" -> createReminder(args.str("title").orEmpty(), args.str("due").orEmpty(), zone, repeatOf(args.str("repeat")))
        "reminder_list" -> listReminders()
        "reminder_delete" -> deleteReminder(args.str("id").orEmpty())
        else -> ToolOutcome(false, "没有这个工具：$name")
    }

    suspend fun search(query: String, source: String?, zone: ZoneId, k: Int = 5, maxSensitivity: String = "private", perHit: Int = 320, maxChars: Int = 1600): ToolOutcome {
        if (query.isBlank()) return ToolOutcome(false, "query 不能为空")
        val vec = server.embed(listOf(query))?.firstOrNull()
        val sources = when (source) {
            "journal", "screen", "note", "signal" -> setOf(source)
            else -> null
        }
        if (vec == null) android.util.Log.w("ODA", "embed unavailable, keyword fallback")
        val hits = usableHits(knowledge.search(query, vec, LocalDate.now(zone), k, sources, maxSensitivity), vec != null)
        if (hits.isEmpty()) return ToolOutcome(true, if (vec == null) "按关键词没有找到相关内容（语义检索暂时不可用，换个说法再查一次可能能找到）。" else "本机资料里没有找到相关内容。")
        return ToolOutcome(true, render(hits, maxChars, Keywords.terms(query), perHit, query))
    }

    suspend fun saveNote(content: String, zone: ZoneId): ToolOutcome {
        val text = content.trim()
        if (text.length < 2) return ToolOutcome(false, "content 太短")
        val vec = server.embed(listOf(text))?.firstOrNull()
        val today = LocalDate.now(zone).toString()
        val c = Chunk("note:${UUID.randomUUID()}", "note", "笔记", today, "private", text.take(2000), System.currentTimeMillis(), vec)
        knowledge.put(c)
        knowledge.refreshStats()
        return ToolOutcome(true, "已记下（$today）：$text", done = "记下：${text.take(40)}", undo = buildJsonObject { put("op", "delete_chunk"); put("id", c.id) })
    }

    suspend fun createReminder(title: String, due: String, zone: ZoneId, repeat: com.hearth.core.model.Repeat = com.hearth.core.model.Repeat.None): ToolOutcome {
        val t = title.trim()
        if (t.isEmpty()) return ToolOutcome(false, "title 不能为空")
        val at = parseDue(due) ?: return ToolOutcome(false, "due 格式应为 YYYY-MM-DD HH:mm，收到：$due")
        val millis = at.atZone(zone).toInstant().toEpochMilli()
        if (millis <= System.currentTimeMillis()) return ToolOutcome(false, "提醒时间 ${at.format(fmt)} 已经过去了，请确认日期")
        // 同一时间、同一件事已经有一条在等着响：不再建第二条（主人说了两遍、或换个对话又说一遍）
        knowledge.upcomingReminders(200).firstOrNull { it.title == t && kotlin.math.abs(it.dueMillis - millis) < 60_000L }?.let { r ->
            return ToolOutcome(true, "这条提醒已经有了：${r.title}，${at.format(fmt)}（id=${r.id.take(8)}），没有重复建", done = "提醒已存在：${r.title} ${at.format(fmt)}")
        }
        // 走与「任务」页同一条路：本机后端落库 → Room 缓存 → 本机闹钟（任务页立刻能看到、能完成、能稍后）
        val r = reminders.create(t, at.format(fmt), repeat, null).getOrElse { e -> return ToolOutcome(false, "提醒没有保存成功：${e.message}") }
        alarms.schedule(r.id, r.title, millis)
        // 回读校验：缓存里有、系统闹钟也排上了，才算办成
        val stored = reminders.activeCached().any { it.id == r.id }
        val armed = alarms.isScheduled(r.id)
        if (!stored || !armed) {
            reminders.setStatus(r.id, com.hearth.core.model.ReminderStatus.Cancelled)
            alarms.cancel(r.id)
            return ToolOutcome(false, "提醒没有设置成功（${if (!stored) "本机保存失败" else "系统闹钟没有排上，可能缺少精确闹钟权限"}）")
        }
        val rep = repeatLabel(repeat.name.lowercase())
        return ToolOutcome(true, "已设置提醒：${r.title}，${at.format(fmt)}$rep（id=${r.id.take(8)}）", done = "提醒：${r.title} ${at.format(fmt)}$rep", undo = buildJsonObject { put("op", "cancel_reminder"); put("id", r.id) })
    }

    suspend fun listReminders(): ToolOutcome {
        val list = knowledge.upcomingReminders()
        if (list.isEmpty()) return ToolOutcome(true, "没有待响的提醒。")
        return ToolOutcome(true, list.joinToString("\n") { "- ${it.dueLocal} ${it.title}${repeatLabel(it.repeat)}（id=${it.id.take(8)}）" })
    }

    /** 删提醒：参数可以是 id 前缀，也可以是标题里的词（D5）。多个匹配不删，列出来让模型确认。 */
    suspend fun deleteReminder(idOrTitle: String): ToolOutcome {
        val all = knowledge.upcomingReminders(200)
        val r = when (val m = ReminderMatch.pick(all.map { it.id to it.title }, idOrTitle)) {
            is ReminderMatch.Result.One -> all.first { it.id == m.id }
            is ReminderMatch.Result.None -> return ToolOutcome(false, if (all.isEmpty()) "现在没有待响的提醒" else "没找到「$idOrTitle」对应的提醒。现有提醒：\n" + all.take(8).joinToString("\n") { "- ${fmtMillis(it.dueMillis)} ${it.title}（id=${it.id.take(8)}）" })
            is ReminderMatch.Result.Many -> return ToolOutcome(false, "有 ${m.ids.size} 条提醒都对得上「$idOrTitle」，没有删。请问主人删哪一条：\n" +
                all.filter { it.id in m.ids }.joinToString("\n") { "- ${fmtMillis(it.dueMillis)} ${it.title}（id=${it.id.take(8)}）" })
        }
        reminders.setStatus(r.id, com.hearth.core.model.ReminderStatus.Cancelled).getOrElse { e -> return ToolOutcome(false, "删除失败：${e.message}") }
        alarms.cancel(r.id)
        return ToolOutcome(true, "已取消提醒：${r.title}", done = "取消提醒：${r.title}")
    }

    private fun parseDue(s: String): LocalDateTime? {
        val norm = s.trim().replace('T', ' ').replace('/', '-').take(16)
        return runCatching { LocalDateTime.parse(norm, fmt) }.getOrNull()
            ?: runCatching { LocalDate.parse(norm.take(10)).atTime(9, 0) }.getOrNull()
    }

    companion object {
        /** 给模型和主人看的重复说明：「，每年」；不重复为空。 */
        fun repeatLabel(repeat: String?): String = when (repeat?.lowercase()) {
            "daily" -> "，每天"; "weekly" -> "，每周"; "monthly" -> "，每月"; "yearly" -> "，每年"; else -> ""
        }

        /** 工具参数里的 repeat（none / daily / weekly / monthly / yearly，也认中文）→ Repeat；认不出按不重复。 */
        fun repeatOf(v: String?): com.hearth.core.model.Repeat = when (v?.trim()?.lowercase()) {
            "daily", "每天", "每日" -> com.hearth.core.model.Repeat.Daily
            "weekly", "每周" -> com.hearth.core.model.Repeat.Weekly
            "monthly", "每月" -> com.hearth.core.model.Repeat.Monthly
            "yearly", "annually", "每年" -> com.hearth.core.model.Repeat.Yearly
            else -> com.hearth.core.model.Repeat.None
        }

        private val SOURCE_LABEL = mapOf("journal" to "日记", "screen" to "屏幕记忆", "note" to "笔记", "signal" to "短信通知")

        fun sourceLabel(c: Chunk): String = when (c.source) {
            "screen" -> "屏幕记忆·${c.title}"
            else -> SOURCE_LABEL[c.source] ?: c.source
        }

        /**
         * 工具返回给模型的资料：每条先按问题挑相关的行（表格按行），再限长。
         * 以前是整段原文首尾相接、总长一刀切，后几条资料常被截掉，答案就漏了。
         */
        fun render(hits: List<Hit>, maxChars: Int = 1600, terms: List<String> = emptyList(), perHit: Int = maxChars, query: String = ""): String = buildString {
            var used = 0
            hits.forEachIndexed { i, h ->
                val body = if (terms.isEmpty()) h.chunk.text else excerpt(h.chunk.text, terms, perHit, query)
                val line = "【${h.chunk.date} · ${sourceLabel(h.chunk)}】" + body.replace('\n', ' ')
                val cut = line.take((maxChars - used).coerceAtLeast(0))
                if (cut.isEmpty()) return@buildString
                appendLine(cut)
                used += cut.length
            }
        }.trimEnd()

        private val LISTING = Regex("哪些|列一下|列出|列了|都有|所有|全部|清单|几项|几条|几件|有什么")

        /**
         * 日记里的表格一行一件事（D7）：问的是其中一件（「纳瓦尔的建议」），就只给表头和对得上的行，
         * 其余行略去并注明——模型看到同表的「易筋经」「消化期」就会顺手写进回答。
         * 问「有哪些」这类列举题不动（要列全）；一行都对不上、或全都对得上也不动。纯函数，可单测。
         */
        fun focusTable(lines: List<String>, terms: List<String>, query: String): List<String> {
            if (terms.isEmpty() || LISTING.containsMatchIn(query)) return lines
            val isRow = { l: String -> l.startsWith("|") && !l.matches(Regex("^\\|[\\s:|-]+\\|?$")) }
            val rows = lines.indices.filter { isRow(lines[it]) }
            if (rows.size < 3) return lines
            val header = rows.first()
            val data = rows.drop(1)
            // 只认明确对得上的行（分数 ≥ 0.3）；只是零星两字片段沾边（「关系」）不算——那种题要看整张表
            val hit = data.filter { Keywords.score(terms, lines[it]) >= 0.3 }
            if (hit.isEmpty() || hit.size == data.size) return lines
            val drop = data.toSet() - hit.toSet()
            return lines.filterIndexed { i, _ -> i !in drop } + "（表里其余 ${drop.size} 行与问题无关，已略）"
        }

        /**
         * 资料摘取（对话预取与工具检索共用）：以和问题最相关的行为锚点，取锚点前 1 行 + 往后连续的若干行。
         * 清单、表格往往只有开头几项和问题字面相关，按行零散挑会把后面的项丢掉；连续窗口不会。
         * 有删节时在末尾标「（本段有删节）」，模型据此判断要不要再查。与 scripts/oda/pc_quality.py 的 excerpt 一致。
         */
        fun excerpt(text: String, terms: List<String>, max: Int, query: String = ""): String {
            val lines = focusTable(text.lines().map { it.trim() }.filter { it.isNotEmpty() }, terms, query)
            if (lines.sumOf { it.length + 1 } <= max) return lines.joinToString("\n")
            val scores = lines.map { Keywords.score(terms, it) }
            val anchors = scores.indices.filter { scores[it] > 0 }.sortedByDescending { scores[it] }.take(3).ifEmpty { listOf(0) }
            val chosen = sortedSetOf<Int>()
            var used = 0
            fun take(i: Int): Boolean {
                if (i !in lines.indices || i in chosen) return true
                if (used + lines[i].length + 1 > max) return false
                chosen += i; used += lines[i].length + 1
                return true
            }
            val share = max / anchors.size
            for (a in anchors) {
                val start = used
                take(a)
                // 前一行是表头、小标题这类短行才带上（长的上下文会挤掉锚点后面的内容）
                if (a > 0 && lines[a - 1].length <= 80) take(a - 1)
                var j = a + 1
                while (j < lines.size && used - start < share && take(j)) j++
            }
            var k = 0
            while (k < lines.size && take(k)) k++
            val out = StringBuilder()
            var prev = -2
            for (i in chosen) {
                if (prev >= 0 && i != prev + 1) out.append("\n…")
                if (out.isNotEmpty()) out.append('\n')
                out.append(lines[i]); prev = i
            }
            if (chosen.size < lines.size) out.append("\n（本段有删节）")
            return out.toString()
        }

        private fun fn(name: String, desc: String, props: Map<String, String>, required: List<String>) = buildJsonObject {
            put("name", name)
            put("description", desc)
            putJsonObject("parameters") {
                put("type", "object")
                putJsonObject("properties") {
                    props.forEach { (k, d) -> putJsonObject(k) { put("type", "string"); put("description", d) } }
                }
                put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
            }
        }

        val DEFS: Map<String, JsonObject> = mapOf(
            "knowledge_search" to fn(
                "knowledge_search", "在主人的日记、屏幕记忆和笔记里查资料。回答涉及主人过去的事时先查。",
                mapOf("query" to "要查的内容，保留时间说法，如「国庆去哪了」", "source" to "可选：journal / screen / note / all"),
                listOf("query"),
            ),
            "note_save" to fn("note_save", "把主人让你记住的事存下来。", mapOf("content" to "要记住的内容，一句完整的话"), listOf("content")),
            "reminder_create" to fn(
                "reminder_create", "在这台手机上设一个到点提醒（会响铃通知）。",
                mapOf("title" to "提醒内容", "due" to "本地时间，格式 YYYY-MM-DD HH:mm", "repeat" to "none / daily / weekly / monthly / yearly，可不填"),
                listOf("title", "due"),
            ),
            "reminder_list" to fn("reminder_list", "列出这台手机上还没响的提醒。", emptyMap(), emptyList()),
            "reminder_delete" to fn("reminder_delete", "删除一条提醒（id 来自 reminder_list）。", mapOf("id" to "提醒 id 的前 8 位"), listOf("id")),
        )

        private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
    }
}
