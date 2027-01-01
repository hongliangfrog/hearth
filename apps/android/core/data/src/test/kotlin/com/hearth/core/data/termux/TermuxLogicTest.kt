package com.hearth.core.data.termux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Termux 与 Phone_Core 状态的纯逻辑（docs/R05_PLAN.md W11.2）。
 * 重点验三件事：Play 版绝不能被判定成「可以装」、状态读不出来时不许猜成「在运行」、
 * 脚本输出的字段名与 W12.2 的 `hearth-phone status` 一字不差。
 */
class TermuxLogicTest {

    @Test
    fun `商店版判为 Play 并提示换 F-Droid`() {
        val r = TermuxDetect.classify(installed = true, installerPackage = "com.android.vending")
        assertEquals(TermuxSource.Play, r.source)
        assertTrue(r.needsFdroid)
    }

    @Test
    fun FDroid版判为Fdroid且不需要提示() {
        val r = TermuxDetect.classify(installed = true, installerPackage = "org.fdroid.fdroid")
        assertEquals(TermuxSource.Fdroid, r.source)
        assertFalse(r.needsFdroid)
        assertTrue(r.certain)
    }

    @Test
    fun 没装时来源一律Unknown且needsFdroid为假() {
        val r = TermuxDetect.classify(installed = false, installerPackage = "com.android.vending")
        assertFalse(r.installed)
        assertEquals(TermuxSource.Unknown, r.source)
        assertFalse(r.needsFdroid)
    }

    @Test
    fun `侧载时 installer 认不出就报 Unknown，不猜`() {
        val r = TermuxDetect.classify(installed = true, installerPackage = null)
        assertEquals(TermuxSource.Unknown, r.source)
        assertFalse(r.certain)
    }

    @Test
    fun 指纹表里有才算Fdroid版且标为存疑() {
        val sig = "AA:BB:CC"
        val matched = TermuxDetect.classify(installed = true, installerPackage = null, signatureSha256 = sig, fdroidSignatures = setOf("aa:bb:cc"))
        assertEquals(TermuxSource.Fdroid, matched.source)
        assertFalse("只有指纹对上，来源是推断的", matched.certain)

        val unmatched = TermuxDetect.classify(installed = true, installerPackage = null, signatureSha256 = sig, fdroidSignatures = emptySet())
        assertEquals(TermuxSource.Unknown, unmatched.source)
    }

    @Test
    fun 状态JSON的五个字段都读得到() {
        val s = HealthProbe.parse("""{"running":true,"pid":4242,"uptimeSec":3720,"port":8701,"version":"0.5.0"}""")
        assertEquals(PhoneCoreStatus(running = true, pid = 4242, uptimeSec = 3720, port = 8701, version = "0.5.0"), s)
        assertTrue(s!!.summary.contains("8701"))
        assertTrue(s.summary.contains("1小时2分"))
    }

    @Test
    fun 没跑起来时端口与版本取默认() {
        val s = HealthProbe.parse("""{"running":false}""")
        assertEquals(PhoneCoreStatus(running = false), s)
        assertEquals("手机上的 Hearth 没有运行", s!!.summary)
    }

    @Test
    fun 读不出JSON就返回null绝不猜成在运行() {
        assertNull(HealthProbe.parse(""))
        assertNull(HealthProbe.parse(null))
        assertNull(HealthProbe.parse("不是 JSON"))
        assertNull(HealthProbe.parse("""{"pid":1}"""))
        assertNull(HealthProbe.parse("""{"running":"在跑"}"""))
    }

    @Test
    fun 多带的字段忽略掉不影响解析() {
        val s = HealthProbe.parse("""{"running":true,"pid":1,"uptimeSec":0,"port":8700,"version":"x","extra":{"a":1}}""")
        assertEquals("x", s?.version)
    }

    @Test
    fun 安装命令里带上下载地址与配对地址() {
        val cmd = InstallCommand.build("https://example.org/hearth-phone-0.5.0.tar.gz", "hearth://pair?host=127.0.0.1&port=8700")
        assertTrue(cmd.contains("https://example.org/hearth-phone-0.5.0.tar.gz"))
        assertTrue(cmd.contains("hearth://pair?host=127.0.0.1&port=8700"))
        assertTrue(cmd.contains("phone-install.sh"))
    }

    @Test
    fun 配对地址拆出三个字段() {
        val p = PairLink.parse("hearth://pair?host=127.0.0.1&port=8701&token=abc123")
        assertEquals(PairSpec("127.0.0.1", 8701, "abc123"), p)
        assertEquals("http://127.0.0.1:8701", p!!.baseUrl)
    }

    @Test
    fun 配对地址缺端口用默认值8700() {
        val p = PairLink.parse("hearth://pair?token=abc123")
        assertEquals(PairSpec("127.0.0.1", 8700, "abc123"), p)
    }

    @Test
    fun 配对地址不合法就拒收不拿默认值兜上去() {
        assertNull(PairLink.parse(null))
        assertNull(PairLink.parse(""))
        // 方案不对
        assertNull(PairLink.parse("https://pair?token=abc123"))
        // 没令牌
        assertNull(PairLink.parse("hearth://pair?port=8700"))
        // 令牌为空串
        assertNull(PairLink.parse("hearth://pair?token="))
        // 低位端口（非 root 的 Termux 绑不了）
        assertNull(PairLink.parse("hearth://pair?port=80&token=abc"))
        assertNull(PairLink.parse("hearth://pair"))
    }

    @Test
    fun 配对地址里转义过的令牌能还原() {
        val p = PairLink.parse("hearth://pair?token=a%2Fb%2Bc")
        assertEquals("a/b+c", p?.token)
    }

    @Test
    fun 配对地址也收hearthd打的那种url形() {
        // `hearthd token issue-device --url` 打的是 url=，手机脚本打的是 host/port
        val p = PairLink.parse("hearth://pair?url=http%3A%2F%2F127.0.0.1%3A8700&token=abc123")
        assertEquals(PairSpec("127.0.0.1", 8700, "abc123"), p)
        // host/port 写定了就说了算，不被 url 盖掉
        val q = PairLink.parse("hearth://pair?host=10.0.0.9&port=9000&url=http%3A%2F%2F127.0.0.1%3A8700&token=abc123")
        assertEquals(PairSpec("10.0.0.9", 9000, "abc123"), q)
    }

    @Test
    fun url拆不动就整条拒收不回落本机() {
        // https：PairSpec 只能拼 http://，存下来就是一个连不上的地址，不如说「认不出来」
        assertNull(PairLink.parse("hearth://pair?url=https%3A%2F%2Fhome.example.ts.net&token=abc123"))
        // 没写端口的 http 也拒：补个 80 会被端口范围检查拒掉，中间环节不如一步说清
        assertNull(PairLink.parse("hearth://pair?url=http%3A%2F%2F192.168.1.9&token=abc123"))
        assertNull(PairLink.parse("hearth://pair?url=不是地址&token=abc123"))
    }
}
