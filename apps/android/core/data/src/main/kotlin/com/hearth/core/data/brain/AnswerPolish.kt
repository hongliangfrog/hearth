package com.hearth.core.data.brain

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 把时间说成人话（2026-10-31 输出质量打磨）：「2026-11-01 08:00」→「明天早上 8 点」。纯函数，可单测。
 * 快路径的提醒回复、答案里残留的机器时间、Today 页的「已逾期」都用这一套，口径一致。
 */
object SpokenTime {
    private val WEEK = "一二三四五六日"

    fun day(d: LocalDate, today: LocalDate): String {
        val diff = java.time.temporal.ChronoUnit.DAYS.between(today, d)
        val md = "${d.monthValue}月${d.dayOfMonth}日"
        return when {
            diff == 0L -> "今天"
            diff == 1L -> "明天"
            diff == 2L -> "后天"
            diff == -1L -> "昨天"
            diff in 3..6 -> "周${WEEK[d.dayOfWeek.value - 1]}（$md）"
            d.year != today.year -> "${d.year}年$md"
            else -> md
        }
    }

    fun clock(h: Int, m: Int): String {
        val part = when (h) {
            in 0..4 -> "凌晨"; in 5..8 -> "早上"; in 9..10 -> "上午"; 11, 12 -> "中午"; in 13..17 -> "下午"; else -> "晚上"
        }
        val h12 = if (h > 12) h - 12 else if (h == 0) 12 else h
        val min = when (m) { 0 -> ""; 30 -> "半"; else -> " $m 分" }
        return "$part $h12 点$min"
    }

    fun of(t: LocalDateTime, now: LocalDateTime): String = day(t.toLocalDate(), now.toLocalDate()) + clock(t.hour, t.minute)

    private val MACHINE = Regex("(20\\d\\d)-(\\d\\d)-(\\d\\d)[ T](\\d\\d):(\\d\\d)")
    private val FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    /** 文字里的「2026-11-01 08:00」都换成人话；解析不了的不动。 */
    fun humanize(text: String, now: LocalDateTime): String = MACHINE.replace(text) { m ->
        runCatching { of(LocalDateTime.parse("${m.groupValues[1]}-${m.groupValues[2]}-${m.groupValues[3]} ${m.groupValues[4]}:${m.groupValues[5]}", FMT), now) }.getOrDefault(m.value)
    }.let { DUP_DAY.replace(it, "$1") }

    /** 模型写「今天 2026-10-31 18:00」时换完会变成「今天 今天晚上 6 点」：去掉重复的那个日子 */
    private val DUP_DAY = Regex("(今天|明天|后天|昨天|\\d{1,2}月\\d{1,2}日)\\s*\\1")
}

/**
 * 回答的最后一道整理（纯函数，可单测；规则与 scripts/oda/answer_lint.py 对应）：
 * 机器时间说成人话、空列表项 / 悬空小标题 / 双冒号 / 内部标签去掉、同一个日期注释只留第一处。
 */
object AnswerPolish {
    private val EMPTY_BULLET = Regex("(?m)^\\s*[•·\\-*]\\s*$\\n?")
    private val DOUBLE_COLON = Regex("([：:])\\s*[：:]")
    private val RAW_TAG = Regex("\\[(证件|保单|车辆|证照|健康|家人|学校|居家|孩子|other|doc)\\]\\s?")
    private val ID_NOTE = Regex("[（(]id=[0-9a-z]{4,}[)）]")
    private val DATE_NOTE = Regex("[（(](20\\d\\d-\\d\\d-\\d\\d)[)）]")
    private val SPACE_AFTER_PAREN = Regex("([）)])\\s+(?=[\\u4e00-\\u9fa5])")
    private val MANY_BLANK = Regex("\\n{3,}")
    /** 单独一行的工具名（模型偶尔把要调的工具名当文字吐出来，真机 20261031：「knowledge_search」） */
    private val TOOL_LINE = Regex("(?m)^\\s*[a-z]+_[a-z_]+\\s*$\\n?")

    fun clean(text: String, now: LocalDateTime): String {
        var t = SpokenTime.humanize(text, now)
        t = EMPTY_BULLET.replace(t, "")
        t = TOOL_LINE.replace(t, "")
        t = DOUBLE_COLON.replace(t, "$1")
        t = RAW_TAG.replace(t, "")
        t = ID_NOTE.replace(t, "")
        t = SPACE_AFTER_PAREN.replace(t, "$1")
        t = dropDanglingHeading(t)
        t = collapseDateNotes(t)
        t = FILE_PATH.replace(t, "")
        t = NO_SOURCE.replace(t, "")
        t = plainDates(t, now.toLocalDate())
        t = capList(t)
        t = lessBold(t)
        return MANY_BLANK.replace(t, "\n\n").trim()
    }

    /** 「来源：搜索结果未提供具体网站名」这种没有来源的来源行（电脑端回放 20261101） */
    private val NO_SOURCE = Regex("(?m)^\\s*来源[:：][^\\n]*(未提供|没有提供|没写|未注明|无具体|不详)[^\\n]*$\\n?")
    private val DATE_ONLY = Regex("(?<![\\d\\-/.])(20\\d\\d)-(\\d{1,2})-(\\d{1,2})(?![\\d:\\-])")

