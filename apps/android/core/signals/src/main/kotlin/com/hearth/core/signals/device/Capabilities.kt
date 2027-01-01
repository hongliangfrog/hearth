package com.hearth.core.signals.device

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import com.hearth.core.model.ObservationInput
import com.hearth.core.signals.CalendarReader
import kotlinx.serialization.json.JsonElement
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

/*
 * 首批手机能力（docs/STEWARD.md 第 4 节）：日历、截图、笔记、通讯录、使用情况。
 * 每项只声明“能提供什么”，不写任何“拿来做什么”的业务规则——那由管家对照家庭目标判断。
 */

private fun granted(context: Context, permission: String) =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

/** 手机上保存“上次采到哪里”的小存储。 */
internal class Cursor(context: Context, private val key: String) {
    private val prefs = context.getSharedPreferences("hearth_device_cursors", Context.MODE_PRIVATE)
    fun get(default: Long = 0L): Long = prefs.getLong(key, default)
    fun set(value: Long) = prefs.edit().putLong(key, value).apply()
    fun getString(): String? = prefs.getString("${key}_s", null)
    fun setString(value: String?) = prefs.edit().putString("${key}_s", value).apply()
}

private val LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/** 解析管家给出的本地时间（“2026-10-08 19:00”或带时区的 ISO）。 */
internal fun parseLocal(text: String): Long {
    val t = text.trim()
    return runCatching { Instant.parse(t).toEpochMilli() }.getOrNull()
        ?: runCatching { java.time.OffsetDateTime.parse(t).toInstant().toEpochMilli() }.getOrNull()
        ?: LocalDateTime.parse(t.replace('T', ' ').take(16), LOCAL).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
}

// ===========================================================================
// 日历：看未来日程（感官）+ 添加日程、查空闲（双手）
// ===========================================================================

