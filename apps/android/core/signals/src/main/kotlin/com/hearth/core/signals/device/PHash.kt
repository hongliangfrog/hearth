package com.hearth.core.signals.device

import android.graphics.Bitmap
import java.io.File

/**
 * E2b-08 感知哈希去重：缩到 32×32 灰度，DCT 取低频 8×8，按中位数得 64 位哈希。
 * 同图不同压缩率的汉明距离 ≤ 6 视为重复，跳过（省钱省流量）。
 * [hash] / [hamming] 是纯数学（单测在 32×32 灰度数组上做）；[of] 才碰 Bitmap。
 */
object PHash {
    const val SIZE = 32
    const val LOW = 8

    /** 行优先 32×32 灰度（0..255）→ 64 位哈希。 */
    fun hash(gray: IntArray): Long {
        require(gray.size == SIZE * SIZE) { "需要 32×32 灰度，实际 ${gray.size}" }
        val m = Array(SIZE) { y -> DoubleArray(SIZE) { x -> gray[y * SIZE + x].toDouble() } }
        val rows = Array(SIZE) { y -> dct(m[y]) }
        val cols = Array(SIZE) { x -> dct(DoubleArray(SIZE) { y -> rows[y][x] }) }
        val low = DoubleArray(LOW * LOW) { i -> cols[i % LOW][i / LOW] }
        val med = low.sortedArray().let { (it[LOW * LOW / 2 - 1] + it[LOW * LOW / 2]) / 2 }
        var h = 0L
        for (i in 0 until LOW * LOW) if (low[i] > med) h = h or (1L shl i)
        return h
    }

    fun hamming(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    /** 一维 DCT-II（N=32，直接按定义算，规模小不追求快）。 */
    private fun dct(v: DoubleArray): DoubleArray {
        val n = v.size
        val out = DoubleArray(n)
        for (k in 0 until n) {
            var sum = 0.0
            for (t in 0 until n) sum += v[t] * Math.cos(Math.PI * k * (2 * t + 1) / (2 * n))
            out[k] = sum
        }
        return out
    }

    /** 缩放（Android 侧）：任意 Bitmap → 32×32 灰度数组。 */
    fun of(bitmap: Bitmap): Long {
        val small = Bitmap.createScaledBitmap(bitmap, SIZE, SIZE, true)
        val px = IntArray(SIZE * SIZE)
        small.getPixels(px, 0, SIZE, 0, 0, SIZE, SIZE)
        if (small !== bitmap) small.recycle()
        return hash(IntArray(SIZE * SIZE) { i ->
            val c = px[i]
            (((c shr 16 and 0xFF) * 77 + (c shr 8 and 0xFF) * 151 + (c and 0xFF) * 28) shr 8)
        })
    }
}

/** 本地记最近 [max] 个哈希（十六进制一行一个，存文件；重启不丢）。 */
class PHashStore(private val file: File, private val max: Int = 5000) {
    private val hashes = ArrayDeque<Long>()

    init {
        runCatching {
            file.readLines().asReversed().forEach { line ->
                line.trim().toLongOrNull(16)?.let { if (hashes.size < max) hashes.addLast(it) }
            }
        }
    }

    /** 已有哈希里距离 ≤ [maxDistance] 的算重复。 */
    fun contains(hash: Long, maxDistance: Int = 6): Boolean =
        hashes.any { PHash.hamming(it, hash) <= maxDistance }

    fun size(): Int = hashes.size

    fun add(hash: Long) {
        hashes.addFirst(hash)
        while (hashes.size > max) hashes.removeLast()
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(hashes.joinToString("\n") { java.lang.Long.toHexString(it) })
        }
    }
}
