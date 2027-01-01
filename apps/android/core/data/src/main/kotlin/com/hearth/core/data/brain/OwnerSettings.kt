package com.hearth.core.data.brain

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.inject.Inject
import javax.inject.Singleton

/** 主人在「助手 / 设置」里定的东西：管家名字与风格、免打扰时段、每天最多推几条、主动程度、暂停。 */
data class OwnerPrefs(
    val name: String = "Hearth",
    val style: String = "concise",
    val emoji: String? = null,
    val extra: String? = null,
    val since: String? = null,
    val quietStart: String = "22:30",
    val quietEnd: String = "07:00",
    val dailyLimit: Int = ValueRules.MAX_PUSH_PER_DAY,
    /** quiet / balanced / active */
    val proactivity: String = "balanced",
    /** 暂停到何时：ISO 时间，或 "forever"；null 表示没暂停 */
    val pausedUntil: String? = null,
) {
    /** 主动程度换算成每天的推送上限：安静最多 2 条，积极多给 2 条。 */
    fun pushLimit(): Int = when (proactivity) {
        "quiet" -> minOf(dailyLimit, 2)
        "active" -> dailyLimit + 2
        else -> dailyLimit
    }.coerceIn(0, 20)

    fun paused(nowMillis: Long): Boolean = when (val p = pausedUntil) {
        null -> false
        "forever" -> true
        else -> runCatching { Instant.parse(p).toEpochMilli() > nowMillis }.getOrDefault(false)
    }

    fun quiet(now: ZonedDateTime): Boolean = OwnerPrefsRules.inWindow(now.toLocalTime(), quietStart, quietEnd)
}

/** 纯规则（单测见 BrainRulesTest）。 */
object OwnerPrefsRules {
    /** 时间是否落在 [start, end) 里；跨午夜的窗口（22:30–07:00）也成立。时间写错按默认 22:30–07:00。 */
    fun inWindow(t: LocalTime, start: String, end: String): Boolean {
        val s = parse(start) ?: LocalTime.of(22, 30)
        val e = parse(end) ?: LocalTime.of(7, 0)
        if (s == e) return false
        return if (s < e) !t.isBefore(s) && t.isBefore(e) else !t.isBefore(s) || t.isBefore(e)
    }

    private fun parse(s: String): LocalTime? = runCatching { LocalTime.parse(s.trim().padStart(5, '0')) }.getOrNull()

    /**
     * 设置页的「暂停」：分钟数 / "today"（到今晚 24 点）/ "forever" / null（恢复）。
     * 返回新的 pausedUntil；参数不认识时保持原样。
     */
    fun pauseUntil(pause: JsonElement, now: ZonedDateTime, current: String?): String? = when {
        pause is JsonNull -> null
        pause is JsonPrimitive && pause.isString && pause.content == "forever" -> "forever"
        pause is JsonPrimitive && pause.isString && pause.content == "today" ->
            now.toLocalDate().plusDays(1).atStartOfDay(now.zone).toInstant().toString()
        pause is JsonPrimitive && pause.longOrNull != null -> now.plusMinutes(pause.longOrNull!!.coerceIn(1, 7 * 24 * 60)).toInstant().toString()
        else -> current
    }
}

/**
 * 主人设置的本机存储（端侧模式下「设置」接口的权威）。存在 LocalRecords 的一条固定记录里，
 * 随导出一起备份；价值闸每次推送前读它，所以改了立刻生效。
 */
@Singleton
class OwnerSettings @Inject constructor(private val records: LocalRecords) {
    @Volatile private var cache: OwnerPrefs? = null

    suspend fun current(): OwnerPrefs {
        cache?.let { return it }
        val r = records.get(ID)
        val p = if (r == null) OwnerPrefs(since = LocalDate.now().toString()).also { save(it) } else fromJson(r.data)
        cache = p
        return p
    }

    /** 设置页的部分更新：只改带了的字段。 */
    suspend fun patch(body: JsonObject?, zone: ZoneId = ZoneId.systemDefault()): OwnerPrefs {
        var p = current()
        (body?.get("persona") as? JsonObject)?.let { o ->
            p = p.copy(
                name = o.str("name")?.trim()?.take(20)?.ifBlank { null } ?: p.name,
                style = o.str("style") ?: p.style,
                emoji = if (o.containsKey("emoji")) o.str("emoji") else p.emoji,
                extra = if (o.containsKey("extra")) o.str("extra")?.take(200) else p.extra,
            )
        }
        (body?.get("butlerPrefs") as? JsonObject)?.let { o ->
            p = p.copy(
                quietStart = o.str("quietStart") ?: p.quietStart,
                quietEnd = o.str("quietEnd") ?: p.quietEnd,
                dailyLimit = (o["dailyLimit"] as? JsonPrimitive)?.intOrNull?.coerceIn(0, 20) ?: p.dailyLimit,
                proactivity = o.str("proactivity")?.takeIf { it in setOf("quiet", "balanced", "active") } ?: p.proactivity,
            )
        }
        body?.get("pause")?.let { p = p.copy(pausedUntil = OwnerPrefsRules.pauseUntil(it, ZonedDateTime.now(zone), p.pausedUntil)) }
        save(p)
        return p
    }

    private suspend fun save(p: OwnerPrefs) {
        records.upsert(Rec(ID, KIND, "active", "主人设置", source = "owner", data = toJson(p)))
        cache = p
    }

    companion object {
        const val ID = "owner-settings"
        const val KIND = "setting"

        fun toJson(p: OwnerPrefs): JsonObject = buildJsonObject {
            put("name", p.name); put("style", p.style); p.emoji?.let { put("emoji", it) }; p.extra?.let { put("extra", it) }
            p.since?.let { put("since", it) }
            put("quietStart", p.quietStart); put("quietEnd", p.quietEnd); put("dailyLimit", p.dailyLimit); put("proactivity", p.proactivity)
            p.pausedUntil?.let { put("pausedUntil", it) }
        }

        fun fromJson(o: JsonObject): OwnerPrefs {
            val d = OwnerPrefs()
            return OwnerPrefs(
                name = o.str("name") ?: d.name, style = o.str("style") ?: d.style, emoji = o.str("emoji"), extra = o.str("extra"), since = o.str("since"),
                quietStart = o.str("quietStart") ?: d.quietStart, quietEnd = o.str("quietEnd") ?: d.quietEnd,
                dailyLimit = (o["dailyLimit"] as? JsonPrimitive)?.intOrNull ?: d.dailyLimit,
                proactivity = o.str("proactivity") ?: d.proactivity, pausedUntil = o.str("pausedUntil"),
            )
        }

        /** 渲染成 App 的 Settings 结构（GET/PUT /settings 共用）。 */
        fun settingsJson(p: OwnerPrefs): JsonObject = buildJsonObject {
            put("defaultEngine", "device"); put("localOnly", true); put("deviceAgentScope", "all")
            put("persona", buildJsonObject {
                put("name", p.name); put("style", p.style); p.emoji?.let { put("emoji", it) }; p.extra?.let { put("extra", it) }; p.since?.let { put("since", it) }
            })
            put("butlerPrefs", buildJsonObject {
                put("quietStart", p.quietStart); put("quietEnd", p.quietEnd); put("dailyLimit", p.dailyLimit); put("proactivity", p.proactivity)
            })
            p.pausedUntil?.let { put("pausedUntil", it) }
        }

        private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    }
}
