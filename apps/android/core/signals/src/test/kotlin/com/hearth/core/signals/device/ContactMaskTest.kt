package com.hearth.core.signals.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 通讯录脱敏（R05 W9.2 / 需求 10.1）：管家只看到姓名 + 号码末 4 位。 */
class ContactMaskTest {

    @Test
    fun `手机号只留末四位`() {
        assertEquals("****1234", ContactMask.mask("13800001234"))
        assertEquals("****1234", ContactMask.mask("138-0000-1234"))
        assertEquals("****1234", ContactMask.mask("138 0000 1234"))
        assertEquals("****1234", ContactMask.mask("+86 138 0000 1234"))
        assertEquals("****5678", ContactMask.mask("010-12345678"))
    }

    @Test
    fun `太短的号码全遮`() {
        assertEquals("****", ContactMask.mask("110"))
        assertEquals("****", ContactMask.mask("1234"))
        assertEquals("****", ContactMask.mask(""))
        assertEquals("****", ContactMask.mask(null))
        assertEquals("****", ContactMask.mask("物业前台"))
    }

    @Test
    fun `遮完不能比原号长`() {
        listOf("13800001234", "010-12345678", "+8613800001234").forEach {
            val m = ContactMask.mask(it)
            assertTrue(m.length <= 8)
            assertFalse(m.contains(ContactMask.digits(it).dropLast(4)))
        }
    }

    @Test
    fun `一行展示`() {
        assertEquals("王老师（****1234）", ContactMask.display("王老师", "13800001234"))
        assertEquals("未命名联系人（****1234）", ContactMask.display(null, "13800001234"))
        assertEquals("物业", ContactMask.display(" 物业 ", ""))
        assertEquals("未命名联系人", ContactMask.display(null, null))
    }

    @Test
    fun `能不能本机还原看位数`() {
        assertTrue(ContactMask.hasNumber("13800001234"))
        assertFalse(ContactMask.hasNumber("1234"))
        assertFalse(ContactMask.hasNumber(null))
    }

    @Test
    fun `取数字`() {
        assertEquals("8613800001234", ContactMask.digits("+86 138-0000-1234"))
        assertEquals("", ContactMask.digits(null))
    }
}
