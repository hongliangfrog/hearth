package com.hearth.core.data.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 出厂 Key 的遮挡（KeyVeil）。veil() 抄的是 app/build.gradle.kts 里的同一段：掩码 = SHA-256("hearth-veil:" + Key)，
 * 输出 `<掩码 hex>:<Key 逐字节异或掩码的 hex>`。那边改了格式，这里要一起改。
 */
class KeyVeilTest {
    private fun veil(s: String): String {
        val b = s.toByteArray(Charsets.UTF_8)
        val m = java.security.MessageDigest.getInstance("SHA-256").digest(("hearth-veil:$s").toByteArray(Charsets.UTF_8))
        val x = ByteArray(b.size) { i -> (b[i].toInt() xor m[i % m.size].toInt()).toByte() }
        fun hex(a: ByteArray) = a.joinToString("") { "%02x".format(it) }
        return hex(m) + ":" + hex(x)
    }

    // 形状和百炼的 Key 一样（长于 32 字节，掩码要循环用），不是真 Key
    private val key = "sk-ws-H.ABCDEFG.abcd.MEUCIQC0123456789_abcdefghijklmnopqrstuvwxyz-ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

    @Test
    fun roundTrip() = assertEquals(key, KeyVeil.open(veil(key)))

    @Test
    fun veiledTextHasNoKeyPrefix() {
        val v = veil(key)
        assertFalse("拆包后不该扫得出 sk-：$v", v.contains("sk-"))
        assertFalse(v.contains("ABCDEFG"))
    }

    @Test
    fun emptyAndBrokenValuesGiveNull() {
        assertNull(KeyVeil.open(""))
        assertNull(KeyVeil.open("   "))
        assertNull(KeyVeil.open("abc:12"))
        assertNull(KeyVeil.open("zz:zz"))
        assertNull(KeyVeil.open(":"))
    }

    @Test
    fun plainValueWithoutColonIsUsedAsIs() = assertEquals("sk-plain", KeyVeil.open("sk-plain"))
}
