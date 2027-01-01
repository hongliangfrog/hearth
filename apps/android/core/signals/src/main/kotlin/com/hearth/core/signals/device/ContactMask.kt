package com.hearth.core.signals.device

/*
 * 通讯录脱敏（需求 10.1 的 `device_contacts_lookup`、R05 W9.2）：
 * 管家只需要“认出是哪个人”，完整号码留在手机上。
 * 要拨号 / 发短信时，管家把**姓名**交给起草能力（`device_draft_*`），由本机自己查完整号码，
 * 完整号码从不经管家的手，也不出手机。
 */
object ContactMask {

    /** 保留的尾部位数：够主人认出是谁，不够拿去打骚扰电话。 */
    private const val TAIL = 4

    /** 只留数字（去掉空格、横线、括号、+86 的前缀符号）。 */
    fun digits(phone: String?): String = phone?.filter { it.isDigit() }.orEmpty()

    /**
     * `13800001234` → `****1234`；`138-0000-1234` 同样结果。
     * 号码太短（分机号、110 之类的三位数）全部遮成 `****`——宁可不给线索。
     */
    fun mask(phone: String?): String {
        val d = digits(phone)
        return if (d.length <= TAIL) "****" else "****" + d.takeLast(TAIL)
    }

    /** 一行展示：`王老师（****1234）`；没号码就只给名字。 */
    fun display(name: String?, phone: String?): String {
        val n = name?.trim()?.takeIf { it.isNotEmpty() } ?: "未命名联系人"
        val d = digits(phone)
        return if (d.isEmpty()) n else "$n（${mask(phone)}）"
    }

    /** 是否是可以在本机还原的完整号码（至少 5 位数字）。 */
    fun hasNumber(phone: String?): Boolean = digits(phone).length >= 5
}
