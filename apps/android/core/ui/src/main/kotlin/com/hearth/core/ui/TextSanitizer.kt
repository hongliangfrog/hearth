package com.hearth.core.ui

/*
 * 输出净化（R06 B-9，对齐 packages/core/src/sanitize.ts + contracts/cards/sanitize-rules.json）。
 *
 * 规则常量直接从这里照抄 JSON，不做构建期拷贝；单测把「常量与那份 JSON 完全一致」钉死（对拍）。
 * 聊天气泡文字、卡片里的每段给人看的文字，渲染前都过一遍 sanitize()——服务端已净化过一遍，
 * 这里是 App 侧的最后兜底（旧服务端 / 落库历史数据仍可能带内部编号）。
 *
 * 只删「给主人看的文字」里的内部编号 / 角标 / 系统标记 / 资料标签，绝不动金额、日期、电话、URL。
 */
object TextSanitizer {

    /** 与 sanitize-rules.json 的 idPrefixes 逐项同序（顺序也一致，净化行为才能与服务端逐字对齐）。 */
    val ID_PREFIXES: List<String> = listOf(
        "mat", "rem", "mem", "ins", "pa", "jnl", "tok", "cnv", "msg", "pln", "rtn", "tsk",
        "ndg", "dmo", "trt", "rev", "mdb", "mdi", "obs", "snt", "swk", "srn", "cmd", "sig",
        "mev", "txn", "fb", "afb", "trc", "mbr", "hh", "pbr", "pbd", "crd", "adv", "rcf",
        "sop", "obx", "dua", "rms", "mu", "aud", "node",
    )

    const val ID_HEX_MIN: Int = 8

    val DROP_TOKENS: List<String> = listOf("[hearth:private]", "hearth:private", "[重点]", "[守望]", "【主人要求】")

    val DROP_TAGS: List<String> = listOf("资料", "earlier-conversation")

    // 与 sanitize.ts 里同名的四个正则一一对应；Java 正则不支持 'g' 标志，replace 本就是全局。
    private val ID = Regex(
        "(?:(?:确认)?编号|ID|id)?[:：]?\\s*[\\[（(]?\\b(?:${ID_PREFIXES.joinToString("|")})_[0-9a-f]{$ID_HEX_MIN,}\\b[\\]）)]?",
    )
    private val FOOTNOTE = Regex("\\[\\^?\\d{1,2}\\]|【\\d+†[^】]*】")
    private val DUE_TAG = Regex("【(\\d{2})-(\\d{2}) 到期】")
    private val EMPTY_BRACKETS = Regex("[（(]\\s*[)）]|\\[\\s*]|【\\s*】")
    private val MULTI_SPACE = Regex("[ \\t]{2,}")

    /** 逐字复刻 sanitizeText 的六步：删标签 → 删 token → 删内部 ID → 删角标 → 到期标签改写 → 收空括号/并空白。不 trim 首尾。 */
    fun sanitize(input: String): String {
        var out = input
        for (tag in DROP_TAGS) {
            out = Regex("<${Regex.escape(tag)}(?:\\s[^>]*)?>|</${Regex.escape(tag)}>").replace(out, "")
        }
        for (token in DROP_TOKENS) {
            out = out.replace(token, "")
        }
        out = ID.replace(out, "")
        out = FOOTNOTE.replace(out, "")
        out = DUE_TAG.replace(out) { m ->
            "（${m.groupValues[1].toInt()}月${m.groupValues[2].toInt()}日到期）"
        }
        var prev: String
        do {
            prev = out
            out = EMPTY_BRACKETS.replace(out, "")
        } while (out != prev)
        out = MULTI_SPACE.replace(out, " ")
        return out
    }
}
