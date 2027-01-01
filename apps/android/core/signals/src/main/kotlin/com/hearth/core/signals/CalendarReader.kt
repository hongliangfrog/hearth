package com.hearth.core.signals

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import com.hearth.core.model.CalendarEvent
import com.hearth.core.model.CalendarWindow
import java.time.Instant

/**
 * 系统日历（docs/PRODUCT_BACKLOG.md 3A.1）：读取今天起 N 天的日程，交给管家做冲突提醒与简报。
 * 只读：管家不修改手机日历。只取标题、地点、起止时间；参会人、描述等不读取。
 */
object CalendarReader {
    const val WINDOW_DAYS = 30
    private const val MAX_EVENTS = 1500

    fun granted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** 没有权限时返回 null。 */
    fun read(context: Context, days: Int = WINDOW_DAYS, now: Long = System.currentTimeMillis()): CalendarWindow? {
        if (!granted(context)) return null
        // 从今天 0 点开始，便于管家看到“今天已经过去的安排”
        val from = now - (now % 86_400_000L) - 86_400_000L
        val to = now + days * 86_400_000L
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, from)
            ContentUris.appendId(it, to)
        }.build()
        val events = mutableListOf<CalendarEvent>()
        context.contentResolver.query(
            uri,
            arrayOf(
                CalendarContract.Instances.EVENT_ID,
                CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END,
                CalendarContract.Instances.TITLE,
                CalendarContract.Instances.EVENT_LOCATION,
                CalendarContract.Instances.ALL_DAY,
                CalendarContract.Instances.STATUS,
            ),
            // 已取消的日程不同步
            "${CalendarContract.Instances.STATUS} IS NULL OR ${CalendarContract.Instances.STATUS} != ?",
            arrayOf(CalendarContract.Instances.STATUS_CANCELED.toString()),
            "${CalendarContract.Instances.BEGIN} ASC",
        )?.use { c ->
            val id = c.getColumnIndexOrThrow(CalendarContract.Instances.EVENT_ID)
            val begin = c.getColumnIndexOrThrow(CalendarContract.Instances.BEGIN)
            val end = c.getColumnIndexOrThrow(CalendarContract.Instances.END)
            val title = c.getColumnIndexOrThrow(CalendarContract.Instances.TITLE)
            val location = c.getColumnIndexOrThrow(CalendarContract.Instances.EVENT_LOCATION)
            val allDay = c.getColumnIndexOrThrow(CalendarContract.Instances.ALL_DAY)
            while (c.moveToNext() && events.size < MAX_EVENTS) {
                val start = c.getLong(begin)
                val finish = c.getLong(end).takeIf { it > start } ?: (start + 3_600_000L)
                events += CalendarEvent(
                    // 重复日程的每次发生分别同步：事件 ID + 开始时间
                    eventId = "${c.getLong(id)}:$start",
                    title = c.getString(title).orEmpty().take(500),
                    location = c.getString(location)?.take(500)?.takeIf { it.isNotBlank() },
                    startAt = Instant.ofEpochMilli(start).toString(),
                    endAt = Instant.ofEpochMilli(finish).toString(),
                    allDay = c.getInt(allDay) == 1,
                )
            }
        }
        return CalendarWindow(
            from = Instant.ofEpochMilli(from).toString(),
            to = Instant.ofEpochMilli(to).toString(),
            events = events,
        )
    }
}
