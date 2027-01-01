package com.hearth.core.signals.device

/*
 * 失败文案（需求 10.4、R05 W9.3）：手机上任何一步没做成，回给管家的都必须带上「替代办法」。
 * 管家拿到替代办法才能继续推进这件事，而不是原地重试或干脆放弃。
 *
 * 纯函数：只吃文案，不查系统状态，所以能在 JUnit 里逐条断言。
 */
object FailureAdvice {

    /** 一个手机动作最多等多久（超时后如实回传，不静默失败）。 */
    const val TIMEOUT_MS = 30_000L

    private const val MARK = "替代办法："

    /** 规则表：命中关键词 → 替代办法。顺序即优先级，第一条命中就用。 */
    private val RULES: List<Pair<Regex, String>> = listOf(
        Regex("秒没做完|超时|timeout", RegexOption.IGNORE_CASE) to
            "别重复调用；等手机回到前台或网络变好时会自动补做一次，急的话直接告诉主人这一步要做什么",
        Regex("缺少系统权限|没有.*权限|权限不足") to
            "请主人在 App 的「权限中心」打开对应权限；不愿授权时，改为提醒主人在手机上自己做这一步",
        Regex("主人没有开启|没有开启") to
            "这件事需要主人在「管家的感官与双手」里打开对应能力；打开前可以先用文字提醒主人",
        Regex("没有能处理的 App|打不开|没有找到“|未安装") to
            "把要做的事和链接用文字交给主人，让主人在手机上自己打开对应 App 完成",
        Regex("不在允许范围内|不在可信域名清单|伪装域名|藏了账号信息|不是已知的官方深链") to
            "把原文网址交给主人，由主人自己判断要不要打开；也可以改用手机里已有的 App 完成",
        Regex("拿不到位置|定位关闭|很久没有定位") to
            "改用时间提醒（到点提醒，不依赖位置），或请主人打开定位后稍后再问一次",
        Regex("没有可写的日历账户|写入日历失败") to
            "改用 Hearth 自己的提醒（不写手机日历），或请主人在手机上添加一个可写日历账户",
        Regex("笔记文件夹|没选文件夹") to
            "请主人在「管家的感官与双手」里选好笔记文件夹；在那之前先把内容用文字交给主人",
        Regex("连不上|离线|网络|timeout connecting") to
            "先按离线办法把要做的事记下来，联网后会自动继续；不要重复提交",
        Regex("已经过去了|时间已经过去") to
            "跟主人确认新的时间；确认不了就设成最近的整点提醒",
        Regex("这台手机没有|不支持动作") to
            "换一个这台手机能做到的办法（提醒、笔记、直接告诉主人），不要把同一步反复交给手机",
    )

    /** 命中的替代办法；没有合适的规则时用兜底那一条。 */
    fun fallback(message: String): String =
        RULES.firstOrNull { it.first.containsMatchIn(message) }?.second
            ?: "如实告诉主人这一步没做成和为什么，改由主人在手机上手动完成，或换个更稳妥的做法"

    /** 回传给管家的最终文案：原样保留失败原因，后面补一句替代办法。 */
    fun advise(message: String, capability: String = "", action: String = ""): String {
        val base = message.trim().ifEmpty { "手机上这一步没做成" }
        if (base.contains(MARK)) return base
        val who = listOf(capability, action).filter { it.isNotBlank() }.joinToString("·")
        val reason = if (who.isBlank() || base.contains(who)) base else "「$who」没做成：$base"
        return "$reason\n$MARK${fallback(base)}"
    }

    /** 超时专用的失败文案（由 [com.hearth.core.signals.device.DeviceSenses] 的超时分支使用）。 */
    fun timeout(capability: String, action: String = ""): String {
        val what = if (action.isBlank()) capability else "$capability $action"
        return advise("手机上「$what」${TIMEOUT_MS / 1000} 秒没做完，已经停下来了")
    }
}
