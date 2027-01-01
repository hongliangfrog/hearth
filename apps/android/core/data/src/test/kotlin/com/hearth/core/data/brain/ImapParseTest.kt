package com.hearth.core.data.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImapParseTest {
    @Test fun `邮件头折行和 RFC2047 解码`() {
        val head = "From: =?UTF-8?B?5Lit5Zu96ZO26KGM?= <a@b.com>\r\nSubject: =?UTF-8?B?6LSm5Y2V?=\r\n =?UTF-8?B?6YCa55+l?=\r\nDate: Fri, 16 Oct 2026 10:00:00 +0800\r\n"
        assertEquals("中国银行 <a@b.com>", Imap.decodeWords(Imap.header(head, "From")))
        assertEquals("账单通知", Imap.decodeWords(Imap.header(head, "Subject")))
        assertTrue(Imap.parseDate(Imap.header(head, "Date")) != null)
    }

    @Test fun `quoted-printable 软换行和中文`() {
        val bytes = Imap.qpBytes("=E8=B4=A6=E5=8D=95=\r\n=E9=80=9A=E7=9F=A5")
        assertEquals("账单通知", String(bytes, Charsets.UTF_8))
    }

    @Test fun `多段邮件优先取 text plain`() {
        val raw = "--BOUNDARY123\r\nContent-Type: text/html; charset=utf-8\r\n\r\n<p>html版</p>\r\n--BOUNDARY123\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\nContent-Transfer-Encoding: base64\r\n\r\n5pys5pyI5bqU6L+YIDEyMDAg5YWD\r\n--BOUNDARY123--\r\n"
        assertEquals("本月应还 1200 元", Imap.bodyText(raw))
    }
}
