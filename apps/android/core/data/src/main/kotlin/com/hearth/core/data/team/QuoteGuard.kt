package com.hearth.core.data.team

/**
 * 认知伙伴的引用必须和日记原文一字不差（docs/AGENT_TEAM_DESIGN.md 第 10 节阶段 2）：
 * 回答里「你写过：「…」」这类引用，在日记和记下的观点里找不到原文（只忽略空白和标点），就删掉那一句并如实说明。纯函数，单测。
 */
object QuoteGuard {
    private val QUOTE = Regex("(写过|写道|写着|写了|说过|记过|记下过|提到过|日记里|日记中|原话)[^「\\n]{0,12}「([^」]{6,160})」")
    private val PUNCT = Regex("[\\s，。、！？；：,.!?;:…'\"“”‘’「」《》()（）\\-—·]")

    fun norm(s: String): String = s.replace(PUNCT, "")

    /** 返回（整理后的回答, 删掉的引用）。found(规整后的引用) 判断原文里有没有。 */
    fun verify(answer: String, found: (String) -> Boolean): Pair<String, List<String>> {
        val bad = QUOTE.findAll(answer).map { it.groupValues[2] }.filter { q -> norm(q).length >= 4 && !found(norm(q)) }.toList()
        if (bad.isEmpty()) return answer to emptyList()
        val sentences = answer.split(Regex("(?<=[。！？!?\\n])"))
        val kept = sentences.filterNot { s -> bad.any { s.contains(it) } }.joinToString("").trim()
        val note = "（有${if (bad.size > 1) " ${bad.size} " else "一"}句引用我没在你的日记里找到原文，删掉了，免得说错。）"
        return (if (kept.isBlank()) note else "$kept\n$note") to bad
    }
}
