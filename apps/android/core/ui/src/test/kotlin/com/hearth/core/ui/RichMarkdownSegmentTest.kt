package com.hearth.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RichMarkdownSegmentTest {

    @Test
    fun plainTextIsOneMarkdownSegment() {
        val segs = segmentRich("就一句话")
        assertEquals(1, segs.size)
        assertTrue(segs[0] is RichSeg.Markdown)
    }

    @Test
    fun singleLineDisplayMathIsExtracted() {
        val segs = segmentRich("\$\$x^2\$\$")
        assertEquals(1, segs.size)
        assertEquals(RichSeg.Math("x^2"), segs[0])
    }

    @Test
    fun multiLineMathSplitsSurroundingText() {
        val text = "前面\n\$\$\n\\frac{1}{2}\n\$\$\n后面"
        val segs = segmentRich(text)
        assertEquals(3, segs.size)
        assertTrue(segs[0] is RichSeg.Markdown)
        assertEquals(RichSeg.Math("\\frac{1}{2}"), segs[1])
        assertTrue((segs[2] as RichSeg.Markdown).text.contains("后面"))
    }

    @Test
    fun mermaidFenceBecomesDiagramSegment() {
        val text = "看这张图：\n```mermaid\ngraph TD; A-->B;\n```"
        val segs = segmentRich(text)
        assertTrue(segs.any { it is RichSeg.Mermaid && it.code.contains("graph TD") })
        // 图前面的正文不应被吞进代码
        assertTrue(segs.filterIsInstance<RichSeg.Markdown>().any { it.text.contains("看这张图") })
    }

    @Test
    fun ordinaryCodeFenceStaysMarkdownAndKeepsDollar() {
        // 代码里的 $ 不能被当公式；整段围栏留在 Markdown 交给高亮
        val text = "```bash\necho \$HOME\n```"
        val segs = segmentRich(text)
        assertEquals(1, segs.size)
        val md = (segs[0] as RichSeg.Markdown).text
        assertTrue(md.contains("```bash"))
        assertTrue(md.contains("\$HOME"))
    }

    @Test
    fun currencyInProseIsNotTreatedAsMath() {
        val segs = segmentRich("这月花了 \$5 和 \$10 元")
        val md = (segs[0] as RichSeg.Markdown).text
        assertTrue("货币应保持原样：$md", md.contains("\$5") && md.contains("\$10"))
    }

    @Test
    fun inlineLatexParenIsPrettified() {
        val md = (segmentRich("能量公式 \\(E=mc^2\\) 很有名").first() as RichSeg.Markdown).text
        assertTrue(md.contains("²"))
        assertTrue(!md.contains("\\("))
    }
}
