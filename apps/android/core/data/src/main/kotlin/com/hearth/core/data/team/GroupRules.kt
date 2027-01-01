package com.hearth.core.data.team

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** 小结卡里的一件事：对应一条「待确认」记录。 */
@Serializable
data class SummaryItem(
    val pendingId: String,
    val line: String,
    val owner: String,
    val ownerName: String,
    /** open 等确认 / approved 办好了 / failed 没办成 / rejected 不办了 */
    val state: String = "open",
    val result: String? = null,
)

/** 小结卡（msg.kind = summary 的 meta）。 */
@Serializable
data class SummaryMeta(
    val title: String = "小结",
    val items: List<SummaryItem> = emptyList(),
    /** open / confirmed / revised */
    val state: String = "open",
)

/**
 * 群聊规则（docs/AGENT_TEAM_DESIGN.md 第 7 节），全是纯函数，单测覆盖：
 * 谁说话（@ 优先 → 选择器 → 关键词兜底）、可以沉默、每条最多 3 句、最多 2 轮、提议去重。
 */
object GroupRules {
    const val MAX_SPEAKERS = 3
    const val MAX_SENTENCES = 3
    const val MAX_ROUND2 = 2
    const val MAX_MEMBERS = 5

    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** 文字里被 @ 到的成员（按出现顺序，去重）。短名在成员里重复时不认短名。 */
    fun mentions(text: String, members: List<AgentDef>): List<String> {
        val aliasCount = members.flatMap { it.aliases() }.groupingBy { it }.eachCount()
        val out = LinkedHashSet<String>()
        var i = text.indexOf('@')
        while (i >= 0) {
            val after = text.substring(i + 1).trimStart()
            val hit = members.firstOrNull { m -> m.aliases().any { a -> (a == m.name || aliasCount[a] == 1) && after.startsWith(a) } }
            if (hit != null) out += hit.id
            i = text.indexOf('@', i + 1)
        }
        return out.toList()
    }

    /** 只是应一声（好的、谢谢、收到）：谁都不用接话。 */
    private val TRIVIAL = Regex("^(好的?|好嘞|好滴|嗯+|哦+|噢+|ok|okay|收到|谢谢|多谢|谢了|知道了|明白了?|行|可以|没问题|辛苦了|哈+|👌|👍|🙏)[。！!~～.,，\\s]*$", RegexOption.IGNORE_CASE)
    fun trivial(text: String): Boolean = TRIVIAL.matches(text.trim())

    private val NEEDS_REPLY = Regex("[？?]|吗|呢|怎么|如何|帮我|帮忙|能不能|可不可以|要不要|该不该|安排|提醒|记一|记下|记得|查|多少|几点|几号|哪|什么|推荐|建议|看看")
    /** 这句在问、在交代事（不能没人理）。 */
    fun needsReply(text: String): Boolean = !trivial(text) && NEEDS_REPLY.containsMatchIn(text)

    /**
     * 主人在回答同事刚问的话：主人上一句之后，同事说的话里以问号结尾的，由这几位接着说（不交给选择器）。
     * 只认短答（≤24 字、本身不带问号）；主人换了话题、又问了新问题，照常挑人。
     * 真机评测 20261101：家庭管家问「周六中午还是晚上？」，主人答「好的，那就中午吧」，选择器挑了大总管。
     */
    fun askedBy(text: String, history: List<com.hearth.core.data.agent.ChatMsg>, memberIds: Collection<String>): List<String> {
        val t = text.trim()
        if (t.length > 24 || t.contains('？') || t.contains('?')) return emptyList()
        val kinds = setOf(com.hearth.core.data.agent.MsgKind.SYSTEM, com.hearth.core.data.agent.MsgKind.SUMMARY)
        return history.filter { it.kind !in kinds }.takeLastWhile { it.role != "user" }
            .filter { it.role == "assistant" && it.content.trimEnd().let { c -> c.endsWith("？") || c.endsWith("?") } }
            .mapNotNull { it.sender?.takeIf { s -> s in memberIds } }.distinct().take(MAX_SPEAKERS)
    }

    const val MAX_LIST_ITEMS = 5
    private val LIST_ITEM = Regex("^\\s*([-•·*]|\\d{1,2}[.、)])\\s*\\S")

