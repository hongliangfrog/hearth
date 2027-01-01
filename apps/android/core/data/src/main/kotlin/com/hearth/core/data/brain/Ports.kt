package com.hearth.core.data.brain

/*
 * core/data 对外的"接口孔"：这些能力要碰系统服务或别的模块，由 app / signals 模块实现、Hilt 提供。
 * 这样 core/data 里的管家逻辑不依赖 Android UI 层，也方便单测用假实现替换。
 */

data class CalEvent(val title: String, val startMillis: Long, val endMillis: Long, val location: String?, val allDay: Boolean)

interface DeviceActions {
    suspend fun calendarEvents(days: Int): List<CalEvent>
    /** 打开系统日历的新建页（由你点保存，所以不算越权）。 */
    fun calendarInsert(title: String, startMillis: Long, endMillis: Long, location: String?): Boolean
    fun openApp(nameOrPackage: String): Boolean
    /** 起草短信或邮件：只打开编辑页，发送由你点。kind = sms / mail */
    fun draft(kind: String, to: String?, body: String): Boolean
    /** 当前屏幕的文字（无障碍）；银行、支付、密码类 App 返回 null。 */
    fun screenText(): String?
}

interface BrainNotifier {
    /** conversationId：这条是某位智能体说的（智能体团队），点开通知进它的会话 */
    fun notify(id: String, title: String, body: String, urgent: Boolean = false, conversationId: String? = null)
}

/** 触发一次后台任务（防抖由实现负责）。job 见 BrainJobs.run。 */
interface BrainTrigger {
    fun soon(job: String, delaySeconds: Long = 30)
}

/** 多模态处理：相册、PDF、批量图片。实现在 signals 模块（要用 ML Kit OCR 和 PdfRenderer）。 */
data class RawItem(
    /** sms / notification / screen / mail / album / file / chat / import */
    val source: String,
    val sender: String?,
    val text: String,
    val atMillis: Long = System.currentTimeMillis(),
    /** 出处：消息 id、文件名、邮件主题等，界面上「点开看来源」用 */
    val ref: String? = null,
)
interface MediaProcessor {
    /** 相册里最近 days 天新增的图片，逐张做本机文字识别，返回文字足够多的（截图、单据、通知）。已处理过的不再返回。 */
    suspend fun albumScan(days: Int): List<RawItem> = emptyList()
    /** 一个文件（PDF / 图片 / CSV 文本）→ 文字。uri 是 content:// 字符串。 */
    suspend fun fileText(uri: String): String? = null
    /** 批量图片 → 每张的文字（OCR 或看图）与汇总。返回 (逐张文字, 汇总一句话)。 */
    suspend fun processImages(imagesBase64: List<String>, note: String?): Pair<List<String>, String>
}

/** 这些接口没有实现（比如单测）时的空实现，保证 Hilt 图和单测都能起来。 */
object NoopActions : DeviceActions {
    override suspend fun calendarEvents(days: Int): List<CalEvent> = emptyList()
    override fun calendarInsert(title: String, startMillis: Long, endMillis: Long, location: String?) = false
    override fun openApp(nameOrPackage: String) = false
    override fun draft(kind: String, to: String?, body: String) = false
    override fun screenText(): String? = null
}
