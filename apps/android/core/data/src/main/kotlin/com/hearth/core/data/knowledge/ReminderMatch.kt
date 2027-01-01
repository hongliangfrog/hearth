package com.hearth.core.data.knowledge

/** 删提醒、改事项时按 id 前缀或标题找（D5，纯函数可单测）。 */
object ReminderMatch {
    sealed interface Result {
        data class One(val id: String) : Result
        data class Many(val ids: List<String>) : Result
        data object None : Result
    }

    private val FILLER = Regex("(那件事|那个|这个|的|提醒|闹钟|删掉|删除|取消|一下|帮我|把|明早|明天|今晚|今天|早上|晚上|上午|下午|已经|搞定了|搞定|办完了|办完|交完了|交完|完成了|不用了|了)")

    fun pick(items: List<Pair<String, String>>, query: String): Result {
        val q = query.trim()
        if (q.isEmpty()) return Result.None
        // 1. id 前缀（≥ 4 位，十六进制与连字符）
        if (q.length >= 4 && q.matches(Regex("[0-9a-fA-F-]+"))) {
            val hit = items.filter { it.first.startsWith(q, ignoreCase = true) }
            if (hit.size == 1) return Result.One(hit.single().first)
            if (hit.size > 1) return Result.Many(hit.map { it.first })
        }
        // 2. 标题包含整句
        items.filter { it.second.contains(q) }.let { if (it.size == 1) return Result.One(it.single().first); if (it.size > 1) return Result.Many(it.map { x -> x.first }) }
        // 3. 去掉口头词后的核心词（「明早给妈妈打电话那个提醒」→「给妈妈打电话」）
        val core = FILLER.replace(q, " ").split(' ').map { it.trim() }.filter { it.length >= 2 }
        if (core.isEmpty()) return Result.None
        var scored = items.map { it to core.count { w -> it.second.contains(w) } }.filter { it.second > 0 }
        // 整词对不上时按两字片段算（「体检约好了」对「预约体检」：共有「体检」）
        if (scored.isEmpty()) {
            val grams = core.flatMap { w -> w.windowed(2) }.toSet()
            scored = items.map { it to grams.count { g -> it.second.contains(g) } }.filter { it.second > 0 }
        }
        val best = scored.maxOfOrNull { it.second } ?: return Result.None
        val top = scored.filter { it.second == best }.map { it.first.first }
        return if (top.size == 1) Result.One(top.single()) else Result.Many(top)
    }
}
