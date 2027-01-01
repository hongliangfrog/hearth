package com.hearth.core.data.local

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 这台手机调用模型的记录（只存在手机上，不上传）：每次 chat/completions 记一行——时间、模型、发到哪台主机、
 * token 数、用时、结果、用途。没有任何对话内容。
 *
 * 端侧模式下「设置 → 出网记录」和「用量」读这里。以前这两页只认家里的 Hearth，端侧模式下一直显示
 * 「所有问题都在家里处理」和 0 次调用，和实际（每个问题都发给云端千问）对不上（2026-11-01 真机自测发现）。
 *
 * 两个文件：calls.jsonl 留最近 [KEEP] 次（出网记录逐条列）；days.json 按天累计（用量算今天和本月，留 [KEEP_DAYS] 天）。
 */
@Singleton
class EgressLog @Inject constructor(@ApplicationContext private val context: Context) {
    data class Call(
        val at: Long,
        val model: String,
        /** 发到的主机名；本机模型是 127.0.0.1 */
        val host: String,
        val cloud: Boolean,
        val tokensIn: Long,
        val tokensOut: Long,
        val ms: Long,
        /** ok / failed / stopped */
        val result: String,
        /** chat（对话，带工具）/ search（联网搜索）/ other（选人、小结、整理、看图等一次性调用） */
        val purpose: String,
    )

    private val dir: File get() = File(context.filesDir, "egress")
    private val callsFile: File get() = File(dir, "calls.jsonl")
    private val daysFile: File get() = File(dir, "days.json")

    @Synchronized
    fun record(c: Call) {
        runCatching {
            dir.mkdirs()
            val f = callsFile
            f.appendText(lineOf(c) + "\n")
            if (f.length() > TRIM_BYTES) f.writeText(f.readLines().filter { it.isNotBlank() }.takeLast(KEEP).joinToString("\n", postfix = "\n"))
            val day = Instant.ofEpochMilli(c.at).atZone(ZoneId.systemDefault()).toLocalDate()
            daysFile.writeText(addToDays(readDays(), day, c).toString())
        }
    }

    /** 最近的调用，新的在前。 */
    @Synchronized
    fun recent(limit: Int = 200): List<Call> = runCatching {
        callsFile.takeIf { it.exists() }?.readLines().orEmpty().asReversed().asSequence().mapNotNull { parse(it) }.take(limit).toList()
    }.getOrDefault(emptyList())

    /** 「用量」页要的 JSON（和家里 /api/v1/usage 同形：today、month、budgets）。 */
    @Synchronized
    fun usageJson(today: LocalDate = LocalDate.now(ZoneId.systemDefault())): JsonObject = usageOf(readDays(), today)

    private fun readDays(): JsonObject =
        runCatching { Json.parseToJsonElement(daysFile.readText()).jsonObject }.getOrDefault(JsonObject(emptyMap()))

