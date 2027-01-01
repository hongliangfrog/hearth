package com.hearth.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MathFormatTest {

    @Test
    fun superscriptAndOperators() {
        val s = renderLatex("E=mc^2")
        assertTrue("应含平方上标：$s", s.contains("²"))
        assertTrue(s.contains("E=mc"))
    }

    @Test
    fun greekAndRelations() {
        val s = renderLatex("\\alpha + \\beta \\leq \\gamma")
        assertTrue(s.contains("α"))
        assertTrue(s.contains("β"))
        assertTrue(s.contains("≤"))
    }

    @Test
    fun fractionBecomesSlash() {
        assertEquals("(1)/(2)", renderLatex("\\frac{1}{2}"))
    }

    @Test
    fun sqrtBecomesRadical() {
        assertTrue(renderLatex("\\sqrt{x+1}").contains("√(x+1)"))
    }

    @Test
    fun summationWithBounds() {
        val s = renderLatex("\\sum_{i=1}^{n} x_i")
        assertTrue("应含求和号：$s", s.contains("∑"))
        assertTrue("应含上标 n：$s", s.contains("ⁿ"))
    }

    @Test
    fun unknownSyntaxIsPreservedNotDropped() {
        // 认不出的命令不能吞字符
        val s = renderLatex("\\somewhinny x")
        assertTrue(s.contains("x"))
    }

    @Test
    fun currencyIsNotMath() {
        assertFalse(dollarLooksLikeMath("5 和 "))
        assertFalse(dollarLooksLikeMath("1280"))
        assertFalse(dollarLooksLikeMath(""))
    }

    @Test
    fun realFormulasAreMath() {
        assertTrue(dollarLooksLikeMath("a^2+b^2"))
        assertTrue(dollarLooksLikeMath("\\pi r^2"))
        assertTrue(dollarLooksLikeMath("x"))
        assertTrue(dollarLooksLikeMath("y=2x+1"))
    }
}
