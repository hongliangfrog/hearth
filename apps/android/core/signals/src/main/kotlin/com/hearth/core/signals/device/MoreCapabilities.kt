package com.hearth.core.signals.device

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.AlarmClock
import kotlinx.serialization.json.JsonElement
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/*
 * 更多手机双手（docs/BENCHMARK.md T6）：设系统闹钟、打开 App。
 * 都只做“主人自己也会在手机上点的事”，不代替主人付款、下单或发消息。
 */

// ===========================================================================
// 闹钟：替主人设系统闹钟（叫醒、出门、吃药）
// ===========================================================================

@Singleton
class AlarmCapability @Inject constructor() : DeviceCapability {
    override val id = "alarm"
    override val title = "闹钟"
    override val description = "替你在手机上设系统闹钟（叫醒、出门、吃药），和你自己设的一样，可以在时钟 App 里改"
    override val kind = "tool"

    override fun permitted(context: Context): Boolean =
        Intent(AlarmClock.ACTION_SET_ALARM).resolveActivity(context.packageManager) != null

    override val actions = listOf(
        action(
            "set", "设一个系统闹钟（24 小时内的某个时刻）", "write",
            Param("at", "string", "响铃时间，本地时间 YYYY-MM-DD HH:mm"),
            Param("label", "string", "闹钟标签，例如“出门接孩子”"),
        ),
    )

    override suspend fun execute(context: Context, action: String, args: Map<String, JsonElement>): String {
        if (action != "set") return super.execute(context, action, args)
        val at = Instant.ofEpochMilli(parseLocal(args.str("at") ?: error("缺少时间"))).atZone(ZoneId.systemDefault())
        if (at.toInstant().isBefore(Instant.now())) error("这个时间已经过去了")
        if (at.toInstant().isAfter(Instant.now().plusSeconds(24 * 3600))) error("系统闹钟只按时刻响，请设 24 小时以内的；更远的用提醒")
        val label = args.str("label")?.take(40) ?: "Hearth 管家"
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, at.hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, at.minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, label)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return "已设好闹钟：${"%02d:%02d".format(at.hour, at.minute)} $label"
    }
}

// ===========================================================================
// 打开 App：管家准备好之后，替主人打开对应的 App（还款、缴费、打车）
// ===========================================================================

@Singleton
class AppsCapability @Inject constructor() : DeviceCapability {
    override val id = "apps"
    override val title = "打开 App"
    override val description = "管家准备好之后，替你打开对应的 App（银行、缴费、打车、外卖），接下来由你自己操作"
    override val kind = "tool"

    override fun permitted(context: Context) = true

    override val actions = listOf(
        action(
            "open", "在主人手机上打开某个 App（按名称，例如“支付宝”“招商银行”“滴滴出行”）", "write",
            Param("name", "string", "App 名称"),
        ),
        action("installed", "看主人手机上装了哪些常用 App（只返回名称）", "read"),
    )

    override suspend fun execute(context: Context, action: String, args: Map<String, JsonElement>): String = when (action) {
        "open" -> {
            val name = args.str("name")?.trim().orEmpty()
            if (name.isEmpty()) error("缺少 App 名称")
            val app = launchable(context).firstOrNull { it.first == name }
                ?: launchable(context).firstOrNull { it.first.contains(name) || name.contains(it.first) }
                ?: error("手机上没有找到“$name”")
            val intent = context.packageManager.getLaunchIntentForPackage(app.second)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ?: error("“${app.first}”打不开")
            context.startActivity(intent)
            "已打开“${app.first}”"
        }
        "installed" -> launchable(context).map { it.first }.distinct().sorted().take(120).joinToString("、")
        else -> super.execute(context, action, args)
    }

    /** 桌面上能看到的 App：(名称, 包名)。 */
    private fun launchable(context: Context): List<Pair<String, String>> {
        val pm = context.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val list = if (android.os.Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(main, PackageManager.ResolveInfoFlags.of(0))
        } else {
            pm.queryIntentActivities(main, 0)
        }
        return list.map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
    }
}
