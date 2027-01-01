package com.hearth.core.ui

/*
 * LaTeX → Unicode 可读化（纯函数，离线、零依赖、可测）。
 * 目标不是像素级排版（那交给 KaTeX WebView），而是把行内公式和 WebView 加载失败时的
 * 兜底文本变成"看得懂"的形式：希腊字母、常用运算符、分数、根号、上下标。
 * 认不出的写法按原文保留，绝不吞字符、绝不抛异常。
 */

/** 单字符命令 → 符号。键含反斜杠，按最长优先替换。 */
private val SYMBOLS: List<Pair<String, String>> = listOf(
    // 希腊字母（小写）
    "\\alpha" to "α", "\\beta" to "β", "\\gamma" to "γ", "\\delta" to "δ",
    "\\epsilon" to "ε", "\\varepsilon" to "ε", "\\zeta" to "ζ", "\\eta" to "η",
    "\\theta" to "θ", "\\vartheta" to "ϑ", "\\iota" to "ι", "\\kappa" to "κ",
    "\\lambda" to "λ", "\\mu" to "μ", "\\nu" to "ν", "\\xi" to "ξ",
    "\\pi" to "π", "\\rho" to "ρ", "\\sigma" to "σ", "\\tau" to "τ",
    "\\upsilon" to "υ", "\\phi" to "φ", "\\varphi" to "ϕ", "\\chi" to "χ",
    "\\psi" to "ψ", "\\omega" to "ω",
    // 希腊字母（大写）
    "\\Gamma" to "Γ", "\\Delta" to "Δ", "\\Theta" to "Θ", "\\Lambda" to "Λ",
    "\\Xi" to "Ξ", "\\Pi" to "Π", "\\Sigma" to "Σ", "\\Upsilon" to "Υ",
    "\\Phi" to "Φ", "\\Psi" to "Ψ", "\\Omega" to "Ω",
    // 关系 / 运算符
    "\\times" to "×", "\\div" to "÷", "\\pm" to "±", "\\mp" to "∓",
    "\\cdot" to "·", "\\ast" to "∗", "\\star" to "⋆",
    "\\leq" to "≤", "\\le" to "≤", "\\geq" to "≥", "\\ge" to "≥",
    "\\neq" to "≠", "\\ne" to "≠", "\\approx" to "≈", "\\equiv" to "≡",
    "\\sim" to "∼", "\\simeq" to "≃", "\\cong" to "≅", "\\propto" to "∝",
    "\\ll" to "≪", "\\gg" to "≫", "\\lll" to "⋘", "\\ggg" to "⋙",
    "\\infty" to "∞", "\\partial" to "∂", "\\nabla" to "∇", "\\forall" to "∀",
    "\\exists" to "∃", "\\emptyset" to "∅", "\\varnothing" to "∅",
    "\\angle" to "∠", "\\perp" to "⊥", "\\parallel" to "∥", "\\mid" to "∣",
    // 集合 / 逻辑
    "\\in" to "∈", "\\notin" to "∉", "\\ni" to "∋",
    "\\subset" to "⊂", "\\subseteq" to "⊆", "\\supset" to "⊃", "\\supseteq" to "⊇",
    "\\cup" to "∪", "\\cap" to "∩", "\\setminus" to "∖",
    "\\land" to "∧", "\\wedge" to "∧", "\\lor" to "∨", "\\vee" to "∨",
    "\\neg" to "¬", "\\lnot" to "¬",
    // 箭头
    "\\to" to "→", "\\rightarrow" to "→", "\\Rightarrow" to "⇒",
    "\\leftarrow" to "←", "\\Leftarrow" to "⇐",
    "\\leftrightarrow" to "↔", "\\Leftrightarrow" to "⇔",
    "\\mapsto" to "↦", "\\uparrow" to "↑", "\\downarrow" to "↓",
    "\\implies" to "⟹", "\\iff" to "⟺",
    // 求和 / 积分 / 函数
    "\\sum" to "∑", "\\prod" to "∏", "\\int" to "∫", "\\iint" to "∬",
    "\\oint" to "∮", "\\lim" to "lim", "\\log" to "log", "\\ln" to "ln",
    "\\exp" to "exp", "\\sin" to "sin", "\\cos" to "cos", "\\tan" to "tan",
    "\\max" to "max", "\\min" to "min", "\\det" to "det", "\\gcd" to "gcd",
    // 点 / 省略号 / 其它
    "\\ldots" to "…", "\\cdots" to "⋯", "\\vdots" to "⋮", "\\ddots" to "⋱",
    "\\dots" to "…", "\\degree" to "°", "\\degreec" to "℃",
    "\\circ" to "∘", "\\bullet" to "•", "\\oplus" to "⊕", "\\otimes" to "⊗",
    "\\hbar" to "ℏ", "\\ell" to "ℓ", "\\Re" to "ℜ", "\\Im" to "ℑ",
    "\\aleph" to "ℵ", "\\wp" to "℘", "\\therefore" to "∴", "\\because" to "∵",
)