    /**
     * 每条最多 [n] 句：按句号、问号、感叹号、换行断句，超出的截掉；结尾的「依据：」「来源：」一行保留。
     * 连着的清单（每行一项）算一句，最多留 [maxItems] 项，多的写「…还有 N 条」
     * （电脑端回放 20261101：大总管列这周的事，清单按一行一句截，5 件只剩 2 件）。
     */
    fun capSentences(text: String, n: Int = MAX_SENTENCES, maxItems: Int = MAX_LIST_ITEMS): String {
        val t = text.trim()
        if (t.isEmpty()) return t
        val lines = t.lines()
        val tail = lines.lastOrNull()?.takeIf { Regex("^\\s*(依据|来源|出处)[:：]").containsMatchIn(it) }
        val main = (if (tail != null) lines.dropLast(1) else lines).joinToString("\n").trim()
        // 切成「单位」：一段清单是一个单位；正文按句子切
        val units = ArrayList<String>()
        val prose = StringBuilder()
        fun flushProse() {
            val sb = StringBuilder()
            for (ch in prose) {
                sb.append(ch)
                if (ch in "。！？!?\n") { if (sb.isNotBlank()) units += sb.toString(); sb.clear() }
            }
            if (sb.isNotBlank()) units += sb.toString()
            prose.clear()
        }
        var i = 0
        val ls = main.lines()
        while (i < ls.size) {
            if (LIST_ITEM.containsMatchIn(ls[i])) {
                flushProse()
                val items = ArrayList<String>()
                while (i < ls.size && LIST_ITEM.containsMatchIn(ls[i])) { items += ls[i]; i++ }
                val shown = items.take(maxItems).toMutableList()
                if (items.size > maxItems) shown += "…还有 ${items.size - maxItems} 条"
                units += shown.joinToString("\n") + "\n"
            } else {
                prose.append(ls[i]).append('\n')
                i++
            }
        }
        flushProse()
        val kept = units.take(n).joinToString("").trimEnd()
        return if (tail != null) kept.trimEnd() + "\n" + tail.trim() else kept
    }

    private val QUIET = Regex("^[（(【\\[]?\\s*(无|不用补充|无需补充|没有要补充的?|无补充|略)\\s*[）)】\\]]?[。.！!]?$")
    private val NOTHING_NEW = Regex("不用重复|不重复了|就不重复|不用再(建|记|提|说)|已经(记|建|说|提)了|同意|没什么要补充|没有要补充|我这边就不")
    /**
     * 后说的同事觉得前面已经说全了：只回了「（无）」，或者一句很短的「秘书已经记了，我这边不用重复建」——这一位不发言
     * （电脑端回放 20261101：这种话发出来就是噪音）。
     */
    fun isQuiet(text: String): Boolean = QUIET.matches(text.trim()) || (text.trim().length <= 30 && NOTHING_NEW.containsMatchIn(text))

    private val HANDOFF = Regex("不归我管|不是我管|不归我|归.{1,6}管|(直接)?问(问)?(他|她)|找(他|她)|直接问|交给|更在行|更专业|该找|应该找|去找|可以找|我不管|管不了|不在我")
    /**
     * 第 2 轮要接话的同事：@ 到的，加上「这个不归我管，你直接问健康营养师」这种点了名、没写 @ 的
     * （电脑端回放 20261101：财务管家这样转了一句，没人接，主人的问题就没人答了）。大总管不接第 2 轮：小结是系统出的，不用他来收。
     */
    fun handoffs(text: String, members: List<AgentDef>): List<String> {
        val at = mentions(text, members)
        val named = if (HANDOFF.containsMatchIn(text)) members.filter { m -> m.aliases().any { text.contains(it) } }.map { it.id } else emptyList()
        return (at + named).distinct().filter { it != AgentRoster.CHIEF }
    }

    /**
     * 两条回答说的差不多（三字片段重合超过 60%）：后一条不发（电脑端回放：两位都 @ 到时各说一遍「提醒放进小结了」）。
     * 短于 12 个字的不比（「放进小结了」这种）。
     */
    fun nearDuplicate(a: String, b: String): Boolean {
        val x = norm(a)
        val y = norm(b)
        if (x.length < 12 || y.length < 12) return false
        val gx = x.windowed(3).toSet()
        val gy = y.windowed(3).toSet()
        return gx.intersect(gy).size.toDouble() / minOf(gx.size, gy.size) > 0.6
    }

    /**
     * @ 只能 @ 群里的人：「@主人」去掉；@ 了不在群里的同事，留名字去掉 @（不然看着像他在群里，第 2 轮也不会有人接）。
     * [allNames] 是团队里所有人的名字（认得出来才动）。
     */
    fun tidyMentions(text: String, members: List<AgentDef>, allNames: List<String>): String {
        var t = text.replace(Regex("@\\s*主人[\\s,，:：]*"), "")
        val inGroup = members.flatMap { it.aliases() }
        for (name in allNames.sortedByDescending { it.length }) {
            if (inGroup.any { it == name || name.startsWith(it) }) continue
            t = t.replace(Regex("@\\s*" + Regex.escape(name)), name)
        }
        return t.replace(Regex("[ \\t]{2,}"), " ").trim()
    }

    private val INTERNAL = Regex("回复里只说|不要说已经办好|系统核对|不要重复刚才的话|如实告诉主人")

    /**
     * 群里的一条回答整理一下（电脑端群聊回放 20261101 看到的）：去掉模型学着记录格式加的「【自己的名字】」「名字：」开头，
     * 去掉原样复述的内部提示句，「已办好：已放进小结…」只留「放进小结了」。
     */
    fun cleanReply(text: String, selfName: String): String {
        var t = text.trim()
        repeat(2) { t = t.removePrefix("【$selfName】").removePrefix("$selfName：").removePrefix("$selfName:").trim() }
        t = t.replace(Regex("^已办好[:：]\\s*(已作为提议|已放进小结)"), "$1")
        val kept = t.split(Regex("(?<=[。！？!?\\n])")).filterNot { INTERNAL.containsMatchIn(it) }.joinToString("")
        return kept.replace(Regex("。{2,}"), "。").trim()
    }

