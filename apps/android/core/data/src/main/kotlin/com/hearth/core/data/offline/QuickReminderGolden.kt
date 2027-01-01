package com.hearth.core.data.offline

/*
 * 快速记录的黄金样例表（docs/R05_PLAN.md W11.3，任务 21.2）。
 *
 * 这一批输入与期望结果逐条抄自 packages/butler/test/quick-reminder.test.ts，
 * 「现在」固定为 2026-10-01（周四）10:00 北京时间，时区 Asia/Shanghai。
 * 服务端那份测试改了，这里没跟着改就会红 —— 这正是想要的效果：
 * 主人离线说的一句话，联网后必须还是同一件事（Property 7）。
 */

import java.time.ZoneId
import java.time.ZonedDateTime

data class QuickGoldenCase(
    /** 主人说的那句原话 */
    val text: String,
    /** null 表示这条不该建提醒（该交给对话流程） */
    val title: String?,
    /** 期望的本地时刻，形如 2026-10-02 08:00；title 为 null 时忽略 */
    val localTime: String? = null,
    val repeat: QuickRepeat = QuickRepeat.None,
)

object QuickReminderGolden {
    /** 2026-10-01T02:00:00Z = 北京时间 10:00，周四。 */
    val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    val now: ZonedDateTime = ZonedDateTime.of(2026, 10, 1, 10, 0, 0, 0, zone)

    val cases: List<QuickGoldenCase> = listOf(
        QuickGoldenCase("明早8点提醒我交研学费", "交研学费", "2026-10-02 08:00"),
        QuickGoldenCase("半小时后叫我关火", "关火", "2026-10-01 10:30"),
        QuickGoldenCase("提醒我20分钟后收衣服", "收衣服", "2026-10-01 10:20"),
        QuickGoldenCase("每周五晚上7点提醒倒垃圾", "倒垃圾", "2026-10-02 19:00", QuickRepeat.Weekly),
        QuickGoldenCase("下午三点半提醒我开会", "开会", "2026-10-01 15:30"),
        // 今天已经过了的时刻，顺延到明天同一刻
        QuickGoldenCase("9点提醒我吃药", "吃药", "2026-10-02 09:00"),
        QuickGoldenCase("下周一提醒我交材料", "交材料", "2026-10-05 09:00"),
        QuickGoldenCase("10月8号下午提醒我续保", "续保", "2026-10-08 15:00"),
        QuickGoldenCase("15号提醒我还房贷", "还房贷", "2026-10-15 09:00"),
        QuickGoldenCase("每月5号提醒我交物业费", "交物业费", "2026-10-05 09:00", QuickRepeat.Monthly),
        // 本月已过的日子顺延到下月
        QuickGoldenCase("每月1号早上7点提醒我交房租", "交房租", "2026-11-01 07:00", QuickRepeat.Monthly),
        // 没有触发词，或只有触发词没有时间：一律不建
        QuickGoldenCase("周五前交研学费 380", null),
        QuickGoldenCase("提醒我买牛奶", null),
    )

    /** 中文数字的对照表，与服务端 cnNumber 的测试一模一样。 */
    val numbers: List<Pair<String, Double>> = listOf(
        "八" to 8.0,
        "十" to 10.0,
        "十二" to 12.0,
        "二十五" to 25.0,
        "两" to 2.0,
        "15" to 15.0,
    )
}
