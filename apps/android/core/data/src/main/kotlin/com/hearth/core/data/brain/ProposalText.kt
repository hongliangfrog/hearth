package com.hearth.core.data.brain

/**
 * 「待确认」和群聊小结里那一行字：把工具和参数说成人话（以前是「reminder_create title=… due=…」）。纯函数，单测。
 */
object ProposalText {
    private fun Map<String, String>.v(vararg keys: String): String? = keys.firstNotNullOfOrNull { k -> this[k]?.trim()?.takeIf { it.isNotEmpty() } }

    /** 参数里的时间说成人话（「周五（11月6日）晚上 6 点」「11月25日」），认不出就原样。 */
    fun spoken(raw: String?, now: java.time.LocalDateTime): String {
        val t = raw?.trim()?.replace('T', ' ')?.takeIf { it.isNotEmpty() } ?: return ""
        runCatching { return SpokenTime.of(java.time.LocalDateTime.parse(t.take(16), java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")), now) }
        runCatching { return SpokenTime.day(java.time.LocalDate.parse(t.take(10)), now.toLocalDate()) }
        return t
    }

    fun of(tool: String, a: Map<String, String>, now: java.time.LocalDateTime = java.time.LocalDateTime.now()): String {
        val title = a.v("title", "content", "text", "name").orEmpty().take(40)
        val whenText = spoken(a.v("at", "due", "time", "start", "when", "until"), now)
        val line = when (tool) {
            "reminder_create" -> "提醒：$title" + (if (whenText.isNotEmpty()) "，$whenText" else "")
            "reminder_delete" -> "删掉提醒：" + (a.v("query", "id", "title") ?: "").take(30)
            "matter_upsert" -> "记事项：$title" + (if (whenText.isNotEmpty()) "，${whenText}前" else "")
            "matter_update" -> "事项标记为" + when (a["status"]) { "done" -> "办完"; "dismissed" -> "不用办"; "snooze" -> "推迟"; else -> a["status"].orEmpty() } + "：" + (a.v("title", "id") ?: "").take(30)
            "calendar_write" -> "记日程：$title" + (if (whenText.isNotEmpty()) "，$whenText" else "")
            "txn_add" -> "记账：" + a.v("merchant").orEmpty().take(20) + " " + a.v("amount").orEmpty() + " 元" + (if (a["dir"] == "in") "（收入）" else "")
            "fact_upsert" -> "存进档案：$title"
            "note_save" -> "记笔记：$title"
            "goal_create" -> "建目标：$title"
            "plan_create" -> "定计划：$title"
            "plan_progress" -> "计划进度：" + (a.v("plan_id").orEmpty().take(20)) + (a.v("step", "index")?.let { " 第 $it 步" } ?: "")
            "meal_log" -> "记一餐：" + (a.v("text", "meal").orEmpty().trim().replace(Regex("\\s*\\n\\s*"), "、").take(60))
            "profile_set" -> "记进健康档案：" + ProfileFields.label(a["field"].orEmpty()) + " " + a.v("value").orEmpty().take(30)
            "shop_add" -> "加进购物清单：" + a.v("items").orEmpty().take(40)
            "shop_done" -> "购物清单勾掉：" + a.v("items").orEmpty().take(40)
            "reading_log" -> "记读书：《" + a.v("book").orEmpty().take(20) + "》" + listOfNotNull(a.v("page")?.let { "读到第 $it 页" }, a.v("minutes")?.let { "$it 分钟" }).joinToString("，")
            "card_add" -> "做复习卡：" + a.v("front").orEmpty().take(30)
            "card_grade" -> "复习打分"
            "belief_note" -> "记下观点：" + a.v("text").orEmpty().take(40)
            "decision_memo" -> "出决策备忘：" + a.v("question").orEmpty().take(40)
            "escalate" -> "把这个问题交给云端模型：" + a.v("question").orEmpty().take(60)
            "skill_install" -> "安装新技能"
            "home_robot_task" -> "让家里的机器人：" + a.v("instruction").orEmpty().take(60)
            "device_notify" -> "发通知：$title"
            "device_draft" -> "起草消息：" + a.v("to", "body").orEmpty().take(30)
            else -> tool + " " + a.entries.take(3).joinToString(" ") { "${it.key}=${it.value.take(30)}" }
        }
        return line.trim().trimEnd('：', '，')
    }
}

/** 健康档案的字段（profile_set 的 field）。 */
object ProfileFields {
    val ALL = linkedMapOf(
        "sex" to "性别", "birth_year" to "出生年份", "height_cm" to "身高（厘米）", "weight_kg" to "体重（公斤）",
        "activity" to "活动量", "goal" to "饮食目标", "conditions" to "慢病和体检异常", "allergies" to "过敏和忌口",
        "medications" to "在吃的药", "labs" to "体检指标", "special" to "特殊情况",
    )
    fun label(field: String): String = ALL[field] ?: field
}
