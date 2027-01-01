package com.hearth.core.ui

import androidx.compose.runtime.Composable

/**
 * “今天”页的区块扩展点（docs/ANDROID.md 8.2）。
 * 功能模块通过 Hilt 多绑定（@IntoSet）贡献区块，“今天”页按 order 渲染，本身不依赖具体功能。
 */
interface HomeSection {
    val key: String

    /** 越小越靠上。内置：确认 100、今日 200、接下来 300、最近对话 400。 */
    val order: Int

    /**
     * @param refreshKey 下拉刷新时递增，区块据此重新加载。
     */
    @Composable
    fun Content(refreshKey: Int, navigator: HomeNavigator)
}

/** 区块内的跳转，由 app 模块实现，功能模块之间因此互不依赖。 */
interface HomeNavigator {
    fun openConversation(id: String)
    fun newConversation(prefill: String? = null)
    fun openReminders()
    /** 记忆页；query 非空时进去就按这个词检索（从对话里的“记忆已更新”跳过来） */
    fun openMemory(query: String? = null)
    fun openChats()

    /** 家庭目标（管家的“宪章”） */
    fun openGoals()

    /** 管家入职：家庭档案 → 目标 → 信息来源授权 */
    fun openButlerSetup()

    /** 支出概况 */
    fun openFinance()

    /** 管家日志：管家帮你做过的事 */
    fun openJournal()

    /** 交代的事：后台处理的管家任务 */
    fun openTasks()

    /**
     * 专家建议页（R06 M7 B-11）：为一个对象打开建议。
     * kind 是七类之一（matter/plan/reminder/goal/calendar/card/topic）；非 topic 带 id，topic 带 title。
     */
    fun openAdvice(kind: String, id: String? = null, title: String? = null) {}

    /** 管家的感官与双手；focus 为要高亮的能力 */
    fun openSteward(focus: String? = null) {}

    /** 计划：目标拆成的里程碑 */
    fun openPlans() {}

    /** 管家发现与等你决定 */
    fun openMind() {}

    /** 复盘：日 / 周 / 月 / 事务 */
    fun openReviews() {}

    /** 管家眼中的我（用户模型） */
    fun openTraits() {}

    /** 权限中心 */
    fun openPermissions() {}

    /** 系统设置里的「闹钟和提醒」授权（需求 15.6：不准时就没有双保险） */
    fun openAlarmSettings() {}

    /** 系统设置里的电池优化白名单 */
    fun openBatterySettings() {}

    /** 设置页（用于“打开值班”等待开启步骤） */
    fun openSettings() {}

    /** 任务中心：切到“任务”标签；timers 为 true 时落在“定时”分段 */
    fun openTasksHub(timers: Boolean = false) { openTasks() }

    /** 助手主页 */
    fun openAssistant() {}
}

/**
 * 待开启清单需要的本机状态（权限已授数量、值班开关、闹钟权限）。
 * 由 app 模块实现并通过 CompositionLocal 提供，今天页不必依赖 core:signals。
 */
data class DeviceSetupStatus(
    val permissionsGranted: Int = 0,
    val permissionsTotal: Int = 0,
    val onDuty: Boolean = false,
    /** 允许准时提醒（Android 12+ 默认不给，没有就只能降级为非精确闹钟） */
    val alarmsAllowed: Boolean = true,
    /** 已在电池优化白名单里 */
    val batteryOk: Boolean = true,
)

val LocalDeviceSetup = androidx.compose.runtime.staticCompositionLocalOf { DeviceSetupStatus() }

/** 记忆页“设备数据”卡要显示的几个数（取不到为 null，界面显示 “--”）。 */
data class DeviceMetricsView(
    val stepsSinceBoot: Long? = null,
    val screenMinutesToday: Int? = null,
    val batteryPercent: Int? = null,
    val charging: Boolean? = null,
    val stepsPermitted: Boolean = false,
    val usagePermitted: Boolean = false,
)

val LocalDeviceMetrics = androidx.compose.runtime.staticCompositionLocalOf { DeviceMetricsView() }

/** 助手主页的名字与风格（来自设置里的人设），底部导航的头像和助手主页共用。 */
data class AssistantInfo(val name: String = "Hearth", val style: String = "concise", val since: String? = null)

val LocalAssistant = androidx.compose.runtime.staticCompositionLocalOf { AssistantInfo() }
