package com.hearth.core.data.brain

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.OutputStream
import java.nio.charset.Charset
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class MailMsg(val uid: String, val from: String, val subject: String, val atMillis: Long?, val text: String)

/**
 * 最小只读 IMAPS 客户端（ODA M4-11）：登录 → 选收件箱 → 搜最近几天 → 取头和正文前几千字节。
 * 只用 BODY.PEEK（不改已读状态），只读，不发信、不删信。授权码由主人在设置里填，加密保存。
 * 密码不写日志，异常信息里也不带。
 */
class Imap(private val host: String, private val user: String, private val pass: String, private val port: Int = 993) : Closeable {
    private var sock: SSLSocket? = null
    private var input: BufferedInputStream? = null
    private var output: OutputStream? = null
    private var n = 0

    private class Resp(val lines: List<String>, val literals: List<ByteArray>, val ok: Boolean)

    fun connect() {
        val s = SSLSocketFactory.getDefault().createSocket(host, port) as SSLSocket
        s.soTimeout = 20_000
        s.startHandshake()
        sock = s
        input = BufferedInputStream(s.inputStream)
        output = s.outputStream
        readLine() // 服务器问候
        val r = cmd("LOGIN ${quote(user)} ${quote(pass)}")
        if (!r.ok) throw IllegalStateException("邮箱登录失败：请检查地址、账号和授权码（多数邮箱需要专用的 IMAP 授权码，不是登录密码）")
    }

    /** 最近 [sinceDays] 天的邮件，最多 [max] 封，新的在前。 */
    fun recent(sinceDays: Int, max: Int = 20): List<MailMsg> {
        val sel = cmd("SELECT INBOX")
        if (!sel.ok) throw IllegalStateException("打不开收件箱")
        val since = LocalDate.now().minusDays(sinceDays.toLong()).format(DateTimeFormatter.ofPattern("dd-MMM-yyyy", Locale.ENGLISH))
        val found = cmd("UID SEARCH SINCE $since")
        val uids = found.lines.firstOrNull { it.startsWith("* SEARCH") }?.removePrefix("* SEARCH")?.trim()?.split(' ')?.filter { it.isNotBlank() }.orEmpty()
        return uids.takeLast(max).reversed().mapNotNull { uid ->
            val r = cmd("UID FETCH $uid (BODY.PEEK[HEADER.FIELDS (FROM SUBJECT DATE)] BODY.PEEK[TEXT]<0.6000>)")
            if (!r.ok || r.literals.isEmpty()) return@mapNotNull null
            val head = String(r.literals[0], Charsets.ISO_8859_1)
            val body = if (r.literals.size > 1) String(r.literals[1], Charsets.ISO_8859_1) else ""
            MailMsg(uid, decodeWords(header(head, "From")), decodeWords(header(head, "Subject")), parseDate(header(head, "Date")), bodyText(body).take(1500))
        }
    }

    override fun close() {
        runCatching { cmd("LOGOUT") }
        runCatching { sock?.close() }
    }

