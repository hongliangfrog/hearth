package com.hearth.core.signals.device

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** 一个记住的地点（家、公司），只存在手机上。 */
data class GeoPlace(val label: String, val lat: Double, val lng: Double)

/*
 * 位置类别（需求 10.1 的 `device_location_category`、R05 W9.2）：
 * 管家只问“主人现在算在家、在公司，还是外出”，永远拿不到经纬度，也拿不到轨迹。
 *
 * 两条判断路径，都不上传坐标：
 *  - 连着家里的 Wi-Fi 就直接算到家（[fromWifi]，比 GPS 省电也准）；
 *  - 否则用手机记录过的“家 / 公司”坐标做 haversine 距离判断（[classify]）。
 */
object LocationCategory {

    const val HOME = "家"
    const val WORK = "公司"
    const val AWAY = "外出"

    /** 默认判定半径：250 米内算“在那个地点”（小区门口、写字楼大堂）。 */
    const val DEFAULT_RADIUS_M = 250.0

    private const val EARTH_R_M = 6_371_000.0

    /** 两点间大圆距离（米）。同一点为 0；纯函数，无副作用。 */
    fun distanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2) * sin(dLng / 2)
        return 2 * EARTH_R_M * atan2(sqrt(a), sqrt(1 - a))
    }

    /**
     * 归类：命中半径内的那个最近的地点；都不在半径内算「外出」。
     * 家和公司挨得很近时，取更近的那个——这样“在家办公”不会两边都算。
     */
    fun classify(
        lat: Double,
        lng: Double,
        homes: List<GeoPlace>,
        works: List<GeoPlace>,
        radiusM: Double = DEFAULT_RADIUS_M,
    ): String {
        val r = if (radiusM.isFinite() && radiusM > 0) radiusM else DEFAULT_RADIUS_M
        val dh = homes.minOfOrNull { distanceMeters(lat, lng, it.lat, it.lng) } ?: Double.MAX_VALUE
        val dw = works.minOfOrNull { distanceMeters(lat, lng, it.lat, it.lng) } ?: Double.MAX_VALUE
        return when {
            dh <= r && dh <= dw -> HOME
            dw <= r -> WORK
            else -> AWAY
        }
    }

    /**
     * Wi-Fi 判断：连上家里那个 SSID 就算在家。
     * 家里 Wi-Fi 没设置、或当前没连 Wi-Fi 时返回 null——让调用方退回坐标判断。
     */
    fun fromWifi(ssid: String?, homeWifi: String?): String? {
        val home = homeWifi?.trim()?.trim('"')?.takeIf { it.isNotEmpty() } ?: return null
        val current = ssid?.trim()?.trim('"')?.takeIf { it.isNotEmpty() } ?: return null
        // 同一 SSID 常被加上 "-5G"、"_home" 之类后缀；完全相同才算到家，其余交给坐标
        return if (current == home) HOME else null
    }

    /** 给管家看的一句话：只有类别和“多久以前判断的”，绝不带坐标、地址、地点名。 */
    fun answer(category: String, ageMin: Long? = null): String = buildString {
        append(
            when (category) {
                HOME -> "在家"
                WORK -> "在公司"
                else -> "在外面（不是家、也不是公司）"
            },
        )
        ageMin?.let { append("（${it} 分钟前的定位）") }
    }
}