    /** 解析选择器的输出 {"speakers":["finance"]}：只认成员里的 id，最多 3 位；解析不了返回 null（走关键词兜底）。 */
    fun parseSelector(raw: String, memberIds: List<String>): List<String>? {
        val a = raw.indexOf('{')
        val z = raw.lastIndexOf('}')
        if (a < 0 || z <= a) return null
        val obj = runCatching { Json.parseToJsonElement(raw.substring(a, z + 1)) as? JsonObject }.getOrNull() ?: return null
        val arr = obj["speakers"] as? JsonArray ?: return null
        return arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }.filter { it in memberIds }.distinct().take(MAX_SPEAKERS)
    }

    /** 关键词兜底：按分管关键词命中数挑最多 2 位；都不沾边返回空。 */
    fun keywordPick(text: String, members: List<AgentDef>): List<String> =
        members.map { m -> m to m.keywords.count { k -> k.isNotBlank() && text.contains(k) } }
            .filter { it.second > 0 }.sortedByDescending { it.second }.take(2).map { it.first.id }

    /**
     * 两条提议是不是同一件事（几位同事提了同一件事只办一次）：去掉标点空白后相同，或一条包含另一条；
     * 提醒、事项、日程这几种「到点要办」的，说的是同一件事（「提醒：交物业费」和「记事项：交物业费，11月25日前」）也算一件，
     * 用和事项去重同一套相似度（MatterSimilarity）。
     */
    fun sameProposal(a: String, b: String): Boolean {
        val x = norm(a)
        val y = norm(b)
        if (x.isEmpty() || y.isEmpty()) return false
        if (x == y || (x.length >= 6 && y.contains(x)) || (y.length >= 6 && x.contains(y))) return true
        val (ka, ca) = split(a)
        val (kb, cb) = split(b)
        if (ca.isEmpty() || cb.isEmpty()) return false
        if (ka == "加进购物清单" && kb == "加进购物清单" && sameShopping(a.substringAfter('：'), b.substringAfter('：'))) return true
        val timed = setOf("提醒", "记事项", "记日程")
        val sameKind = ka == kb || (ka in timed && kb in timed)
        return sameKind && (norm(ca) == norm(cb) || com.hearth.core.data.brain.MatterSimilarity.same(ca, cb))
    }

    /**
     * 两份购物清单说的是不是同一批东西：短的那份有一半以上的东西，在另一份里能找到
     * （名字相同，或一个包含另一个：「零食」「儿童零食」）。电脑端群聊回放 20261105：
     * 家庭管家和大总管各列了一份出游清单，小结里两份都在。
     */
    private fun sameShopping(a: String, b: String): Boolean {
        fun items(s: String) = s.split('、', ',', '，').map { norm(it) }.filter { it.length >= 2 }
        val x = items(a)
        val y = items(b)
        if (x.isEmpty() || y.isEmpty()) return false
        val (small, big) = if (x.size <= y.size) x to y else y to x
        val hit = small.count { s -> big.any { t -> t == s || t.contains(s) || s.contains(t) } }
        return hit * 2 >= small.size
    }

    /** 「记事项：交物业费，11月25日前」→（记事项, 交物业费） */
    private fun split(line: String): Pair<String, String> {
        val i = line.indexOf('：')
        if (i <= 0) return "" to ""
        return line.substring(0, i).trim() to line.substring(i + 1).substringBefore('，').trim()
    }

    private fun norm(s: String) = s.replace(Regex("[\\s，。、：:；;！!？?（）()「」\"'·•\\-]"), "")

    /** 提议去重：返回（保留的，重复的）。 */
    fun dedupe(items: List<SummaryItem>): Pair<List<SummaryItem>, List<SummaryItem>> {
        val kept = ArrayList<SummaryItem>()
        val dup = ArrayList<SummaryItem>()
        for (it in items) if (kept.any { k -> sameProposal(k.line, it.line) }) dup += it else kept += it
        return kept to dup
    }

    private val CIRCLED = "①②③④⑤⑥⑦⑧⑨⑩"

    /** 小结卡的文字（列表里、复制时用；卡片本身按 meta 画）。 */
    fun summaryText(meta: SummaryMeta): String = buildString {
        append(meta.title).append("（确认后才办）：")
        meta.items.forEachIndexed { i, it -> append("\n").append(CIRCLED.getOrElse(i) { '·' }).append(' ').append(it.line).append(" · ").append(it.ownerName) }
    }

    fun encode(meta: SummaryMeta): String = json.encodeToString(SummaryMeta.serializer(), meta)
    fun decode(raw: String?): SummaryMeta? = raw?.let { runCatching { json.decodeFromString(SummaryMeta.serializer(), it) }.getOrNull() }

    /** 群名：没起名时用成员名字拼。 */
    fun defaultTitle(members: List<AgentDef>): String = members.filter { it.id != AgentRoster.CHIEF }.joinToString("、") { it.name }.take(20).ifBlank { "群聊" }
}