private val SUPER = mapOf(
    '0' to "⁰", '1' to "¹", '2' to "²", '3' to "³", '4' to "⁴",
    '5' to "⁵", '6' to "⁶", '7' to "⁷", '8' to "⁸", '9' to "⁹",
    '+' to "⁺", '-' to "⁻", '=' to "⁼", '(' to "⁽", ')' to "⁾",
    'n' to "ⁿ", 'i' to "ⁱ", 'x' to "ˣ", 'k' to "ᵏ", 'm' to "ᵐ",
    'a' to "ᵃ", 'b' to "ᵇ", 'c' to "ᶜ", 'd' to "ᵈ", 'e' to "ᵉ",
    'f' to "ᶠ", 'g' to "ᵍ", 'p' to "ᵖ", 'r' to "ʳ", 's' to "ˢ",
    't' to "ᵗ", 'u' to "ᵘ", 'v' to "ᵛ", 'z' to "ᶻ",
)

private val SUB = mapOf(
    '0' to "₀", '1' to "₁", '2' to "₂", '3' to "₃", '4' to "₄",
    '5' to "₅", '6' to "₆", '7' to "₇", '8' to "₈", '9' to "₉",
    '+' to "₊", '-' to "₋", '=' to "₌", '(' to "₍", ')' to "₎",
    'a' to "ₐ", 'e' to "ₑ", 'h' to "ₕ", 'i' to "ᵢ", 'j' to "ⱼ",
    'k' to "ₖ", 'l' to "ₗ", 'm' to "ₘ", 'n' to "ₙ", 'o' to "ₒ",
    'p' to "ₚ", 'r' to "ᵣ", 's' to "ₛ", 't' to "ₜ", 'u' to "ᵤ",
    'v' to "ᵥ", 'x' to "ₓ",
)

/** 把一段 LaTeX 渲染成可读的 Unicode 文本。 */
fun renderLatex(input: String): String {
    var s = input
    s = unwrapText(s)
    s = replaceStructural(s) // \frac \dfrac \tfrac \binom \sqrt
    s = replaceSymbols(s)
    s = replaceScripts(s)
    s = cleanup(s)
    return s.trim()
}

/** \text{…} / \mathrm{…} / \operatorname{…} / \mathbf{…} 等：脱掉外壳，保留内容。 */
private fun unwrapText(s: String): String {
    var out = s
    val wrappers = listOf("\\text", "\\textrm", "\\textnormal", "\\mathrm", "\\mathbf", "\\mathit", "\\mathsf", "\\operatorname", "\\mathbb")
    for (w in wrappers) {
        var idx = out.indexOf(w)
        while (idx >= 0) {
            val open = idx + w.length
            if (open < out.length && out[open] == '{') {
                val (content, next) = extractBraced(out, open)
                out = out.substring(0, idx) + content + out.substring(next)
                idx = out.indexOf(w, idx)
            } else {
                idx = out.indexOf(w, idx + w.length)
            }
        }
    }
    return out
}

