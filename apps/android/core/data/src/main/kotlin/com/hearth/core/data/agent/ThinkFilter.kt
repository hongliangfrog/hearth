package com.hearth.core.data.agent

/**
 * 云端模型偶尔把内部推理的占位吐进正文（实测：整条回答只有「[思考过程——内部推理，请勿朗读或引用]」），
 * 或者带 <think>…</think>。流式输出时边收边滤：可能是标记开头的先扣住，确认不是再放出去。
 * 一轮一个实例（V3 0.7：回答里不能有无关内容）。
 */
class ThinkFilter {
    private val buf = StringBuilder()
    private var inThink = false
    private var decided = false

    /** 收到一段增量，返回可以立刻显示的部分（可能为空）。 */
    fun feed(delta: String): String {
        if (decided && !inThink) return delta
        buf.append(delta)
        val out = StringBuilder()
        while (true) {
            if (inThink) {
                val end = buf.indexOf("</think>")
                if (end < 0) return out.toString()
                buf.delete(0, end + "</think>".length); inThink = false; continue
            }
            val s = buf.toString()
            val t = s.trimStart()
            when {
                t.startsWith("<think>") -> { buf.setLength(0); buf.append(t.removePrefix("<think>")); inThink = true }
                MARKER.find(t)?.let { it.range.first == 0 } == true -> { val m = MARKER.find(t)!!; buf.setLength(0); buf.append(t.substring(m.range.last + 1).trimStart()) }
                t.isEmpty() || couldBeMarker(t) -> return out.toString()
                else -> { decided = true; out.append(s); buf.setLength(0); return out.toString() }
            }
        }
    }

    /** 收尾：没等到结论的残留（不是标记）照常放出去。 */
    fun flush(): String {
        if (inThink) return ""
        val t = buf.toString(); buf.setLength(0)
        return if (couldBeMarker(t.trimStart()) && t.trimStart().startsWith("[思考")) "" else t
    }

