package com.hearth.core.ui

/*
 * 富文本分段（纯函数、可测）：把一段助手回复切成"普通 Markdown / 块级公式 / mermaid 图"三类，
 * 交给不同渲染器。围栏代码不进图表通道——除了 ```mermaid，其它 ``` 代码块原样留在 Markdown 段，
 * 由 mikepenz 做语法高亮。切分全程"代码感知"：$$、$ 落在代码块里时绝不当公式处理。
 */

sealed interface RichSeg {
    data class Markdown(val text: String) : RichSeg
    data class Math(val latex: String) : RichSeg      // 块级公式：$$…$$ 或 \[…\]
    data class Mermaid(val code: String) : RichSeg     // ```mermaid 图
}

/** 会被识别为"图"的围栏语言前缀。 */
private fun isDiagramFence(lang: String): Boolean =
    lang.startsWith("mermaid") || lang.startsWith("flowchart") || lang.startsWith("sequence") ||
        lang.startsWith("gantt") || lang.startsWith("graph") || lang.startsWith("journey") ||
        lang.startsWith("stateDiagram") || lang.startsWith("pie")

fun segmentRich(text: String): List<RichSeg> {
    if (text.isBlank()) return listOf(RichSeg.Markdown(text))
    val segs = ArrayList<RichSeg>()
    val md = StringBuilder()
    fun flushMd() {
        if (md.isNotEmpty()) {
            val s = md.toString().trimEnd('\n')
            if (s.isNotBlank()) segs += RichSeg.Markdown(prettifyInlineMath(s))
            md.setLength(0)
        }
    }

    val lines = text.split("\n")
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val t = line.trimStart()

        // —— 代码围栏 ——
        if (t.startsWith("```")) {
            val lang = t.removePrefix("```").trim().lowercase()
            val body = StringBuilder()
            var j = i + 1
            var closed = false
            while (j < lines.size) {
                if (lines[j].trimStart().startsWith("```")) { closed = true; break }
                body.appendLine(lines[j])
                j++
            }
            if (isDiagramFence(lang)) {
                flushMd()
                segs += RichSeg.Mermaid(body.toString().trimEnd('\n'))
                i = if (closed) j + 1 else j
                continue
            }
            // 非图表：整段（含 ``` 定界）原样并入 Markdown，交给 mikepenz 高亮
            md.append(line).append('\n')
            md.append(body)
            if (closed) md.append(lines[j]).append('\n')
            i = j + 1
            continue
        }

        // —— 块级公式 $$…$$ ——
        if (t.startsWith("$$")) {
            val rest = t.substring(2)
            val oneLine = rest.endsWith("$$") && rest.length >= 2 && rest.removeSuffix("$$").isNotBlank()
            if (oneLine) {
                flushMd()
                segs += RichSeg.Math(rest.removeSuffix("$$").trim())
                i++
                continue
            }
            if (rest.isBlank()) {
                flushMd()
                val b = StringBuilder()
                var j = i + 1
                var closed = false
                while (j < lines.size) {
                    val lt = lines[j].trim()
                    if (lt == "$$" || lt.endsWith("$$")) { closed = true; break }
                    b.appendLine(lines[j])
                    j++
                }
                val expr = b.toString().trim().ifEmpty { rest }
                segs += RichSeg.Math(expr)
                i = if (closed) j + 1 else j
                continue
            }
            // 其余（同行有正文 + $$）落回 Markdown
        }

        // —— 块级公式 \[…\] ——
        if (t.startsWith("\\[")) {
            val rest = t.substring(2)
            if (rest.endsWith("\\]")) {
                flushMd()
                segs += RichSeg.Math(rest.removeSuffix("\\]").trim())
                i++
                continue
            }
            flushMd()
            val b = StringBuilder()
            var j = i + 1
            var closed = false
            while (j < lines.size) {
                if (lines[j].trim().endsWith("\\]")) { b.append(lines[j].trim().removeSuffix("\\]")); closed = true; break }
                b.appendLine(lines[j])
                j++
            }
            segs += RichSeg.Math(b.toString().trim())
            i = if (closed) j + 1 else j
            continue
        }

        md.append(line).append('\n')
        i++
    }
    flushMd()
    return if (segs.isEmpty()) listOf(RichSeg.Markdown(prettifyInlineMath(text))) else segs
}

/**
 * 行内公式可读化：把 `\(\)` 和"像公式的" `$…$` 用 renderLatex 转成 Unicode。
 * 保守——`$` 在本产品里也可能是货币；只有含 \\ ^ _ { } = 或单字母标识符才当公式，
 * 货币串（"$5 和 $10"）不转。反引号里的行内代码原样跳过。
 */
fun prettifyInlineMath(text: String): String {
    val lines = text.split("\n")
    val out = StringBuilder()
    var inFence = false
    for ((k, line) in lines.withIndex()) {
        if (k > 0) out.append('\n')
        if (line.trimStart().startsWith("```")) { inFence = !inFence; out.append(line); continue }
        if (inFence) { out.append(line); continue }
        out.append(prettifyLine(line))
    }
    return out.toString()
}

private fun prettifyLine(line: String): String {
    val sb = StringBuilder()
    var i = 0
    while (i < line.length) {
        val c = line[i]
        // 行内代码：整段原样搬运
        if (c == '`') {
            val end = line.indexOf('`', i + 1)
            if (end > i) {
                sb.append(line.substring(i, end + 1)); i = end + 1; continue
            }
            sb.append(c); i++; continue
        }
        // \( … \)：无歧义，总是当公式
        if (line.startsWith("\\(", i)) {
            val close = line.indexOf("\\)", i + 2)
            if (close > 0) {
                sb.append(renderLatex(line.substring(i + 2, close))); i = close + 2; continue
            }
        }
        // $ … $：保守识别，避开货币
        if (c == '$') {
            if (i > 0 && line[i - 1] == '\\') { sb.append(c); i++; continue } // 转义 \$
            val close = line.indexOf('$', i + 1)
            if (close > i + 1) {
                val inner = line.substring(i + 1, close)
                if (!inner.contains('$') && dollarLooksLikeMath(inner)) {
                    sb.append(renderLatex(inner)); i = close + 1; continue
                }
            }
            sb.append(c); i++; continue
        }
        sb.append(c); i++
    }
    return sb.toString()
}

/** 这段 \$…\$ 里的内容像不像公式（而非金额/正文）。 */
internal fun dollarLooksLikeMath(s: String): Boolean {
    if (s.isBlank() || s.length > 120) return false
    if (s.any { it == '\\' || it == '^' || it == '_' || it == '{' || it == '}' }) return true
    if (Regex("[=<>≤≥≠≈∞]").containsMatchIn(s)) return true
    if (Regex("^[A-Za-z]$").matches(s.trim())) return true
    return false
}
