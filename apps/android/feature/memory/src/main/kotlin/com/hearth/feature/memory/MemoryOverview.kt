package com.hearth.feature.memory

import com.hearth.core.model.Memory
import com.hearth.core.model.Visibility

/*
 * 记忆页的概览（docs/UI_REDESIGN.md 5.4）：
 * “我对你的了解”大卡的文字、分类文件夹网格。纯函数，便于测试。
 */

/** 一个分类文件夹。 */
data class MemoryFolder(val name: String, val count: Int, val sample: String?)

/** 按分组统计的文件夹，数量多的在前，固定顺序打破平局；空分组不出现。 */
fun memoryFolders(memories: List<Memory>): List<MemoryFolder> =
    MEMORY_GROUPS.mapNotNull { g ->
        val items = memories.filter { memoryGroup(it) == g }
        if (items.isEmpty()) null else MemoryFolder(g, items.size, items.maxByOrNull { it.updatedAt }?.content)
    }.sortedWith(compareByDescending<MemoryFolder> { it.count }.thenBy { MEMORY_GROUPS.indexOf(it.name) })

/**
 * “我对 X 的了解”：把最近更新、内容较长的几条记忆串成一段话。
 * 只用来预览，完整内容在记忆列表里；没有记忆时给出邀请语。
 */
data class KnowledgeSummary(val title: String, val updatedAt: String?, val text: String, val count: Int)

fun knowledgeSummary(name: String, memories: List<Memory>, maxChars: Int = 220): KnowledgeSummary {
    // 主人名字没设（本机模式默认是「我」）时说「我对你的了解」，不出现「我对 我 的了解」
    val title = if (name.isBlank() || name == "我" || name == "你") "我对你的了解" else "我对${name}的了解"
    // 只拿「像一条了解」的记忆来串：太短的寒暄（hi、hello、好的）和重复的不进摘要（走查：卡片被一屏 hello 占满）
    val useful = memories.sortedByDescending { it.updatedAt }
        .map { it to it.content.trim().trimEnd('。', '.', '；', ';') }
        .filter { (_, line) -> isInformative(line) }
        .distinctBy { (_, line) -> line }
    if (useful.isEmpty()) {
        return KnowledgeSummary(title, null, "我还不太了解你。多和我聊聊，或者告诉我“请记住……”，比如家人的过敏、生日、常用的户号。", memories.size)
    }
    val text = buildString {
        for ((_, line) in useful) {
            if (isNotEmpty()) append("；")
            append(line)
            if (length >= maxChars) break
        }
        append("。")
    }.let { if (it.length > maxChars) it.take(maxChars).trimEnd('；', '，', ',') + "……" else it }
    return KnowledgeSummary(title, useful.first().first.updatedAt, text, memories.size)
}

/** 一条记忆值不值得放进「了解」摘要：去掉标点后至少 3 个字（「不吃辣」算），不是纯寒暄，也不是单个英文词。 */
internal fun isInformative(line: String): Boolean {
    val plain = line.lowercase().replace(Regex("[\\s\\p{Punct}，。！？、；：]"), "")
    if (plain.length < 3) return false
    if (GREETING.matches(plain)) return false
    if (Regex("^[a-z]+$").matches(plain) && plain.length < 8) return false
    return true
}

private val GREETING = Regex("^(hi|hello|hey|test|测试|你好|您好|好的|谢谢|嗯+|哈+|ok)+$")

/** 家庭共享的条数（用于页面上的小标签）。 */
fun sharedCount(memories: List<Memory>): Int = memories.count { it.visibility == Visibility.Household }

/** 分钟数写成“2 小时 5 分钟”。（设备数据卡也用它：同一个包里不要养两个同名函数）*/
fun durationText(minutes: Int): String = when {
    minutes >= 60 -> "${minutes / 60} 小时 ${minutes % 60} 分钟"
    else -> "$minutes 分钟"
}

/** 文件夹里的“N 项”文案；0 项显示“空”。*/
fun folderCountText(count: Int): String = if (count == 0) "空" else "$count 项"
