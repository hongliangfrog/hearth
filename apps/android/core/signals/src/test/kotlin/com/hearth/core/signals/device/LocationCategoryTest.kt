package com.hearth.core.signals.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 位置类别（R05 W9.2 / 需求 10.1）：只回答「家 / 公司 / 外出」，判断本身是纯几何。 */
class LocationCategoryTest {

    private val home = GeoPlace("家", 31.1590, 121.4400)
    private val work = GeoPlace("公司", 31.2304, 121.4737)

    @Test
    fun `同一个点距离为 0`() {
        assertEquals(0.0, LocationCategory.distanceMeters(31.0, 121.0, 31.0, 121.0), 0.001)
    }

    @Test
    fun `一度纬差约 111 公里`() {
        val d = LocationCategory.distanceMeters(0.0, 0.0, 1.0, 0.0)
        assertTrue("纬度 1 度应约 111 公里，实得 $d", d in 111_000.0..111_400.0)
    }

    @Test
    fun `北京到上海约一千公里`() {
        val d = LocationCategory.distanceMeters(39.9042, 116.4074, 31.2304, 121.4737)
        assertTrue("北京到上海应约 1067 公里，实得 $d", d in 1_050_000.0..1_085_000.0)
    }

    @Test
    fun `半径内算到家与到公司，半径外算外出`() {
        // 纬差 0.001 度 ≈ 111 米，在 250 米半径内
        assertEquals(LocationCategory.HOME, LocationCategory.classify(31.1598, 121.4400, listOf(home), listOf(work)))
        assertEquals(LocationCategory.WORK, LocationCategory.classify(31.2306, 121.4739, listOf(home), listOf(work)))
        // 纬差 0.005 度 ≈ 556 米，出半径了
        assertEquals(LocationCategory.AWAY, LocationCategory.classify(31.1640, 121.4400, listOf(home), listOf(work)))
    }

    @Test
    fun `哪个近就算哪个`() {
        val near = GeoPlace("家", 31.0, 121.0)
        val alsoNear = GeoPlace("公司", 31.001, 121.0) // 距家约 111 米
        assertEquals(LocationCategory.HOME, LocationCategory.classify(31.0, 121.0, listOf(near), listOf(alsoNear)))
        assertEquals(LocationCategory.WORK, LocationCategory.classify(31.0015, 121.0, listOf(near), listOf(alsoNear)))
    }

    @Test
    fun `没记住地点时一律算外出`() {
        assertEquals(LocationCategory.AWAY, LocationCategory.classify(31.0, 121.0, emptyList(), emptyList()))
    }

    @Test
    fun `半径传坏了退回默认值`() {
        assertEquals(LocationCategory.HOME, LocationCategory.classify(31.1598, 121.4400, listOf(home), emptyList(), Double.NaN))
        assertEquals(LocationCategory.HOME, LocationCategory.classify(31.1598, 121.4400, listOf(home), emptyList(), 0.0))
        // 自定义半径：50 米内才算在家
        assertEquals(LocationCategory.AWAY, LocationCategory.classify(31.1598, 121.4400, listOf(home), emptyList(), 50.0))
    }

    @Test
    fun `连着家里 wifi 直接算在家`() {
        assertEquals(LocationCategory.HOME, LocationCategory.fromWifi("Home_5G", "Home_5G"))
        assertEquals(LocationCategory.HOME, LocationCategory.fromWifi("\"Home_5G\"", "Home_5G"))
        // 别的 Wi-Fi、没连、没设家里 Wi-Fi 都交给坐标判断（返回 null）
        assertNull(LocationCategory.fromWifi("ChinaNet-5G", "Home_5G"))
        assertNull(LocationCategory.fromWifi(null, "Home_5G"))
        assertNull(LocationCategory.fromWifi("Home_5G", null))
        assertNull(LocationCategory.fromWifi("Home_5G", "  "))
    }

    @Test
    fun `回答里不出现坐标`() {
        val text = LocationCategory.answer(LocationCategory.AWAY, 3)
        assertTrue(text.contains("外面"))
        assertTrue(text.contains("3 分钟前"))
        assertTrue(!text.contains("31.") && !text.contains("121."))
        assertTrue(LocationCategory.answer(LocationCategory.HOME).startsWith("在家"))
    }
}
