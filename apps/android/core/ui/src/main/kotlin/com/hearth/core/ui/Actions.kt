package com.hearth.core.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Directions
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.hearth.core.model.NudgeAction
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 动作执行结果，用于界面给出反馈（例如“已复制”）。 */
sealed interface ActionOutcome {
    data class Done(val message: String? = null) : ActionOutcome
    data class Failed(val message: String) : ActionOutcome

    /** 需要应用内处理：完成事务、进入对话 */
    data class MatterDone(val matterId: String) : ActionOutcome
    data class Ask(val prompt: String) : ActionOutcome

    /** 管家申请一项权限：打开“管家的感官与双手”并定位到这一项 */
    data class Grant(val capability: String?) : ActionOutcome
}

/**
 * 把服务端描述的动作转换为系统 Intent 执行（docs/NEXT_ITERATION.md 5.1）。
 * 只“预填”不“代做”：拨号只打开拨号盘、日历只打开新建页、闹钟跳过确认但用户可见——最终决定权在人。
 */
object ActionExecutor {
    private val LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    fun supported(type: String): Boolean = type in setOf(
        NudgeAction.COPY, NudgeAction.NAVIGATE, NudgeAction.CALENDAR, NudgeAction.ALARM,
        NudgeAction.OPEN_APP, NudgeAction.DIAL, NudgeAction.MATTER_DONE, NudgeAction.ASK, NudgeAction.GRANT,
    )

    fun execute(context: Context, action: NudgeAction, timezone: String): ActionOutcome = try {
        when (action.type) {
            NudgeAction.COPY -> copy(context, action.text.orEmpty())
            NudgeAction.NAVIGATE -> navigate(context, action.query.orEmpty())
            NudgeAction.CALENDAR -> calendar(context, action, ZoneId.of(timezone))
            NudgeAction.ALARM -> alarm(context, action, ZoneId.of(timezone))
            NudgeAction.OPEN_APP -> openApp(context, action.packageName.orEmpty(), action.fallbackQuery ?: action.label)
            NudgeAction.DIAL -> start(context, Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(action.number.orEmpty())}")))
            NudgeAction.MATTER_DONE -> action.matterId?.let { ActionOutcome.MatterDone(it) } ?: ActionOutcome.Failed("缺少事务")
            NudgeAction.ASK -> ActionOutcome.Ask(action.prompt.orEmpty())
            NudgeAction.GRANT -> ActionOutcome.Grant(action.capability)
            else -> ActionOutcome.Failed("这个版本还不支持该操作，请升级 App")
        }
    } catch (e: ActivityNotFoundException) {
        ActionOutcome.Failed("手机上没有能处理这个操作的应用")
    } catch (e: RuntimeException) {
        ActionOutcome.Failed(e.message ?: "操作失败")
    }

    private fun copy(context: Context, text: String): ActionOutcome {
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Hearth", text))
        // Android 13+ 系统会自己弹出“已复制”，这里仍返回文案，由界面决定是否展示
        return ActionOutcome.Done("已复制 $text")
    }

    /** 优先用 geo: 让用户选择地图 App；国内常见地图都支持。 */
    private fun navigate(context: Context, query: String): ActionOutcome =
        start(context, Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(query)}")))

    private fun calendar(context: Context, a: NudgeAction, zone: ZoneId): ActionOutcome {
        val start = a.start?.let { parseInstant(it, zone) } ?: return ActionOutcome.Failed("缺少开始时间")
        val end = a.end?.let { parseInstant(it, zone) } ?: start.plusSeconds(3600)
        val intent = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, a.title ?: a.label)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start.toEpochMilli())
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end.toEpochMilli())
        a.location?.let { intent.putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
        a.notes?.let { intent.putExtra(CalendarContract.Events.DESCRIPTION, it) }
        return start(context, intent)
    }

    /** 系统闹钟只能按“时:分”设置，超过 24 小时的闹钟由系统按下一次该时刻处理，因此只接受 24 小时内。 */
    private fun alarm(context: Context, a: NudgeAction, zone: ZoneId): ActionOutcome {
        val at = a.at?.let { runCatching { LocalDateTime.parse(it, LOCAL) }.getOrNull() } ?: return ActionOutcome.Failed("闹钟时间格式不对")
        val now = LocalDateTime.now(zone)
        if (at.isBefore(now)) return ActionOutcome.Failed("这个时间已经过了")
        if (at.isAfter(now.plusHours(24))) return ActionOutcome.Failed("闹钟只能设 24 小时内的，已为你保留提醒，到时再设")
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, at.hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, at.minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, a.message ?: a.label)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
        return start(context, intent, "已打开闹钟 ${at.format(DateTimeFormatter.ofPattern("HH:mm"))}")
    }

    private fun openApp(context: Context, pkg: String, fallback: String): ActionOutcome {
        val launch = pkg.takeIf { it.isNotBlank() }?.let { context.packageManager.getLaunchIntentForPackage(it) }
        if (launch != null) return start(context, launch)
        // 没装：去应用商店搜索
        return start(context, Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=${Uri.encode(fallback)}")), "没有找到这个应用，已打开应用商店")
    }

    private fun start(context: Context, intent: Intent, message: String? = null): ActionOutcome {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return ActionOutcome.Done(message)
    }

    /** 接受 ISO 8601（UTC）或家庭时区的本地时间 "YYYY-MM-DD HH:mm"。 */
    private fun parseInstant(s: String, zone: ZoneId): Instant? =
        runCatching { Instant.parse(s) }.getOrNull()
            ?: runCatching { LocalDateTime.parse(s, LOCAL).atZone(zone).toInstant() }.getOrNull()
}

fun actionIcon(type: String): ImageVector = when (type) {
    NudgeAction.COPY -> Icons.Rounded.ContentCopy
    NudgeAction.NAVIGATE -> Icons.Rounded.Directions
    NudgeAction.CALENDAR -> Icons.Rounded.CalendarMonth
    NudgeAction.ALARM -> Icons.Rounded.Alarm
    NudgeAction.OPEN_APP -> Icons.AutoMirrored.Rounded.OpenInNew
    NudgeAction.DIAL -> Icons.Rounded.Call
    NudgeAction.MATTER_DONE -> Icons.Rounded.Check
    else -> Icons.Rounded.ChatBubbleOutline
}

/** 一组动作按钮：自动换行；不支持的类型不显示。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ActionChips(actions: List<NudgeAction>, onAction: (NudgeAction) -> Unit, modifier: Modifier = Modifier) {
    val visible = actions.filter { ActionExecutor.supported(it.type) }
    if (visible.isEmpty()) return
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        visible.forEach { a ->
            AssistChip(
                onClick = { onAction(a) },
                label = { Text(a.label) },
                leadingIcon = { Icon(actionIcon(a.type), contentDescription = null, modifier = Modifier.size(AssistChipDefaults.IconSize)) },
                colors = AssistChipDefaults.assistChipColors(leadingIconContentColor = MaterialTheme.colorScheme.primary),
            )
        }
    }
}