/** \frac{a}{b}、\sqrt[n]{x}、\binom{n}{k} 这类带参数组的结构，逐层展开。 */
private fun replaceStructural(s: String): String {
    var out = s
    var guard = 0
    // \frac（含 \dfrac/\tfrac/\cfrac）—— 内层可能嵌套，循环到不再出现
    while (guard++ < 500) {
        val cmds = listOf("\\frac", "\\dfrac", "\\tfrac", "\\cfrac")
        var best = -1
        var bestCmd = ""
        for (cmd in cmds) {
            val at = out.indexOf(cmd)
            if (at >= 0 && (best < 0 || at < best)) {
                best = at
                bestCmd = cmd
            }
        }
        if (best < 0) break
        val p = best + bestCmd.length
        val (num, p2) = skipWsAndBrace(out, p)
        val (den, p3) = skipWsAndBrace(out, p2)
        out = out.substring(0, best) + "(${num})/(${den})" + out.substring(p3)
    }
    // \binom{n}{k}
    var bi = out.indexOf("\\binom")
    while (bi >= 0) {
        var p = bi + "\\binom".length
        val (n1, p2) = skipWsAndBrace(out, p)
        val (n2, p3) = skipWsAndBrace(out, p2)
        out = out.substring(0, bi) + "C($n1,$n2)" + out.substring(p3)
        bi = out.indexOf("\\binom")
    }
    // \sqrt[n]{x} 与 \sqrt{x}
    var sq = out.indexOf("\\sqrt")
    guard = 0
    while (sq >= 0 && guard++ < 500) {
        var p = sq + "\\sqrt".length
        var rootMark = ""
        if (p < out.length && out[p] == '[') {
            val close = out.indexOf(']', p)
            if (close > p) {
                rootMark = out.substring(p + 1, close)
                p = close + 1
            }
        }
        val (body, p2) = skipWsAndBrace(out, p)
        val rendered = if (rootMark.isNotEmpty()) "$rootMark√($body)" else "√($body)"
        out = out.substring(0, sq) + rendered + out.substring(p2)
        sq = out.indexOf("\\sqrt")
    }
    return out
}

/** 从 [start] 处读取 `{...}`，返回内容和紧随右括号后的下标；非 `{` 则取单个非空字符。 */
private fun skipWsAndBrace(s: String, start: Int): Pair<String, Int> {
    var i = start
    while (i < s.length && s[i] == ' ') i++
    if (i < s.length && s[i] == '{') return extractBraced(s, i)
    if (i < s.length) {
        val c = s[i].toString()
        return c to i + 1
    }
    return "" to i
}

/** 读取从 [open]（指向 `{`）开始的平衡花括号组。 */
private fun extractBraced(s: String, open: Int): Pair<String, Int> {
    var depth = 0
    var i = open
    while (i < s.length) {
        when (s[i]) {
            '{' -> depth++
            '}' -> {
                depth--
                if (depth == 0) return s.substring(open + 1, i) to i + 1
            }
        }
        i++
    }
    return s.substring(open + 1) to s.length // 未闭合：吃到结尾
}

private fun replaceSymbols(s: String): String {
    // 先长后短，避免 \le 抢在 \leq 前面
    val ordered = SYMBOLS.sortedBy { -it.first.length }
    var out = s
    for ((cmd, sym) in ordered) {
        out = out.replace(cmd, sym)
    }
    return out
}

/** x^{...} / x_... / x^2：数字与字母尽量映射到 Unicode 上下标，映射不了退成 ^(…)。 */
private fun replaceScripts(s: String): String {
    val sb = StringBuilder()
    var i = 0
    while (i < s.length) {
        val c = s[i]
        if (c == '^' || c == '_') {
            val map = if (c == '^') SUPER else SUB
            var j = i + 1
            while (j < s.length && s[j] == ' ') j++
            val (group, next) =
                if (j < s.length && s[j] == '{') extractBraced(s, j)
                else if (j < s.length) s[j].toString() to j + 1
                else "" to j
            val rendered = toScript(group, map)
            sb.append(if (rendered != null) rendered else if (group.length == 1) "$c$group" else "$c($group)")
            i = next
        } else {
            sb.append(c)
            i++
        }
    }
    return sb.toString()
}

private fun toScript(group: String, map: Map<Char, String>): String? {
    if (group.isEmpty()) return null
    val sb = StringBuilder()
    for (ch in group) {
        val m = map[ch] ?: return null // 有一个字符映射不了就整体退让
        sb.append(m)
    }
    return sb.toString()
}

/** 去掉 \left \right、排版间距命令、多余花括号与转义符号。 */
private fun cleanup(s: String): String {
    var out = s
    out = out.replace("\\left", "").replace("\\right", "")
    out = out.replace(Regex("\\\\(?:,|;|:|!|quad|qquad|\\s)"), " ")
    out = out.replace("\\%", "%").replace("\\$", "$").replace("\\&", "&").replace("\\#", "#").replace("\\_", "_")
    out = out.replace("\\{", "{").replace("\\}", "}")
    // 剩余的成对花括号（非结构）直接脱壳
    var guard = 0
    while (out.contains("{") && out.contains("}") && guard++ < 500) {
        val replaced = Regex("\\{([^{}]*)\\}").replace(out) { it.groupValues[1] }
        if (replaced == out) break
        out = replaced
    }
    out = out.replace(Regex("\\s+"), " ")
    return out
}
