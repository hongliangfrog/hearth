package com.hearth.core.data.offline

/*
 * 离线快速记录（docs/R05_PLAN.md W11.3，任务 21.3）。
 *
 * 断网时主人说「明早8点提醒我交研学费」，手机要能自己把这句话变成一条提醒排进队列，
 * 联网后由 OfflineOps 回放给家里的 Hearth —— 建出来的东西与服务端解析同一句话的结果一致。
 *
 * 三道闸：
 *   一、QuickReminderParser 认不出时间或没有触发词 → 不建，交回对话（宁缺勿错）；
 *   二、ToolSchemas 按服务端 reminder_create 的规矩校验一遍，不合规就不入队；
 *   三、入队的 payload 字段与 gateway 的 sync/queue（kind=reminder）一字不差：
 *       title / due("YYYY-MM-DD HH:mm") / repeat / note。
 */

import com.hearth.core.data.sync.OfflineOps
import com.hearth.core.model.Repeat
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** 一句话离线落地的结果。 */
sealed interface OfflineCapture {
    /** 已建好并排进队列，等联网回放 */
    data class Queued(val title: String, val dueLocal: String, val repeat: Repeat, val queueSize: Int) : OfflineCapture

    /** 这句话不该建成提醒（没时间 / 没触发词），交回正常对话 */
    data object NotACommand : OfflineCapture

    /** 看着像要建提醒，但参数不合规或本机没落盘成功，如实说明 */
    data class Refused(val reason: String) : OfflineCapture
}

@Singleton
class OfflineQuickRecord @Inject constructor(
    private val offlineOps: OfflineOps,
) {
    private val dueFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    /**
     * @param now 主人的此刻（带时区）；「明天早上 8 点」要按主人的时区算，不是按 UTC
     */
    suspend fun capture(text: String, now: ZonedDateTime = ZonedDateTime.now()): OfflineCapture {
        val parsed = QuickReminderParser.parse(text, now, now.zone) ?: return OfflineCapture.NotACommand
        val dueLocal = parsed.dueAt.format(dueFormat)
        val payload = buildJsonObject {
            put("title", JsonPrimitive(parsed.title))
            put("due", JsonPrimitive(dueLocal))
            put("repeat", JsonPrimitive(parsed.repeat.wire))
            put("note", JsonPrimitive("离线时记下"))
        }
        // 与服务端 reminder_create 同一套规矩：不合规就别入队，免得联网回放时整批被拒
        ToolSchemas.validate("reminder_create", payload)?.let { return OfflineCapture.Refused(it) }
        // occurredAt 是「这条操作什么时候产生的」（回放时服务端据此判是否已过期），不是响铃时刻
        offlineOps.enqueue("reminder", payload, UUID.randomUUID().toString(), now.toInstant().toString())
        return OfflineCapture.Queued(parsed.title, dueLocal, parsed.repeat.toModel(), offlineOps.count())
    }

    /** 解析结果里的重复值转成 App 的 Repeat（与服务端 REPEATS 同字）。 */
    private fun QuickRepeat.toModel(): Repeat = when (this) {
        QuickRepeat.None -> Repeat.None
        QuickRepeat.Daily -> Repeat.Daily
        QuickRepeat.Weekly -> Repeat.Weekly
        QuickRepeat.Monthly -> Repeat.Monthly
        QuickRepeat.Yearly -> Repeat.Yearly
    }

    private val QuickRepeat.wire: String
        get() = when (this) {
            QuickRepeat.None -> "none"
            QuickRepeat.Daily -> "daily"
            QuickRepeat.Weekly -> "weekly"
            QuickRepeat.Monthly -> "monthly"
            QuickRepeat.Yearly -> "yearly"
        }

    /** 时区从主人的设置来（App 里是 AppPreferences 的 timezone），取不到用系统默认。 */
    fun zoneOf(timeZone: String?): ZoneId = runCatching {
        timeZone?.takeIf { it.isNotBlank() }?.let { ZoneId.of(it) }
    }.getOrNull() ?: ZoneId.systemDefault()
}