    companion object {
        private val MARKER = Regex("^[\\[【（(]\\s*(思考过程|内部推理|思考中)[^\\]】）)]{0,40}[\\]】）)]")
        private val PREFIXES = listOf("<think>", "[思考过程", "【思考过程", "(思考过程", "（思考过程", "[内部推理", "【内部推理", "[思考中")
        private fun couldBeMarker(t: String) = t.length < 48 && PREFIXES.any { p -> p.startsWith(t) || t.startsWith(p) }

        private val CLAIM = Regex("(已经?|帮你|给你|都)(把.{0,24}?)?(标记|记下|记好|记入|记进|存入|存好|设好|设置好?|取消|删除|删掉|建好|改好|改成|更新|记账|安排好|添加|排进)|已(办完|完成|处理)|标记为(办完|完成|已办)|(这件事|这项|这个|那件事)就?不用(再)?(办|交|做|管|去)了")
        private val NEGATED = Regex("(没|未|不能|无法|做不了|办不了|失败)")

        /**
         * 回答说「已经办好了」，这一轮却没有任何写操作成功——模型在编（实测：「快递已经取了」→ 只查了列表就说已标记办完）。
         * 否定句（没办成、做不了）不算。纯函数，可单测。
         */
        fun claimsUnbackedWrite(answer: String, anyWriteSucceeded: Boolean): Boolean =
            !anyWriteSucceeded && CLAIM.containsMatchIn(answer.take(200)) && !NEGATED.containsMatchIn(answer.take(60))

        private val PROPOSAL_CLAIM = Regex("(放|记|加)(进|到|入)了?小结")
        /**
         * 群聊里说「放进小结了」，这一轮却没调成任何工具（电脑端回放 20261101：财务管家说「28元午饭，记进小结了」，其实没提议，小结里没有这笔）。
         * 否定句（还没放进小结）不算。纯函数，可单测。
         */
        fun claimsProposal(answer: String, anyWriteSucceeded: Boolean): Boolean =
            !anyWriteSucceeded && PROPOSAL_CLAIM.containsMatchIn(answer) && !Regex("(没|还没|未|不)(有)?(放|记|加)(进|到|入)").containsMatchIn(answer)

        private val REMINDER_CLAIM = Regex("[^。！？!?\\n]*((排|设|建|定|加)(了|好)[^。！？!?\\n]{0,24}提醒|提醒(已经)?(设|排|建)好|每(天|晚|周)[^。！？!?\\n]{0,14}提醒你)[^。！？!?\\n]*[。！!]?")
        /**
         * 这一轮建提醒被程序拦下了（刚建了计划、刚记了会自动催办的事项、主人只是在问），回答却说「给你排了每晚 20:30 的读书提醒」：
         * 把这句删掉（电脑端回放 20261101）。纯函数，可单测。
         */
        fun dropReminderClaims(answer: String): String {
            val t = REMINDER_CLAIM.replace(answer, "")
            return if (t.isBlank()) answer else t.replace(Regex("\\n{3,}"), "\n\n").trim()
        }

        private val CUT_TAIL = Regex("(\\*\\*|[：:，,、（(]|\\n\\s*\\d+[.、]\\s*(\\*\\*)?)\\s*$")

        /**
         * 回答被截在半句（实测云端偶尔在「包括：\n\n1. 连续一周每天」处就结束了，finish_reason 却是 stop）：
         * 结尾是冒号、逗号、顿号、未闭合的加粗、刚起头的列表序号。纯函数，可单测。
         */
        fun looksTruncated(answer: String): Boolean {
            val t = answer.trimEnd()
            if (t.isEmpty()) return false
            if (CUT_TAIL.containsMatchIn(t)) return true
            // 列举题只写出一条、而且这条没写完（没有句号、括号、日期收尾）
            val items = t.lines().filter { Regex("^\\s*\\d+[.、]").containsMatchIn(it) }
            val last = t.lines().last().trim()
            if (items.size == 1 && Regex("^\\d+[.、]").containsMatchIn(last) && !Regex("[。！？.!?）)】\\d]$").containsMatchIn(last)) return true
            // 加粗没闭合
            return Regex("\\*\\*").findAll(t).count() % 2 == 1
        }

        // 「要不要我…」这种主动提的可以长一点（「要不要我帮你把这件事建成有截止提醒的事项（比如定在11月中旬前办完）？」）
        private val OFFER = Regex("^(要不要我|需不需要我|需要的话|如果需要|需要我)[^。！？!?\\n]{0,50}[？?。!！]?$|^(要不要|需不需要)[^。！？!?\\n]{0,30}[？?。!！]?$|^要我[^。！？!?\\n]{0,40}吗[？?]$")

        /**
         * 回答结尾的「要不要我现在帮你建一个？」去掉：答完就结束（提示词早有这条，模型仍常加，改用规则兜底）。
         * 只看最后一句；整段只有这一句时原样返回（那就是在正经问主人）。scripts/oda/replay.py 的 strip_trailing_offer 与此一致。
         */
        fun stripTrailingOffer(answer: String): String {
            var t = answer.trimEnd()
            var changed = false
            // 最多去掉两句：「要不要我帮你建成事项？你说一声我就建。」（电脑端回放 20261101）
            repeat(2) {
                val cut = t.dropLast(1).indexOfLast { it in "。！？!?\n" }
                if (cut < 0) return@repeat
                val last = t.substring(cut + 1).trim()
                val head = t.substring(0, cut + 1).trimEnd()
                if (head.isBlank()) return@repeat
                if (OFFER.matches(last) || FILLER.matches(last)) { t = head; changed = true }
            }
            // 最后一句的后半句是提议（「…自己操作；需要的话我可以把金额起草好给你看。」）：只去掉后半句
            val lastStart = t.dropLast(1).indexOfLast { it in "。！？!?\n" } + 1
            val last = t.substring(lastStart)
            OFFER_TAIL.find(last)?.takeIf { it.range.first >= 6 }?.let { m ->
                t = t.substring(0, lastStart) + last.substring(0, m.range.first).trimEnd('，', ',', '；', ';', ' ', '—') + "。"
                changed = true
            }
            return if (changed) t else answer
        }
        private val FILLER = Regex("^(你)?(说一声|跟我说一声|告诉我一声|说一下)[^。！？!?\\n]{0,12}[。!！]?$")
        private val OFFER_TAIL = Regex("([，,；;]|——?)\\s*[^，,；;。！？!?\\n—]{0,8}?(要不要我|需不需要我|需要的话|如果需要|需要我)[^。！？!?\\n]{0,40}[？?。!！]?$")

        /** 非流式场景：整段过滤。 */
        fun clean(text: String): String = ThinkFilter().let { it.feed(text) + it.flush() }
    }
}

/**
 * 一轮里同一个写工具调了两次：是不是同一件事（是就拦第二次，不是就照办）。纯函数，可单测。
 * 比标题、内容这类字段（事项去重同一套相似度）；记账比金额和对象；什么可比的字段都没有，按同一件事算（以前的做法）。
 */
object WriteSame {
    private val TEXT_KEYS = listOf("title", "items", "text", "front", "book", "content", "question", "instruction")
    private fun s(o: kotlinx.serialization.json.JsonObject, k: String) = (o[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim().orEmpty()
    fun same(tool: String, a: kotlinx.serialization.json.JsonObject, b: kotlinx.serialization.json.JsonObject): Boolean {
        if (tool == "txn_add") return s(a, "amount") == s(b, "amount") && close(s(a, "merchant").ifBlank { "-" }, s(b, "merchant").ifBlank { "-" }, 2)
        val k = TEXT_KEYS.firstOrNull { s(a, it).isNotEmpty() && s(b, it).isNotEmpty() } ?: return true
        return close(s(a, k), s(b, k), 4)
    }
    /** 相同、一条包含另一条（「交物业费」和「交物业费 2380 元」），或事项去重的相似度够了 */
    private fun close(x: String, y: String, minLen: Int): Boolean {
        val nx = x.replace(NOISE, "")
        val ny = y.replace(NOISE, "")
        return x == y || (minOf(nx.length, ny.length) >= minLen && (nx.contains(ny) || ny.contains(nx))) || com.hearth.core.data.brain.MatterSimilarity.same(x, y)
    }
    private val NOISE = Regex("[\\s，,。：:、；;！!？?\"“”'‘’（）()]")
}
