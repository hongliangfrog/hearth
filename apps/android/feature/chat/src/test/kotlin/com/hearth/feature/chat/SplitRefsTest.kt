package com.hearth.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SplitRefsTest {
    @Test fun `出处从正文拆出并精简日期`() {
        val (body, refs) = splitRefs("国庆陪丈母娘赶集。\n\n—— 参考：日记 2026-10-07；笔记 2026-10-17")
        assertEquals("国庆陪丈母娘赶集。", body)
        assertEquals("日记 10-07、笔记 10-17", refs)
    }

    @Test fun `没有出处原样返回`() {
        val (body, refs) = splitRefs("好的，已记下。")
        assertEquals("好的，已记下。", body)
        assertNull(refs)
    }
}