@Singleton
class CalendarCapability @Inject constructor() : DeviceCapability {
    override val id = "calendar"
    override val title = "手机日历"
    override val description = "看到未来 30 天的日程；可以替你添加日程、查某段时间有没有空"
    override val kind = "both"
    override val permissions = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)

    override fun permitted(context: Context) = granted(context, Manifest.permission.READ_CALENDAR)

    override val actions = listOf(
        action(
            "write", "在手机日历里写一条日程（写完会回读核对，确实存上了才算成功）", "write",
            Param("title", "string", "日程标题"),
            Param("start", "string", "开始时间，本地时间 YYYY-MM-DD HH:mm"),
            Param("minutes", "integer", "时长（分钟），默认 60", required = false),
            Param("location", "string", "地点", required = false),
        ),
        action(
            "add_event", "在手机日历里添加一条日程", "write",
            Param("title", "string", "日程标题"),
            Param("start", "string", "开始时间，本地时间 YYYY-MM-DD HH:mm"),
            Param("minutes", "integer", "时长（分钟），默认 60", required = false),
            Param("location", "string", "地点", required = false),
        ),
        action(
            "free_busy", "查某段时间里手机日历上已有的安排", "read",
            Param("from", "string", "开始，本地时间 YYYY-MM-DD HH:mm"),
            Param("to", "string", "结束，本地时间 YYYY-MM-DD HH:mm"),
        ),
    )

    /** 日历变化本身不算“新情况”（已由后台同步到家里的日历镜像），这里不重复采集。 */
    override suspend fun collect(context: Context): List<ObservationInput> = emptyList()

    override suspend fun execute(context: Context, action: String, args: Map<String, JsonElement>): String = when (action) {
        "write", "add_event" -> addEvent(context, args)
        "free_busy" -> freeBusy(context, args)
        else -> super.execute(context, action, args)
    }

    /** 写入后必回读（需求 10.1、R05 W9.1）：insert 返回了 Uri 不算成功，真能查到那条才算。 */
    private fun addEvent(context: Context, args: Map<String, JsonElement>): String {
        if (!granted(context, Manifest.permission.WRITE_CALENDAR)) error("没有写日历的权限，请主人在手机设置里允许")
        val title = args.str("title") ?: error("缺少标题")
        val start = parseLocal(args.str("start") ?: error("缺少开始时间"))
        val end = start + (args.int("minutes") ?: 60) * 60_000L
        val calendarId = primaryCalendar(context) ?: error("手机上没有可写的日历账户")
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DTSTART, start)
            put(CalendarContract.Events.DTEND, end)
            put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
            args.str("location")?.let { put(CalendarContract.Events.EVENT_LOCATION, it) }
            put(CalendarContract.Events.DESCRIPTION, "由 Hearth 管家添加")
        }
        val inserted = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
            ?: error("写入日历失败")
        val id = runCatching { ContentUris.parseId(inserted) }.getOrNull()
        val back = id?.let { readBack(context, it) }
        if (back == null) error("日历写进去了但回读不到（可能被日历 App 拒收或账户只读），请主人在手机上确认一下")
        val fmt = DateTimeFormatter.ofPattern("M月d日 HH:mm").withZone(ZoneId.systemDefault())
        return "已添加到手机日历并核对过：${fmt.format(Instant.ofEpochMilli(start))} $back"
    }

    /** 回读那一条的标题；查不到返回 null。 */
    private fun readBack(context: Context, eventId: Long): String? = runCatching {
        context.contentResolver.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId),
            arrayOf(CalendarContract.Events.TITLE),
            null,
            null,
            null,
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    private fun freeBusy(context: Context, args: Map<String, JsonElement>): String {
        val from = parseLocal(args.str("from") ?: error("缺少开始"))
        val to = parseLocal(args.str("to") ?: error("缺少结束"))
        val days = ((to - from) / 86_400_000L).toInt().coerceIn(1, 30)
        val window = CalendarReader.read(context, days, from) ?: error("没有读日历的权限")
        val busy = window.events.filter { e -> Instant.parse(e.startAt).toEpochMilli() < to && Instant.parse(e.endAt).toEpochMilli() > from }
        if (busy.isEmpty()) return "这段时间手机日历上没有安排"
        val fmt = DateTimeFormatter.ofPattern("M月d日 HH:mm").withZone(ZoneId.systemDefault())
        return "这段时间已有：\n" + busy.joinToString("\n") { "- ${fmt.format(Instant.parse(it.startAt))} ${it.title}" }
    }

    /** 优先主日历，其次任意可写日历。 */
    private fun primaryCalendar(context: Context): Long? {
        context.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.IS_PRIMARY, CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL),
            "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ?",
            arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString()),
            null,
        )?.use { c ->
            var any: Long? = null
            while (c.moveToNext()) {
                val id = c.getLong(0)
                if (c.getInt(1) == 1) return id
                if (any == null) any = id
            }
            return any
        }
        return null
    }
}

// ===========================================================================
// 截图：新截图交给视觉模型转写，作为观察（感官）
// ===========================================================================

@Singleton
class ScreenshotCapability @Inject constructor() : DeviceCapability {
    override val id = "screenshot"
    override val title = "截图"
    override val description = "你截的图（缴费通知、聊天里的安排、订单、行程）会转成文字交给管家，由它判断要不要跟进"
    override val kind = "sense"
    override val permissions = listOf(
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE,
    )

    override fun permitted(context: Context) = granted(context, permissions.first())

    /** 截图是图片，不走文字观察；由 [DeviceSenses] 读取 [newScreenshots] 后单独上传。 */
    override suspend fun collect(context: Context): List<ObservationInput> = emptyList()

    /** 上次之后的新截图（最多 5 张，太旧的忽略）。 */
    fun newScreenshots(context: Context): List<Pair<Uri, Long>> {
        val cursor = Cursor(context, "screenshot")
        val since = cursor.get(System.currentTimeMillis() - 3_600_000L)
        val out = mutableListOf<Pair<Uri, Long>>()
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media.RELATIVE_PATH, MediaStore.Images.Media.DISPLAY_NAME),
            "${MediaStore.Images.Media.DATE_ADDED} > ?",
            arrayOf((since / 1000).toString()),
            "${MediaStore.Images.Media.DATE_ADDED} DESC",
        )?.use { c ->
            while (c.moveToNext() && out.size < 5) {
                val path = (c.getString(2).orEmpty() + c.getString(3).orEmpty()).lowercase()
                // 只看截图，不看相机照片
                if (!path.contains("screenshot") && !path.contains("截屏") && !path.contains("截图")) continue
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0))
                out += uri to c.getLong(1) * 1000
            }
        }
        cursor.set(System.currentTimeMillis())
        return out
    }
}

