package com.hearth.feature.chat

/*
 * 长回复折叠（docs/UI_REDESIGN.md 5.2）：回复卡里最多展示一屏多一点，
 * 超出的收起，底部“查看更多”打开全屏阅读页（表格可横向滚动）。纯函数，便于测试。
 */

/** 折叠阈值：超过这个字数，或超过这么多行，就折叠。 */
const val FOLD_MAX_CHARS = 360
const val FOLD_MAX_LINES = 12

/** 流式输出中的回复不折叠（边生成边看）；结束后再判断。 */
fun shouldFold(text: String, streaming: Boolean): Boolean {
    if (streaming) return false
    if (text.length > FOLD_MAX_CHARS) return true
    return text.count { it == '\n' } + 1 > FOLD_MAX_LINES
}

/**
 * 折叠时显示的预览：按行截到 [FOLD_MAX_LINES] 行、[FOLD_MAX_CHARS] 字以内，
 * 不在 Markdown 表格或代码块中间截断（截断点落在表格里时，退回到表格开始之前）。
 */
fun foldedPreview(text: String): String {
    val lines = text.lines()
    var count = 0
    var chars = 0
    var inFence = false
    var lastSafe = 0
    val out = StringBuilder()
    for ((i, line) in lines.withIndex()) {
        if (line.trimStart().startsWith("```")) inFence = !inFence
        val isTable = line.trimStart().startsWith("|")
        val nextIsTable = lines.getOrNull(i + 1)?.trimStart()?.startsWith("|") == true
        if (count >= FOLD_MAX_LINES || chars + line.length > FOLD_MAX_CHARS && count > 0) break
        out.appendLine(line)
        count++
        chars += line.length + 1
        // 当前位置是“安全截断点”：不在代码块里，也不在表格行中间
        if (!inFence && !(isTable && nextIsTable)) lastSafe = out.length
    }
    val cut = if (out.length >= text.length) text else out.substring(0, lastSafe.coerceAtLeast(out.indexOf("\n").coerceAtLeast(0)))
    return cut.trimEnd()
}

/** 回复里是否带有 Markdown 表格（全屏阅读页需要横向滚动）。 */
fun hasTable(text: String): Boolean {
    val lines = text.lines()
    return lines.indices.any { i ->
        lines[i].trimStart().startsWith("|") && lines.getOrNull(i + 1)?.let { Regex("^\\s*\\|?\\s*:?-{2,}").containsMatchIn(it) } == true
    }
}

/*
 * “已思考”折叠条（需求 11.2）：把本轮调用过的工具名汇总成一句人话。
 * 不依赖图标与 Compose，纯字符串，便于测试。
 */

/** 工具名 → 中文动词短语。只列主人看得懂的那几类，未注册的工具归到“做了些整理”。 */
private val TOOL_PHRASES = linkedMapOf(
    "reminder_create" to "建了提醒",
    "reminder_update" to "改了提醒",
    "reminder_delete" to "删了提醒",
    "reminder_list" to "查了日程",
    "calendar_query" to "查了日历",
    "memory_search" to "翻了记忆",
    "memory_save" to "记住了新东西",
    "memory_delete" to "删了记忆",
    "matter_create" to "接下一件事",
    "matter_update" to "更新了事务",
    "matter_step" to "推进了事务",
    "matter_list" to "看了看正在办的事",
    "matter_decide" to "在等你拍板",
    "matter_handoff" to "把这件事交回给你",
    "matter_wait" to "在等别人回话",
    "playbook_start" to "按流程在办",
    "playbook_list" to "看了看可用流程",
    "playbook_answer" to "补了流程要的信息",
    "playbook_step_done" to "完成了一个步骤",
    "playbook_draft_list" to "看了看待采纳的流程草稿",
    "playbook_draft_decide" to "定下了流程草稿",
    "doc_ingest" to "收下一份文件",
    "media_search" to "翻了之前的照片",
    "family_remind" to "准备了给家人的提醒",
    "goals_overview" to "看了看目标",
    "goal_log" to "记了目标进展",
    "plan_create" to "做了计划",
    "plan_list" to "看了看计划",
    "plan_update" to "推进了计划",
    "finance_query" to "查了账",
    "budget_status" to "看了预算",
    "budget_set" to "设了预算",
    "weather_query" to "查了天气",
    "web_fetch" to "查了网页",
    "web_search" to "上网搜了搜",
    "butler_briefing" to "看了家里的情况",
    "observations_read" to "看了看新情况",
    "insight_list" to "看了看自己的发现",
    "insight_raise" to "有了一个发现",
    "review_list" to "看了复盘",
    "capabilities_list" to "看了看能做什么",
    "capability_request" to "申请了权限",
    "persona_update" to "更新了对你的了解",
    "steward_note" to "记下了做事规矩",
    "steward_schedule" to "约了时间再看",
    "notify_owner" to "给你发了消息",
    "decision_memo" to "写下了这次的决定",
    // 端侧管家的工具（ODA）
    "knowledge_search" to "翻了日记和记录",
    "note_save" to "记下了一笔",
    "matter_upsert" to "记下一件事",
    "goal_create" to "立了目标",
    "goal_list" to "看了看目标",
    "plan_progress" to "推进了计划",
    "fact_upsert" to "存进了档案",
    "fact_list" to "翻了档案",
    "txn_add" to "记了一笔账",
    "spending_summary" to "算了花销",
    "calendar_read" to "查了日历",
    "calendar_write" to "起草了日程",
    "screen_read" to "看了屏幕",
    "ask_user" to "向你确认了一下",
    "spawn_task" to "交给后台去办",
    "escalate" to "请教了云端模型",
    "skill_load" to "查了做事的方法",
    "skill_install" to "学了新技能",
)

/**
 * 「已思考 · 查了日程、建了提醒」里的后半句。
 * 名字先去引擎前缀（mcp__hearth__memory_save / mcp_hearth_memory_save），去重、按调用顺序，最多 4 段。
 * 全是未注册的工具时给一个保守的概括；空列表返回空串（界面据此不显示折叠条）。
 */
fun toolSummary(names: List<String>): String {
    val phrases = names
        .map { it.substringAfterLast("__").removePrefix("mcp_hearth_").removePrefix("hearth_") }
        .filter { it.isNotBlank() }
        .distinct()
        .map { TOOL_PHRASES[it] ?: if (it.startsWith("device_")) "用了手机" else null }
        .filterNotNull()
        .distinct()
    return when {
        phrases.isEmpty() -> if (names.isEmpty()) "" else "做了些整理"
        phrases.size <= 4 -> phrases.joinToString("、")
        else -> phrases.take(4).joinToString("、") + "等 ${phrases.size} 项"
    }
}
