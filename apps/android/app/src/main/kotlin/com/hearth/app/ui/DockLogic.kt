package com.hearth.app.ui

/*
 * 底部输入胶囊的纯逻辑（docs/UI_REDESIGN.md 5.6）：占位提示、意图判断。不依赖界面，便于测试。
 */

/** 输入内容交给谁。 */
enum class DockIntent {
    /** 像问题：进入对话 */
    Ask,

    /** 交代一件事：管家记下 / 建提醒 / 建事务 */
    Capture,

    /** 长而复杂、需要查资料或比较：作为后台任务交给管家 */
    Delegate,
}

private val QUESTION_START = Regex("^(怎么|为什么|什么|哪|几|多少|是不是|能不能|有没有|帮我查|查一下|看看|我.*(吗|呢)$)")
private val QUESTION_END = Regex("(吗|呢|么)$")

/** 需要花时间的事：比较、调研、整理、规划。 */
private val DELEGATE_WORDS = Regex("比较|对比|调研|整理一下|做个计划|规划|列个清单|帮我找|帮我选|推荐几个|分析一下|总结一下")

fun dockIntent(input: String): DockIntent {
    val t = input.trim()
    if (t.isEmpty()) return DockIntent.Capture
    if (t.endsWith("?") || t.endsWith("？") || QUESTION_START.containsMatchIn(t) || QUESTION_END.containsMatchIn(t)) {
        // “帮我比较……吗” 这类既是问题又需要花时间，优先后台办
        return if (DELEGATE_WORDS.containsMatchIn(t) && t.length >= 14) DockIntent.Delegate else DockIntent.Ask
    }
    if (DELEGATE_WORDS.containsMatchIn(t) && t.length >= 14) return DockIntent.Delegate
    return DockIntent.Capture
}

/** 输入框占位提示：当下最该说的一句话。 */
fun dockPlaceholder(overdue: Int, pending: Int, hour: Int): String = when {
    overdue > 0 -> "逾期的事要推到今晚吗？"
    pending > 0 -> "有 $pending 件事等你确认，先看看？"
    hour in 5..9 -> "今天有什么要我盯着的？"
    hour in 21..23 || hour in 0..4 -> "睡前有什么要我明早提醒你？"
    hour in 17..20 -> "晚上有什么安排要我记下？"
    else -> "交代点什么，比如“周五前交研学费 380”"
}

/** 标签上的未读点：有待确认或新的管家推送。 */
fun hasUnread(pending: Int, unreadPushes: Int): Boolean = pending > 0 || unreadPushes > 0

/** “新消息 ›” 胶囊的文案。 */
fun newMessageLabel(pending: Int, unreadPushes: Int): String? = when {
    pending > 0 && unreadPushes > 0 -> "新消息 · ${pending + unreadPushes}"
    pending > 0 -> "待确认 · $pending"
    unreadPushes > 0 -> "新消息"
    else -> null
}