    companion object {
        const val KEEP = 500
        const val KEEP_DAYS = 62
        private const val TRIM_BYTES = 120_000L
        val PURPOSE_LABEL = linkedMapOf("chat" to "对话", "search" to "联网搜索", "other" to "选人、小结、整理、看图")

        fun lineOf(c: Call): String = buildJsonObject {
            put("at", c.at); put("model", c.model.take(80)); put("host", c.host.take(80)); put("cloud", c.cloud)
            put("in", c.tokensIn); put("out", c.tokensOut); put("ms", c.ms); put("r", c.result); put("p", c.purpose)
        }.toString()

        fun parse(line: String): Call? = runCatching {
            val o = Json.parseToJsonElement(line).jsonObject
            fun s(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
            fun n(k: String) = (o[k] as? JsonPrimitive)?.longOrNull ?: 0L
            Call(n("at"), s("model").orEmpty(), s("host").orEmpty(), (o["cloud"] as? JsonPrimitive)?.booleanOrNull ?: true, n("in"), n("out"), n("ms"), s("r") ?: "ok", s("p") ?: "other")
        }.getOrNull()

        /** 按天累计：{"2026-11-01": {"calls": 3, "tokens": 900, "cloud": 3, "p": {"chat": [2, 700], ...}}}，只留最近 [KEEP_DAYS] 天。 */
        fun addToDays(days: JsonObject, day: LocalDate, c: Call): JsonObject {
            val key = day.toString()
            val old = days[key] as? JsonObject
            fun n(o: JsonObject?, k: String) = (o?.get(k) as? JsonPrimitive)?.longOrNull ?: 0L
            val tokens = c.tokensIn + c.tokensOut
            val oldP = old?.get("p") as? JsonObject
            val p = (oldP?.keys.orEmpty() + c.purpose).associateWith { k ->
                val pair = (oldP?.get(k) as? JsonArray)?.map { (it as? JsonPrimitive)?.longOrNull ?: 0L }.orEmpty()
                val calls = pair.getOrElse(0) { 0L }
                val used = pair.getOrElse(1) { 0L }
                if (k == c.purpose) listOf(calls + 1, used + tokens) else listOf(calls, used)
            }
            val entry = buildJsonObject {
                put("calls", n(old, "calls") + 1)
                put("tokens", n(old, "tokens") + tokens)
                put("cloud", n(old, "cloud") + if (c.cloud) 1 else 0)
                putJsonObject("p") { p.forEach { (k, v) -> putJsonArray(k) { v.forEach { add(JsonPrimitive(it)) } } } }
            }
            val cutoff = day.minusDays(KEEP_DAYS.toLong()).toString()
            return JsonObject((days + (key to entry)).filterKeys { it > cutoff }.toSortedMap())
        }

        fun usageOf(days: JsonObject, today: LocalDate): JsonObject {
            fun period(keys: List<String>): JsonObject {
                val rows = keys.mapNotNull { days[it] as? JsonObject }
                fun sum(k: String) = rows.sumOf { (it[k] as? JsonPrimitive)?.longOrNull ?: 0L }
                val byPurpose = PURPOSE_LABEL.mapNotNull { (id, label) ->
                    val pairs = rows.mapNotNull { (it["p"] as? JsonObject)?.get(id) as? JsonArray }
                    val calls = pairs.sumOf { (it.getOrNull(0) as? JsonPrimitive)?.longOrNull ?: 0L }
                    if (calls == 0L) null else buildJsonObject {
                        put("purpose", id); put("label", label); put("calls", calls); put("tokens", pairs.sumOf { (it.getOrNull(1) as? JsonPrimitive)?.longOrNull ?: 0L })
                    }
                }
                return buildJsonObject {
                    put("calls", sum("calls")); put("tokens", sum("tokens")); put("cloudCalls", sum("cloud"))
                    put("byPurpose", JsonArray(byPurpose))
                }
            }
            val month = today.withDayOfMonth(1)
            val monthKeys = generateSequence(month) { it.plusDays(1) }.takeWhile { !it.isAfter(today) }.map { it.toString() }.toList()
            return buildJsonObject {
                put("today", period(listOf(today.toString())))
                put("month", period(monthKeys))
                putJsonArray("budgets") {}
            }
        }

        /** 出网记录页要的条目（和家里 /api/v1/audit 同形）。cloudOnly：只列发到云端的。 */
        fun auditEntries(calls: List<Call>, cloudOnly: Boolean): JsonArray = JsonArray(calls.filter { !cloudOnly || it.cloud }.mapIndexed { i, c ->
            buildJsonObject {
                // 列表的 key：并行的几次调用可能同一毫秒开始，带上序号保证不重复
                put("id", "egress-$i-${c.at}")
                put("ts", Instant.ofEpochMilli(c.at).toString())
                put("actor", "local-me")
                put("action", if (c.purpose == "search") "llm.search" else "llm.chat")
                put("decision", when (c.result) { "ok" -> "ok"; "stopped" -> "中途停止"; else -> "失败" })
                put("target", PURPOSE_LABEL[c.purpose] ?: c.purpose)
                put("provider", c.host)
                put("model", c.model)
                if (c.tokensIn + c.tokensOut > 0) { put("tokensIn", c.tokensIn); put("tokensOut", c.tokensOut) }
                put("durationMs", c.ms)
            }
        })
    }
}