// ===========================================================================
// 笔记：主人选定的文件夹里的文本笔记（感官）+ 追加、搜索（双手）
// ===========================================================================

@Singleton
class NotesCapability @Inject constructor() : DeviceCapability {
    override val id = "notes"
    override val title = "笔记"
    override val description = "读取你选定文件夹里的 Markdown / 文本笔记；管家可以往“Hearth 管家.md”里追加内容、搜索笔记"
    override val kind = "both"
    override val specialPermission = "需要选择一个笔记文件夹（例如 Obsidian 仓库）"

    override fun permitted(context: Context) = folder(context) != null

    override val actions = listOf(
        action("append", "往笔记文件夹里的“Hearth 管家.md”追加一段内容（例如整理好的清单、会议要点）", "write",
            Param("text", "string", "要追加的内容（Markdown）")),
        action("search", "在笔记里搜索关键词，返回匹配的片段", "read",
            Param("query", "string", "关键词")),
    )

    fun folder(context: Context): DocumentFile? {
        val uri = Cursor(context, "notes").getString()?.let(Uri::parse) ?: return null
        val persisted = context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        return if (persisted) DocumentFile.fromTreeUri(context, uri) else null
    }

    /** 设置页选好文件夹后调用（已 takePersistableUriPermission）。 */
    fun setFolder(context: Context, uri: Uri?) = Cursor(context, "notes").setString(uri?.toString())

    override suspend fun collect(context: Context): List<ObservationInput> {
        val root = folder(context) ?: return emptyList()
        val cursor = Cursor(context, "notes_mtime")
        val since = cursor.get(System.currentTimeMillis() - 86_400_000L)
        var newest = since
        val out = mutableListOf<ObservationInput>()
        for (f in textFiles(root, depth = 2)) {
            val m = f.lastModified()
            if (m <= since || f.name == APPEND_FILE) continue
            newest = maxOf(newest, m)
            val text = runCatching { context.contentResolver.openInputStream(f.uri)?.use { it.readBytes().decodeToString() } }.getOrNull() ?: continue
            out += ObservationInput(
                source = id,
                kind = "note",
                title = f.name,
                // 笔记可能很长：交最新的部分（通常新内容写在末尾）
                body = text.takeLast(3000),
                dedupeKey = "note:${f.uri}:$m",
                occurredAt = Instant.ofEpochMilli(m).toString(),
            )
            if (out.size >= 10) break
        }
        cursor.set(newest)
        return out
    }

    override suspend fun execute(context: Context, action: String, args: Map<String, JsonElement>): String {
        val root = folder(context) ?: error("主人还没选笔记文件夹")
        return when (action) {
            "append" -> {
                val text = args.str("text") ?: error("缺少内容")
                val file = root.findFile(APPEND_FILE) ?: root.createFile("text/markdown", APPEND_FILE.removeSuffix(".md")) ?: error("无法创建笔记文件")
                val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(LocalDateTime.now())
                context.contentResolver.openOutputStream(file.uri, "wa")?.use { it.write("\n\n## $stamp\n\n$text\n".toByteArray()) }
                    ?: error("无法写入笔记")
                "已追加到笔记“$APPEND_FILE”"
            }
            "search" -> {
                val q = args.str("query")?.trim().orEmpty()
                if (q.isEmpty()) error("缺少关键词")
                val hits = mutableListOf<String>()
                for (f in textFiles(root, depth = 3)) {
                    val text = runCatching { context.contentResolver.openInputStream(f.uri)?.use { it.readBytes().decodeToString() } }.getOrNull() ?: continue
                    text.lineSequence().filter { it.contains(q, ignoreCase = true) }.take(3).forEach { hits += "${f.name}：${it.trim().take(200)}" }
                    if (hits.size >= 15) break
                }
                if (hits.isEmpty()) "笔记里没有找到“$q”" else hits.joinToString("\n")
            }
            else -> super.execute(context, action, args)
        }
    }