    /**
     * 正文里的「2026-12-20」说成「12月20日」（不是今年的带上年份）。括号里的不动：那是引用日记的出处（2026-10-07），出处要对得上。
     * 带钟点的（2026-12-20 18:00）由 SpokenTime.humanize 先处理。真机 20261101：「年检到期：2026-12-20（星期日）」。
     */
    fun plainDates(t: String, today: java.time.LocalDate): String = DATE_ONLY.replace(t) { m ->
        val open = maxOf(t.lastIndexOf('（', m.range.first), t.lastIndexOf('(', m.range.first))
        val close = maxOf(t.lastIndexOf('）', m.range.first), t.lastIndexOf(')', m.range.first))
        val inParens = open > close && m.range.first - open <= 2
        val y = m.groupValues[1].toInt()
        val mo = m.groupValues[2].toInt()
        val d = m.groupValues[3].toInt()
        if (inParens || mo !in 1..12 || d !in 1..31) m.value else if (y == today.year) "${mo}月${d}日" else "${y}年${mo}月${d}日"
    }

    /** 本机文件路径（「（ life/personal/建议_…md ）」）对主人没用 */
    private val FILE_PATH = Regex("[（(]\\s*`?[\\w\\u4e00-\\u9fa5./-]+/[\\w\\u4e00-\\u9fa5.-]+\\.(md|txt|json|pdf|csv)`?\\s*[)）]")
    private val ITEM = Regex("^\\s*([-•·*]|\\d{1,2}[.、)])\\s+")

    /**
     * 同一个清单超过 8 条：只留前 8 条，后面写「还有 N 条」（真机 20261031：「还有哪些事没办」「上周做了什么」要滑好几屏）。
     * 只数顶格的列表项；中间隔着小标题的算不同清单。
     */
    fun capList(t: String, max: Int = 8): String {
        val out = ArrayList<String>()
        var run = 0
        var hidden = 0
        var blank = false
        fun flush() { if (hidden > 0) { out += "…还有 $hidden 条"; hidden = 0 }; if (run > 0 && blank) out += ""; run = 0; blank = false }
        for (line in t.lines()) {
            if (ITEM.containsMatchIn(line) && !line.startsWith("  ")) {
                run++
                if (run > max) { hidden++; continue }
                out += line
            } else if (line.isBlank() && run > 0) {
                blank = true // 清单后面的空行留到下一段前面，免得结论句和最后一条挨在一起
                continue
            } else {
                flush(); out += line
            }
        }
        flush()
        return out.joinToString("\n")
    }

    /** 加粗太多（超过 4 处）就全去掉：处处加粗等于没有重点。 */
    private fun lessBold(t: String): String = if (Regex("\\*\\*[^*]+\\*\\*").findAll(t).count() > 4) t.replace("**", "") else t

    /** 末尾一行是「几点提醒：」这样的小标题、后面什么都没有：删掉。 */
    private fun dropDanglingHeading(t: String): String {
        val lines = t.trimEnd().lines().toMutableList()
        while (lines.isNotEmpty() && Regex("^[^\\n]{1,14}[：:]\\s*$").matches(lines.last().trim()) && lines.size > 1) lines.removeAt(lines.size - 1)
        return lines.joinToString("\n")
    }

    /** 同一个「（2026-10-07）」出现 3 次以上：只留第一处（出处行里已经写了）。 */
    private fun collapseDateNotes(t: String): String {
        val counts = DATE_NOTE.findAll(t).groupingBy { it.groupValues[1] }.eachCount()
        val many = counts.filterValues { it >= 3 }.keys
        if (many.isEmpty()) return t
        val seen = HashSet<String>()
        return DATE_NOTE.replace(t) { m -> val d = m.groupValues[1]; if (d in many && !seen.add(d)) "" else m.value }
    }

    /**
     * 写进标题的机构名、卡号要来自主人原话（真机 20261031：「信用卡账单 24 号前还」被模型从资料里补成「招商银行尾号1234」，
     * 而那条资料是别的卡）。括号里和原话毫无交集的说明、原话里没有的「xx银行」「尾号1234」都去掉。
     */
    fun titleFromUser(title: String, userText: String): String {
        if (userText.isBlank()) return title
        var t = title
        t = Regex("[（(]([^（）()]{1,30})[)）]").replace(t) { m -> if (overlap(m.groupValues[1], userText)) m.value else "" }
        // 「还招商银行信用卡」：正则会连「还」一起匹配，只认最后 4 个字（两字行名 + 银行），去掉时也只去这 4 个字
        t = Regex("[\\u4e00-\\u9fa5]{2,6}银行").replace(t) { m ->
            val bank = m.value.takeLast(4)
            if (userText.contains(bank) || userText.contains(m.value)) m.value else m.value.dropLast(4)
        }
        t = Regex("尾号\\s?\\d{4}").replace(t) { m -> if (userText.contains(m.value.filter(Char::isDigit))) m.value else "" }
        t = t.replace(Regex("\\s{2,}"), " ").replace(Regex("^[\\s，,：:]+|[\\s，,：:]+$"), "")
        return t.ifBlank { title }
    }

