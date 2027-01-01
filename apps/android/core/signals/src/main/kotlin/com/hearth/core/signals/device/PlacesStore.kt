package com.hearth.core.signals.device

import android.content.Context

/*
 * 手机上记住的“家 / 公司”坐标（需求 10.1 的 `device_location_category`）。
 *
 * 只存在本机 SharedPreferences，不上传、不进观察、不出手机——
 * 管家问位置时拿到的只有「家 / 公司 / 外出」这个类别（见 [LocationCategory]）。
 */
object PlacesStore {

    const val HOME = "home"
    const val WORK = "work"

    /** 同一个类别最多记几个（搬家、换工作时可以留旧的做参考）。 */
    private const val MAX = 5

    private const val PREFS = "hearth_device_places"

    fun homes(context: Context): List<GeoPlace> = read(context, HOME)

    fun works(context: Context): List<GeoPlace> = read(context, WORK)

    fun read(context: Context, which: String): List<GeoPlace> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key(which), "")
            .orEmpty()
            .split(';')
            .mapNotNull { decode(it) }

    /** 同标签的覆盖旧的；写回成功返回 true。 */
    fun add(context: Context, which: String, place: GeoPlace): Boolean {
        require(which == HOME || which == WORK) { "只能记录家或公司" }
        require(place.lat.isFinite() && place.lng.isFinite() && kotlin.math.abs(place.lat) <= 90 && kotlin.math.abs(place.lng) <= 180) {
            "坐标不合理"
        }
        val list = read(context, which).filterNot { it.label == place.label } + place
        val keep = list.takeLast(MAX)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(key(which), keep.joinToString(";") { encode(it) })
            .apply()
        return true
    }

    fun clear(context: Context, which: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(key(which)).apply()
    }

    /** 有没有记过任何地点：没记过时先请主人“把当前位置设为家”。 */
    fun isEmpty(context: Context): Boolean = homes(context).isEmpty() && works(context).isEmpty()

    private fun key(which: String) = if (which == WORK) "work" else "home"

    private fun encode(p: GeoPlace) = "${p.label.replace('|', ' ').replace(';', ' ').take(20)}|${p.lat}|${p.lng}"

    private fun decode(line: String): GeoPlace? {
        val parts = line.trim().split('|')
        if (parts.size != 3) return null
        val lat = parts[1].toDoubleOrNull() ?: return null
        val lng = parts[2].toDoubleOrNull() ?: return null
        val label = parts[0].ifEmpty { "地点" }
        return GeoPlace(label, lat, lng)
    }
}
