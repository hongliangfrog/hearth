package com.hearth.core.signals.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.roundToInt

/** E2b-08 感知哈希：纯数学 + 存储裁剪单测。 */
class PHashTest {
    /** 类照片的合成图：多个低频正弦叠加（真实照片缩到 32×32 后就是平滑低频为主）。 */
    private fun photo(seed: Int): IntArray = IntArray(32 * 32) { i ->
        val x = i % 32
        val y = i / 32
        val v = 128 + 60 * Math.sin(2 * Math.PI * (2 * x + seed) / 32) +
            50 * Math.cos(2 * Math.PI * 3 * y / 32) +
            35 * Math.sin(2 * Math.PI * (x + y) / 32) +
            20 * Math.cos(2 * Math.PI * (5 * x + 2 * y) / 32)
        v.roundToInt().coerceIn(0, 255)
    }

    private fun quadrants(): IntArray =
        IntArray(32 * 32) { i -> if (((i / 32) < 16) != ((i % 32) < 16)) 220 else 40 }

    private fun checkerFine(): IntArray =
        IntArray(32 * 32) { i -> if (((i / 32) + (i % 32)) % 2 == 0) 250 else 5 }

    @Test
    fun sameImageSameHash() {
        assertEquals(PHash.hash(photo(3)), PHash.hash(photo(3)))
        assertEquals(0, PHash.hamming(PHash.hash(photo(3)), PHash.hash(photo(3))))
    }

    @Test
    fun compressionNoiseStaysClose() {
        // 模拟"同图不同压缩率"：每像素 ±4 的确定性扰动
        val base = photo(3)
        // 逐像素伪随机 ±4：模拟同图不同压缩率（真图缩到 32×32 后差异就是电平噪声级）
        val noisy = IntArray(base.size) { i ->
            val rnd = (((i * 2654435761L) ushr 13) % 9).toInt() - 4
            (base[i] + rnd).coerceIn(0, 255)
        }
        val d = PHash.hamming(PHash.hash(base), PHash.hash(noisy))
        assertTrue("扰动后距离 $d 应 ≤ 6", d <= 6)
    }

    @Test
    fun differentImagesFarApart() {
        assertTrue("不同内容应远离", PHash.hamming(PHash.hash(photo(3)), PHash.hash(photo(11))) > 6)
        assertTrue("照片 vs 象块应远离", PHash.hamming(PHash.hash(photo(3)), PHash.hash(quadrants())) > 6)
        assertTrue("照片 vs 细棋盘应远离", PHash.hamming(PHash.hash(photo(3)), PHash.hash(checkerFine())) > 6)
    }

    @Test
    fun hammingBasics() {
        assertEquals(0, PHash.hamming(0b1010L, 0b1010L))
        assertEquals(2, PHash.hamming(0b1010L, 0b1100L))
        assertEquals(64, PHash.hamming(0L, -1L))
    }

    @Test
    fun storeDedupesAndTrims() {
        val f = File.createTempFile("phash", ".txt").apply { deleteOnExit() }
        val s = PHashStore(f, max = 3)
        val h1 = PHash.hash(photo(3))
        assertFalse(s.contains(h1))
        s.add(h1)
        assertTrue(s.contains(h1))
        assertTrue(s.contains(h1 xor 0b111L)) // 距离 3 ≤ 6 视为重复
        assertFalse(s.contains(h1 xor -1L))    // 全不同不算重复
        s.add(0x1L); s.add(0x200000000L); s.add(0x3L) // max=3，最早的 h1 被挤掉
        val reloaded = PHashStore(f, max = 3)
        assertEquals(3, reloaded.size())
        assertFalse(reloaded.contains(h1))
    }
}