    /** 两段文字有没有共同的 2 字词（含数字）。 */
    private fun overlap(a: String, b: String): Boolean {
        val grams = (0 until a.length - 1).map { a.substring(it, it + 2) }.filter { g -> g.none { it.isWhitespace() || it in "，。、：:" } }
        return grams.any { b.contains(it) }
    }
}

/** 出处只挂回答里真的引用到的资料：回答里出现了这段资料的日期（2026-10-07 / 10-07 / 10月7日）才算。纯函数。 */
object Citations {
    fun used(answer: String, hitDates: List<String>): Set<String> {
        val inAnswer = HashSet<String>()
        Regex("20\\d\\d-(\\d\\d)-(\\d\\d)").findAll(answer).forEach { inAnswer += "${it.groupValues[1]}-${it.groupValues[2]}" }
        Regex("(?<![\\d-])(\\d{1,2})-(\\d{1,2})(?![\\d-])").findAll(answer).forEach { inAnswer += "%02d-%02d".format(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }
        Regex("(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]").findAll(answer).forEach { inAnswer += "%02d-%02d".format(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }
        return hitDates.filter { it.length >= 10 && it.substring(5, 10) in inAnswer }.toSet()
    }
}

/**
 * 模型把日期说错、改用办成的结果回答时的那句话（以前是「已办好：事项：xxx（2026-11-24 前）。」，读着像系统日志）。纯函数。
 * 结果行的格式见 ToolRegistry 各工具的 done 文字：「事项：…（YYYY-MM-DD 前）」「提醒：… YYYY-MM-DD HH:mm」「档案：…」「记账：…」。
 */
object DoneText {
    fun say(doneTitles: List<String>, now: LocalDateTime = LocalDateTime.now()): String {
        var matter = false
        val parts = doneTitles.map { raw ->
            var t = raw
            if (t.startsWith("事项：")) matter = true
            t = t.replaceFirst(Regex("^(事项|提醒|档案|记账|推迟|放下|办完|日程草稿)："), "")
            t = Regex("[（(](20\\d\\d)-(\\d\\d)-(\\d\\d) 前[)）]").replace(t) { m ->
                "，" + SpokenTime.day(LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()), now.toLocalDate()) + "前"
            }
            SpokenTime.humanize(t, now).trim()
        }.distinct()
        return "记下了：" + parts.joinToString("；") + "。" + if (matter) "截止前 3 天、前 1 天和当天会提醒你。" else ""
    }
}

/** 两个事项标题是不是同一件事：去掉标点、括号说明和「测试 / 缴纳 / 还」这类虚词后，2 字片段重合 ≥ 60%。纯函数。 */
object MatterSimilarity {
    private val NOISE = Regex("[（(][^）)]*[）)]|[\\s，,。：:、；;！!？?\"“”'‘’《》【】\\[\\]]|测试|事项|跟进")

    private fun grams(s: String): Set<String> {
        val t = NOISE.replace(s, "")
        return if (t.length < 2) setOf(t) else (0 until t.length - 1).map { t.substring(it, it + 2) }.toSet()
    }

    fun same(a: String, b: String): Boolean {
        val x = grams(a); val y = grams(b)
        if (x.isEmpty() || y.isEmpty()) return false
        val inter = x.intersect(y).size.toDouble()
        return inter / minOf(x.size, y.size) >= 0.6 && inter / maxOf(x.size, y.size) >= 0.4
    }
}

/** 自动起的会话标题：去掉引号、标点和「标题：」前缀；太长或空就不用。纯函数。 */
object ChatTitle {
    fun clean(raw: String): String? {
        val t = raw.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
            .removePrefix("标题：").removePrefix("标题:")
            .replace(Regex("[\"“”'‘’「」《》【】*#]"), "")
            .trimEnd('。', '.', '，', ',', '！', '!', '？', '?')
            .trim()
        return t.takeIf { it.length in 2..16 }
    }
}

/**
 * 去掉开头的「过程话」（「我先查一下最近两周的记录。」「再补查 10 月 21—25 日。」）：交代的事、旧回答里存着这些，
 * 主人要看的是结果（真机 20261031）。只删开头连续的短句，正文里的不动。纯函数。
 */
object Narration {
    // 一句不带冒号的短句，里面是「我 / 再 / 先 / 接着…查 / 看下 / 翻 / 核对」
    private val STEP = Regex("^[^：:]{0,30}(我|再|先|接着|还要)[^：:]{0,30}(查|看下|看一下|翻一下|核对)[^：:]{0,20}[。.]?$")
    private fun step(l: String) = l.trim().length <= 50 && STEP.matches(l.trim())

    fun strip(t: String): String {
        val lines = t.lines()
        var i = 0
        while (i < lines.size && (lines[i].isBlank() || step(lines[i]))) i++
        if (i == 0 || i >= lines.size) return t
        // 正文里夹着的同类短句也去掉（流式时每轮工具前都说一句）
        return lines.drop(i).filterNot { l -> step(l) }.joinToString("\n").trim()
    }
}