    private fun textFiles(dir: DocumentFile, depth: Int): Sequence<DocumentFile> = sequence {
        for (f in dir.listFiles()) {
            if (f.isDirectory && depth > 0 && f.name?.startsWith('.') != true) yieldAll(textFiles(f, depth - 1))
            else if (f.isFile && (f.name?.endsWith(".md") == true || f.name?.endsWith(".txt") == true)) yield(f)
        }
    }

    companion object {
        const val APPEND_FILE = "Hearth 管家.md"
    }
}

// ===========================================================================
// 通讯录：按名字查电话（双手，只读）
// ===========================================================================

@Singleton
class ContactsCapability @Inject constructor() : DeviceCapability {
    override val id = "contacts"
    override val title = "通讯录"
    override val description = "按名字找联系人，只回姓名和号码后 4 位（完整号码留在手机上；要拨号时把姓名交给起草能力，由手机自己找号）"
    override val kind = "tool"
    override val permissions = listOf(Manifest.permission.READ_CONTACTS)

    override fun permitted(context: Context) = granted(context, Manifest.permission.READ_CONTACTS)

    override val actions = listOf(
        action("lookup", "按名字查联系人（只返回姓名 + 手机号末 4 位）", "read", Param("name", "string", "名字或备注，例如“物业”“王老师”")),
    )

    override suspend fun execute(context: Context, action: String, args: Map<String, JsonElement>): String {
        if (action != "lookup") return super.execute(context, action, args)
        val name = args.str("name")?.trim().orEmpty()
        if (name.isEmpty()) error("缺少名字")
        val out = mutableListOf<String>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
            arrayOf("%$name%"),
            null,
        )?.use { c ->
            while (c.moveToNext() && out.size < 5) {
                val line = ContactMask.display(c.getString(0), c.getString(1))
                if (!out.contains(line)) out += line
            }
        }
        return if (out.isEmpty()) "通讯录里没有“$name”"
        else out.joinToString("\n") + "\n（号码只显后 4 位。要打电话或发短信，把联系人名字交给起草能力就行，完整号码由手机自己查）"
    }
}

// ===========================================================================
// 使用情况：每天各 App 的使用时长（感官）
// ===========================================================================

@Singleton
class UsageCapability @Inject constructor() : DeviceCapability {
    override val id = "usage"
    override val title = "手机使用情况"
    override val description = "每天各个 App 用了多久（只统计时长，不看内容），用于屏幕时间、作息相关的目标"
    override val kind = "sense"
    override val specialPermission = "需要在系统设置里允许“使用情况访问权限”"

    override fun permitted(context: Context): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java)
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /** 每天一次：昨天各 App 的使用时长（前 10 名）。 */
    override suspend fun collect(context: Context): List<ObservationInput> {
        val cursor = Cursor(context, "usage_day")
        val today = java.time.LocalDate.now()
        val yesterday = today.minusDays(1)
        if (cursor.getString() == yesterday.toString()) return emptyList()
        val zone = ZoneId.systemDefault()
        val start = yesterday.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val usm = context.getSystemService(UsageStatsManager::class.java)
        val stats = usm.queryAndAggregateUsageStats(start, end)
            .values
            .filter { it.totalTimeInForeground > 60_000 && it.packageName != context.packageName }
            .sortedByDescending { it.totalTimeInForeground }
            .take(10)
        cursor.setString(yesterday.toString())
        if (stats.isEmpty()) return emptyList()
        val pm = context.packageManager
        val total = stats.sumOf { it.totalTimeInForeground } / 60_000
        val lines = stats.map { s ->
            val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(s.packageName, 0)).toString() }.getOrDefault(s.packageName)
            "$label ${s.totalTimeInForeground / 60_000} 分钟"
        }
        return listOf(
            ObservationInput(
                source = id,
                kind = "daily_usage",
                title = "$yesterday 手机使用 $total 分钟",
                body = lines.joinToString("；"),
                dedupeKey = "usage:$yesterday",
                occurredAt = Instant.ofEpochMilli(end - 1).toString(),
            ),
        )
    }
}