    // ---------------- 协议 ----------------
    private fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun readLine(): String {
        val sb = StringBuilder()
        while (true) {
            val c = input!!.read()
            if (c < 0) break
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun cmd(text: String): Resp {
        val tag = "a${++n}"
        output!!.write("$tag $text\r\n".toByteArray(Charsets.ISO_8859_1))
        output!!.flush()
        val lines = ArrayList<String>()
        val lits = ArrayList<ByteArray>()
        while (true) {
            val line = readLine()
            lines += line
            val m = Regex("\\{(\\d+)}$").find(line)
            if (m != null) {
                val len = m.groupValues[1].toInt().coerceAtMost(200_000)
                val buf = ByteArray(len)
                var off = 0
                while (off < len) {
                    val k = input!!.read(buf, off, len - off)
                    if (k < 0) break
                    off += k
                }
                lits += buf
                continue
            }
            if (line.startsWith("$tag ")) return Resp(lines, lits, line.startsWith("$tag OK"))
            if (line.isEmpty() && input!!.available() == 0 && lines.size > 2000) return Resp(lines, lits, false)
        }
    }

    // ---------------- 邮件解析（纯函数，可单测）----------------
    companion object {
        fun header(block: String, name: String): String {
            val m = Regex("(?im)^$name:[ \\t]*(.*(?:\\r?\\n[ \\t].*)*)").find(block) ?: return ""
            return m.groupValues[1].replace(Regex("\\r?\\n[ \\t]+"), " ").trim()
        }

        fun parseDate(s: String): Long? = runCatching {
            ZonedDateTime.parse(s.replace(Regex("\\s*\\(.*\\)$"), "").trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        }.getOrNull()

        /** RFC 2047：=?UTF-8?B?....?= / =?GBK?Q?....?= */
        fun decodeWords(s: String): String = Regex("=\\?([^?]+)\\?([BbQq])\\?([^?]*)\\?=").replace(s.replace(Regex("\\?=\\s+=\\?"), "?==?")) { m ->
            val cs = runCatching { Charset.forName(m.groupValues[1]) }.getOrDefault(Charsets.UTF_8)
            val data = m.groupValues[3]
            if (m.groupValues[2].equals("B", true)) runCatching { String(java.util.Base64.getMimeDecoder().decode(data), cs) }.getOrDefault(data)
            else String(qpBytes(data.replace('_', ' ')), cs)
        }

        fun qpBytes(s: String): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '=' && i + 2 < s.length + 0 && s.substring(i + 1, minOf(i + 3, s.length)).matches(Regex("[0-9A-Fa-f]{2}"))) {
                    out.write(s.substring(i + 1, i + 3).toInt(16)); i += 3
                } else if (c == '=' && (i + 1 >= s.length || s[i + 1] == '\r' || s[i + 1] == '\n')) {
                    i += if (i + 2 < s.length && s[i + 1] == '\r') 3 else 2 // 软换行
                } else {
                    out.write(c.code and 0xFF); i++
                }
            }
            return out.toByteArray()
        }

        /** 取正文文字：多段邮件挑 text/plain，没有就剥 html；按传输编码和字符集解码。 */
        fun bodyText(raw: String): String {
            val boundary = Regex("(?m)^--([^\\r\\n]{6,})\\r?$").find(raw)?.groupValues?.get(1)
            if (boundary == null) return squash(decodePart("", raw))
            val parts = raw.split("--$boundary").drop(1).filter { it.isNotBlank() && !it.startsWith("--") }
            val plain = parts.firstOrNull { splitPart(it).first.contains("text/plain", true) }
            val html = parts.firstOrNull { splitPart(it).first.contains("text/html", true) }
            val chosen = plain ?: html ?: parts.firstOrNull() ?: return ""
            val (h, b) = splitPart(chosen)
            val t = decodePart(h, b)
            return squash(if (plain == null && html != null) t.replace(Regex("(?s)<style.*?</style>|<script.*?</script>"), " ").replace(Regex("<[^>]+>"), " ") else t)
        }

        private fun splitPart(p: String): Pair<String, String> {
            val i = Regex("\\r?\\n\\r?\\n").find(p.trimStart('\r', '\n'))
            val t = p.trimStart('\r', '\n')
            return if (i == null) "" to t else t.substring(0, i.range.first) to t.substring(i.range.last + 1)
        }

        private fun decodePart(headers: String, body: String): String {
            val cte = Regex("(?i)content-transfer-encoding:\\s*(\\S+)").find(headers)?.groupValues?.get(1)?.lowercase()
            val cs = Regex("(?i)charset=\"?([\\w\\-]+)").find(headers)?.groupValues?.get(1)?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
            return when (cte) {
                "base64" -> runCatching { String(java.util.Base64.getMimeDecoder().decode(body), cs) }.getOrDefault("")
                "quoted-printable" -> String(qpBytes(body), cs)
                else -> String(body.toByteArray(Charsets.ISO_8859_1), cs)
            }
        }

        private fun squash(s: String) = s.replace(Regex("&nbsp;|&#160;"), " ").replace(Regex("[ \\t\\u00a0]+"), " ").replace(Regex("(\\r?\\n\\s*){2,}"), "\n").trim()
    }

    @Suppress("unused")
    private val keepZone: ZoneId = ZoneId.systemDefault()
}
