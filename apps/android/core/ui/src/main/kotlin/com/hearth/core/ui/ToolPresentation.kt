package com.hearth.core.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddAlert
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.EditCalendar
import androidx.compose.material.icons.rounded.EventNote
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Search
import androidx.compose.ui.graphics.vector.ImageVector

/** 工具调用在对话中的展示（docs/ANDROID.md 8.3）。 */
data class ToolPresentation(val icon: ImageVector, val running: String, val done: String)

/**
 * 工具展示注册表。服务端新增工具时在这里加一行；未注册的工具使用通用样式。
 * 兼容不同引擎的工具名前缀（例如 dsh 的 mcp__hearth__memory_save、Hermes 的 mcp_hearth_memory_save）。
 */
object ToolPresentations {
    private val registry: Map<String, ToolPresentation> = mapOf(
        "memory_search" to ToolPresentation(Icons.Rounded.Search, "正在回想…", "查过记忆"),
        "memory_save" to ToolPresentation(Icons.Rounded.Bookmark, "正在记下…", "记下来了"),
        "memory_delete" to ToolPresentation(Icons.Rounded.DeleteOutline, "准备删除记忆…", "已提交删除"),
        "reminder_create" to ToolPresentation(Icons.Rounded.AddAlert, "正在建提醒…", "建好了提醒"),
        "reminder_list" to ToolPresentation(Icons.Rounded.EventNote, "正在看日程…", "看过日程"),
        "reminder_update" to ToolPresentation(Icons.Rounded.EditCalendar, "正在改提醒…", "改好了提醒"),
        "reminder_delete" to ToolPresentation(Icons.Rounded.DeleteOutline, "准备删除提醒…", "已提交删除"),
        "memory" to ToolPresentation(Icons.Rounded.Psychology, "整理思路…", "整理好了"),
        "calendar_query" to ToolPresentation(Icons.Rounded.EventNote, "正在翻日历…", "看过日历"),
        "butler_briefing" to ToolPresentation(Icons.Rounded.AutoAwesome, "正在看家里的情况…", "看过家里的情况"),
        "matter_list" to ToolPresentation(Icons.Rounded.EventNote, "正在看在办的事…", "看过在办的事"),
        "matter_create" to ToolPresentation(Icons.Rounded.AddAlert, "正在记下这件事…", "记下了这件事"),
        "matter_update" to ToolPresentation(Icons.Rounded.EditCalendar, "正在更新事务…", "更新好了"),
        "finance_query" to ToolPresentation(Icons.Rounded.Search, "正在查账…", "查过账"),
        "goals_overview" to ToolPresentation(Icons.Rounded.Psychology, "正在看目标…", "看过目标"),
        "goal_log" to ToolPresentation(Icons.Rounded.Bookmark, "正在记进展…", "记下了进展"),
        "matter_step" to ToolPresentation(Icons.Rounded.EditCalendar, "正在推进…", "推进了一步"),
        "family_remind" to ToolPresentation(Icons.Rounded.AddAlert, "正在提醒家人…", "准备好提醒家人"),
        "observations_read" to ToolPresentation(Icons.Rounded.Search, "正在翻看新情况…", "看过新情况"),
        "steward_note" to ToolPresentation(Icons.Rounded.Bookmark, "正在记下做事规矩…", "记下了规矩"),
        "steward_forget" to ToolPresentation(Icons.Rounded.DeleteOutline, "正在删掉规矩…", "删掉了规矩"),
        "steward_schedule" to ToolPresentation(Icons.Rounded.EventNote, "正在约时间再看…", "约好了"),
        "notify_owner" to ToolPresentation(Icons.Rounded.AddAlert, "正在告诉你…", "告诉你了"),
        "capabilities_list" to ToolPresentation(Icons.Rounded.Psychology, "正在看自己能做什么…", "看过了"),
        "capability_request" to ToolPresentation(Icons.Rounded.AutoAwesome, "正在申请权限…", "申请了权限"),
        "routine_create" to ToolPresentation(Icons.Rounded.AddAlert, "正在定时任务…", "定好了"),
        "routine_list" to ToolPresentation(Icons.Rounded.EventNote, "正在看定时任务…", "看过定时任务"),
        "routine_cancel" to ToolPresentation(Icons.Rounded.DeleteOutline, "正在取消定时任务…", "取消了"),
        "persona_update" to ToolPresentation(Icons.Rounded.Psychology, "正在更新对你的了解…", "更了解你了"),
        "weather_query" to ToolPresentation(Icons.Rounded.Search, "正在查天气…", "查过天气"),
        "web_fetch" to ToolPresentation(Icons.Rounded.Search, "正在看网页…", "看过网页"),
        "plan_create" to ToolPresentation(Icons.Rounded.EditCalendar, "正在做计划…", "做好了计划"),
        "plan_update" to ToolPresentation(Icons.Rounded.EditCalendar, "正在推进计划…", "推进了计划"),
        "plan_list" to ToolPresentation(Icons.Rounded.EventNote, "正在看计划…", "看过计划"),
        "budget_set" to ToolPresentation(Icons.Rounded.Bookmark, "正在设预算…", "设好了预算"),
        "budget_status" to ToolPresentation(Icons.Rounded.Search, "正在看预算…", "看过预算"),
        "plan_create" to ToolPresentation(Icons.Rounded.EventNote, "正在做计划…", "做好了计划"),
        "plan_update" to ToolPresentation(Icons.Rounded.EditCalendar, "正在推进计划…", "推进了计划"),
        "plan_list" to ToolPresentation(Icons.Rounded.EventNote, "正在看计划…", "看过计划"),
        "budget_set" to ToolPresentation(Icons.Rounded.EditCalendar, "正在设预算…", "设好了预算"),
        "budget_status" to ToolPresentation(Icons.Rounded.Search, "正在看预算…", "看过预算"),
        "web_fetch" to ToolPresentation(Icons.Rounded.Search, "正在查网页…", "查过网页"),
        // 端侧管家和智能体团队的工具（docs/AGENT_TEAM_DESIGN.md）
        "knowledge_search" to ToolPresentation(Icons.Rounded.Search, "正在翻资料…", "翻过资料"),
        "web_search" to ToolPresentation(Icons.Rounded.Search, "正在上网查…", "查过网上"),
        "txn_add" to ToolPresentation(Icons.Rounded.Bookmark, "正在记账…", "记好了账"),
        "spending_summary" to ToolPresentation(Icons.Rounded.Search, "正在算花销…", "算过花销"),
        "matter_upsert" to ToolPresentation(Icons.Rounded.AddAlert, "正在记下这件事…", "记下了这件事"),
        "fact_upsert" to ToolPresentation(Icons.Rounded.Bookmark, "正在存进档案…", "存进了档案"),
        "fact_list" to ToolPresentation(Icons.Rounded.Search, "正在翻档案…", "看过档案"),
        "meal_log" to ToolPresentation(Icons.Rounded.Bookmark, "正在记这一餐…", "记下了这一餐"),
        "day_nutrition" to ToolPresentation(Icons.Rounded.Search, "正在算营养…", "算过营养"),
        "food_lookup" to ToolPresentation(Icons.Rounded.Search, "正在查成分表…", "查过成分表"),
        "health_profile" to ToolPresentation(Icons.Rounded.Search, "正在看健康档案…", "看过健康档案"),
        "profile_set" to ToolPresentation(Icons.Rounded.Bookmark, "正在请你确认…", "等你确认"),
        "guide_search" to ToolPresentation(Icons.Rounded.Search, "正在查指南…", "查过指南"),
        "reading_log" to ToolPresentation(Icons.Rounded.Bookmark, "正在记读书…", "记下了读书"),
        "reading_list" to ToolPresentation(Icons.Rounded.EventNote, "正在看读书进度…", "看过读书进度"),
        "card_add" to ToolPresentation(Icons.Rounded.Bookmark, "正在做复习卡…", "做好了复习卡"),
        "card_due" to ToolPresentation(Icons.Rounded.EventNote, "正在找要复习的卡…", "找好了"),
        "card_grade" to ToolPresentation(Icons.Rounded.EditCalendar, "正在排下次复习…", "排好了"),
        "belief_note" to ToolPresentation(Icons.Rounded.Bookmark, "正在记下观点…", "记下了观点"),
        "belief_review" to ToolPresentation(Icons.Rounded.Psychology, "正在翻旧想法…", "翻过旧想法"),
        "shop_add" to ToolPresentation(Icons.Rounded.AddAlert, "正在加进购物清单…", "加进了清单"),
        "shop_list" to ToolPresentation(Icons.Rounded.EventNote, "正在看购物清单…", "看过清单"),
        "shop_done" to ToolPresentation(Icons.Rounded.EditCalendar, "正在勾掉…", "勾掉了"),
    )

    private val fallback = ToolPresentation(Icons.Rounded.AutoAwesome, "正在处理…", "处理完成")

    /** 手机能力动态生成的工具（device_<能力>_<动作>）统一显示为“正在用手机…” */
    private val deviceTool = ToolPresentation(Icons.Rounded.EditCalendar, "正在用手机处理…", "手机处理好了")

    fun of(rawName: String): ToolPresentation {
        val name = rawName.substringAfterLast("__").removePrefix("mcp_hearth_").removePrefix("hearth_")
        return registry[name] ?: if (name.startsWith("device_")) deviceTool else fallback
    }
}
