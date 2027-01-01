package com.hearth.core.data.brain

/**
 * 日记里的"下一步"（V2 日记行动率）：日记里写了「明天要…」「下周得…」「记得…」「待办」的句子，
 * 就是主人自己想做的事。管家把它们找出来，晚上轻轻问一句"要不要帮你记成待办"，
 * 后来有没有做，用同一批关键词到之后的日记 / 事务里核对。纯函数，可单测。
 */
object DiaryActions {
    private val INTENT = Regex("(明天|后天|下周[一二三四五六日天]?|周[一二三四五六日天]|这周|月底|下个月|过两天|回头|有空)?[^。！？\\n]{0,10}?(需要|记得|别忘了|一定要|打算|准备|计划|应该|要|得)([^。！？\\n]{3,40})")
    private val EXPLICIT = Regex("(待办|TODO|todo|下一步|to-do)[：:\\s]*([^。！？\\n]{3,40})")
    private val PAST_OR_NEG = Regex("不要|不用|不必|不得不|不需要|不应该|用不着")

    data class Found(val text: String, val whenHint: String?)

    fun extract(diary: String, maxItems: Int = 5): List<Found> {
        val out = LinkedHashMap<String, Found>()
        for (line in diary.lines()) {
            val l = line.trim()
            if (l.length < 6) continue
            EXPLICIT.find(l)?.let { m -> out.putIfAbsent(m.groupValues[2].trim(), Found(m.groupValues[2].trim(), null)) }
            for (m in INTENT.findAll(l)) {
                val whenHint = m.groupValues[1].ifBlank { null }
                val body = (m.groupValues[2] + m.groupValues[3]).trim()
                if (PAST_OR_NEG.containsMatchIn(body)) continue
                if (whenHint == null && !Regex("记得|别忘了|一定要|打算|准备").containsMatchIn(body)) continue
                out.putIfAbsent(body, Found(body, whenHint))
            }
            if (out.size >= maxItems) break
        }
        return out.values.take(maxItems)
    }

    /** 后来有没有做：之后的文字里是否出现了这件事的关键词（至少 2 个关键片段）。 */
    fun closed(item: String, laterTexts: List<String>): Boolean {
        val keys = keywords(item)
        if (keys.isEmpty()) return false
        return laterTexts.any { t -> keys.count { t.contains(it) } >= minOf(2, keys.size) && Regex("完成|做了|办了|搞定|已经|交了|买了|去了|约了|缴了|付了").containsMatchIn(t) }
    }

    fun keywords(item: String): List<String> {
        val han = item.filter { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
        val out = linkedSetOf<String>()
        for (i in 0 until han.length - 1) {
            val bi = han.substring(i, i + 2)
            if (bi[0] in STOP_CHARS || bi[1] in STOP_CHARS || bi in STOP) continue
            out += bi
        }
        return out.take(6)
    }

    private const val STOP_CHARS = "的了吗呢吧啊呀么是在有和与及我你他她它们去过要会能把被就都也还又再给要得需记别忘打算准备计划应该一定"
    private val STOP = setOf("明天", "后天", "下周", "这个", "那个", "一下", "自己", "还有", "然后")
}
