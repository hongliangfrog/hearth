package com.hearth.core.ui

/**
 * 卡片出处行（D4）：「出处：账本 · 10月 23 笔流水；事项 · 办完 12 件」。
 * 标签过 TextSanitizer（内部编号不露给主人）、去空、去重、最多 3 个；没有就不显示。纯函数，单测。
 */
object CardEvidenceText {
    fun line(labels: List<String>): String? {
        val xs = labels.map { TextSanitizer.sanitize(it).trim() }.filter { it.isNotEmpty() }.distinct().take(3)
        return if (xs.isEmpty()) null else "出处：" + xs.joinToString("；")
    }
}
