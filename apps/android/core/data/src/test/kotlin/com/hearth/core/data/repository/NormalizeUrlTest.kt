package com.hearth.core.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NormalizeUrlTest {
    @Test
    fun `补全协议并去掉末尾斜杠`() {
        assertEquals("https://hearth.xxx.ts.net", AuthRepository.normalizeUrl("hearth.xxx.ts.net/"))
        assertEquals("http://10.0.2.2:8700", AuthRepository.normalizeUrl(" http://10.0.2.2:8700 "))
        assertEquals("https://example.com/hearth", AuthRepository.normalizeUrl("https://example.com/hearth/"))
    }

    @Test
    fun `非法地址返回 null`() {
        assertNull(AuthRepository.normalizeUrl(""))
        assertNull(AuthRepository.normalizeUrl("http://"))
    }
}
