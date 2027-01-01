package com.hearth.core.ui

/*
 * Markdown 表格解析（对话里助手常用表格汇总对比）。纯函数，便于测试。
 * 只有“表头行 + 分隔行（---）”才算表格；正文里零星的竖线不会被误认。
 */

/** 解析出的表格：表头、每列对齐、数据行（行长度统一补齐到列数）。 */
data class MdTable(val header: List<String>, val aligns: List<Align>, val rows: List<List<String>>) {
    enum class Align { Start, Center, End }

    val columns: Int get() = header.size
}

private val separatorCell = Regex("^\\s*:?-{2,}:?\\s*$")

/** 把一行按竖线切成单元格，忽略首尾竖线；转义的 `\|` 保留为普通字符。 */
internal fun splitRow(line: String): List<String> {
    val t = line.trim().removePrefix("|").removeSuffix("|")
    val cells = mutableListOf<String>()
    val cur = StringBuilder()
    var i = 0
    while (i < t.length) {
        val c = t[i]
        if (c == '\\' && i + 1 < t.length && t[i + 1] == '|') {
            cur.append('|')
            i += 2
            continue
        }
        if (c == '|') {
            cells += cur.toString().trim()
            cur.clear()
        } else {
            cur.append(c)
        }
        i++
    }
    cells += cur.toString().trim()
    return cells
}

/** 这一行是不是表格分隔行（| --- | :---: |）。 */
fun isTableSeparator(line: String): Boolean {
    if (!line.contains('-')) return false
    val cells = splitRow(line)
    return cells.isNotEmpty() && cells.all { separatorCell.matches(it) }
}

/** 这一行像不像表格行（至少含一个竖线）。 */
fun looksLikeTableRow(line: String): Boolean = line.contains('|')

/**
 * 从 [lines] 的 [start] 位置尝试解析表格。
 * 成功返回 (表格, 消耗的行数)；不是表格返回 null。
 */
fun parseTableAt(lines: List<String>, start: Int): Pair<MdTable, Int>? {
    val head = lines.getOrNull(start) ?: return null
    val sep = lines.getOrNull(start + 1) ?: return null
    if (!looksLikeTableRow(head) || !isTableSeparator(sep)) return null
    val header = splitRow(head)
    val sepCells = splitRow(sep)
    // 表头和分隔行列数必须一致，否则按普通文字处理
    if (header.size != sepCells.size || header.size < 2) return null
    val aligns = sepCells.map {
        val t = it.trim()
        when {
            t.startsWith(":") && t.endsWith(":") -> MdTable.Align.Center
            t.endsWith(":") -> MdTable.Align.End
            else -> MdTable.Align.Start
        }
    }
    val rows = mutableListOf<List<String>>()
    var i = start + 2
    while (i < lines.size && lines[i].isNotBlank() && looksLikeTableRow(lines[i])) {
        val cells = splitRow(lines[i])
        rows += (cells + List((header.size - cells.size).coerceAtLeast(0)) { "" }).take(header.size)
        i++
    }
    return MdTable(header, aligns, rows) to (i - start)
}
