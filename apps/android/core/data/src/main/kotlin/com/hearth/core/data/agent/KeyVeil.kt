package com.hearth.core.data.agent

/**
 * 出厂 Key 在 BuildConfig 里不放明文（app/build.gradle.kts 的 veil()）：`<掩码 hex>:<异或后的 hex>`。
 * 拆包后用 strings、正则扫不出 `sk-` 开头的 Key，挡的是顺手扫 APK 找 Key 的脚本；
 * 有心人照样解得出来，所以随包发出去的 Key 要当成公开的看待（用量记在 Key 主人的账上）。
 */
object KeyVeil {
    /** 还原；空串返回 null。没有冒号的当明文（老的构建配置）。格式不对返回 null。 */
    fun open(veiled: String): String? {
        val s = veiled.trim()
        if (s.isEmpty()) return null
        val i = s.indexOf(':')
        if (i < 0) return s
        val mask = hex(s.substring(0, i)) ?: return null
        val data = hex(s.substring(i + 1)) ?: return null
        if (mask.isEmpty() || data.isEmpty()) return null
        val out = ByteArray(data.size) { k -> (data[k].toInt() xor mask[k % mask.size].toInt()).toByte() }
        return String(out, Charsets.UTF_8).takeIf { it.isNotBlank() }
    }

    private fun hex(h: String): ByteArray? {
        if (h.length % 2 != 0) return null
        return runCatching { ByteArray(h.length / 2) { k -> h.substring(k * 2, k * 2 + 2).toInt(16).toByte() } }.getOrNull()
    }
}
