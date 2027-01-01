package com.hearth.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R06 B-9 对拍：TextSanitizer 的常量必须与 contracts/cards/sanitize-rules.json 完全一致
 * （顺序也一致——净化行为逐字对齐服务端才靠这个）。另外验几条核心净化行为。
 *
 * 不引第三方 JSON 库（core:ui 没有该依赖，也不许新增），用一个只认字符串数组/整数的极简扫描器读那份 JSON。
 */
class TextSanitizerRulesTest {

    private val json: String by lazy { File(locate("contracts/cards/sanitize-rules.json")).readText() }

    /** 从当前工作目录逐级上溯找相对路径，规避 Gradle 单测工作目录差异；找不到就把起始目录打出来。 */
    private fun locate(rel: String): String {
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.isFile) return f.absolutePath
            dir = dir.parentFile
        }
        error("找不到 $rel，起始目录 ${File(".").absolutePath}")
    }

    /** 读某个 key 的字符串数组值；引号内一律当普通字符，所以 [hearth:private] 里的 ] 不会误判结束。 */
    private fun readStringArray(key: String): List<String> {
        val ki = json.indexOf("\"$key\"")
        assertTrue("缺 key：$key", ki >= 0)
        var i = json.indexOf('[', ki)
        assertTrue("缺数组：$key", i >= 0)
        i++
        val out = mutableListOf<String>()
        while (i < json.length) {
            when (json[i]) {
                ']' -> return out
                '"' -> {
                    i++
                    val sb = StringBuilder()
                    while (i < json.length) {
                        val d = json[i]
                        when {
                            d == '\\' -> { sb.append(json[i + 1]); i += 2 }
                            d == '"' -> { i++; break }
                            else -> { sb.append(d); i++ }
                        }
                    }
                    out.add(sb.toString())
                }
                else -> i++
            }
        }
        return out
    }

    private fun readInt(key: String): Int {
        val colon = json.indexOf(':', json.indexOf("\"$key\""))
        var i = colon + 1
        while (i < json.length && json[i].isWhitespace()) i++
        val sb = StringBuilder()
        while (i < json.length && json[i].isDigit()) { sb.append(json[i]); i++ }
        return sb.toString().toInt()
    }

    @Test
    fun idPrefixesMatchJson() {
        assertEquals(readStringArray("idPrefixes"), TextSanitizer.ID_PREFIXES)
    }

    @Test
    fun idHexMinMatchesJson() {
        assertEquals(readInt("idHexMin"), TextSanitizer.ID_HEX_MIN)
    }

    @Test
    fun dropTokensMatchJson() {
        assertEquals(readStringArray("dropTokens"), TextSanitizer.DROP_TOKENS)
    }

    @Test
    fun dropTagsMatchJson() {
        assertEquals(readStringArray("dropTags"), TextSanitizer.DROP_TAGS)
    }

    @Test
    fun removesInternalIdsButKeepsAmountsAndDates() {
        val out = TextSanitizer.sanitize("已建提醒 [mat_a57e12ab34cd56]，本月已花 ¥275.8（10 月 13 日前）")
        assertFalse("内部编号应被删净", out.contains("mat_"))
        assertFalse(out.contains("a57e12ab"))
        assertTrue("金额不动", out.contains("¥275.8"))
        assertTrue("日期不动", out.contains("10 月 13 日"))
    }

    @Test
    fun rewritesDueTagAndDropsFootnoteAndToken() {
        val out = TextSanitizer.sanitize("缴费【10-12 到期】见[1] [hearth:private]")
        assertTrue("到期标签改写成大白话", out.contains("（10月12日到期）"))
        assertFalse("角标删除", out.contains("[1]"))
        assertFalse("系统标记删除", out.contains("hearth:private"))
    }
}
