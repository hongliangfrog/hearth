package com.hearth.core.signals.device

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Uri
import android.net.wifi.WifiInfo
import android.os.Build
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Telephony
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.hearth.core.signals.SignalSettings
import kotlinx.serialization.json.JsonElement
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/*
 * 全量权限下的手机能力（.kiro/specs/standalone-mobile-runtime 需求 10、23）。
 * 原则：主人授予权限后默认开启；每次使用都留使用审计（DeviceUsageLog）；
 * 对外动作（发短信、打电话、付款）只做到确认页，由主人按下最后一下。
 */

private val HM = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault())

private fun granted(context: Context, vararg p: String) =
    p.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

// ===========================================================================
// 短信：按条件查询（识别管线已经在实时处理新短信，这里是“回头查”）
// ===========================================================================

@Singleton
class SmsCapability @Inject constructor(private val usage: DeviceUsageLog) : DeviceCapability {
    override val id = "sms"
    override val title = "短信"
    override val description = "按关键词、发件人、时间查询短信（快递、账单、银行、学校通知）。验证码类短信不会交给管家"
    override val kind = "tool"
    override val permissions = listOf(Manifest.permission.READ_SMS)
    override fun permitted(context: Context) = granted(context, Manifest.permission.READ_SMS)

    override val actions = listOf(
        action(
            "search", "查询短信，返回时间、发件人、内容（最多 30 条）", "read",
            Param("query", "string", "关键词，例如“快递”“账单”“学校”", required = false),
            Param("from", "string", "发件人号码或名称的一部分", required = false),
            Param("days", "integer", "最近几天，默认 30", required = false),
        ),
    )

    override suspend fun execute(context: Context, action: String, args: Map<String, JsonElement>): String {
        if (action != "search") return super.execute(context, action, args)
        usage.record("sms", "管家查询短信：${args.str("query") ?: args.str("from") ?: "最近"}")
        val since = System.currentTimeMillis() - (args.int("days") ?: 30).coerceIn(1, 365) * 86_400_000L
        val q = args.str("query")
        val from = args.str("from")
        val out = mutableListOf<String>()
        context.contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
            "${Telephony.Sms.DATE} >= ?",
            arrayOf(since.toString()),
            "${Telephony.Sms.DATE} DESC",
        )?.use { c ->
            while (c.moveToNext() && out.size < 30) {
                val addr = c.getString(0).orEmpty()
                val body = c.getString(1).orEmpty()
                if (from != null && !addr.contains(from)) continue
                if (q != null && !body.contains(q)) continue
                if (OTP.containsMatchIn(body)) continue // 验证码不交给管家
                out += "${HM.format(Instant.ofEpochMilli(c.getLong(2)))} $addr：${body.take(300)}"
            }
        }
        return if (out.isEmpty()) "没有找到符合条件的短信" else "<资料 来源=\"短信\">\n${out.joinToString("\n")}\n</资料>"
    }

    private companion object {
        val OTP = Regex("(验证码|校验码|动态码|verification code)", RegexOption.IGNORE_CASE)
    }
}

// ===========================================================================
// 通话记录：谁、何时、多久（不录音、不读内容）
// ===========================================================================

@Singleton
class CallLogCapability @Inject constructor(private val usage: DeviceUsageLog) : DeviceCapability {
    override val id = "calllog"
    override val title = "通话记录"
    override val description = "看最近和谁通过电话、多久（只有时间和时长，不录音）。用于“上次给物业打电话是什么时候”这类问题，以及该回的电话"
    override val kind = "tool"
    override val permissions = listOf(Manifest.permission.READ_CALL_LOG)
    override fun permitted(context: Context) = granted(context, Manifest.permission.READ_CALL_LOG)

    override val actions = listOf(
        action(
            "recent", "最近的通话（最多 30 条），可按号码或联系人名过滤", "read",
            Param("who", "string", "联系人名或号码的一部分", required = false),
            Param("missedOnly", "boolean", "只看未接来电", required = false),
        ),
    )

    @SuppressLint("MissingPermission")
    override suspend fun execute(context: Context, action: String, args: Map<String, JsonElement>): String {
        if (action != "recent") return super.execute(context, action, args)
        usage.record("calllog", "管家查看通话记录")
        val who = args.str("who")
        val missedOnly = args["missedOnly"]?.toString() == "true"
        val out = mutableListOf<String>()
        context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls.CACHED_NAME, CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.TYPE),
            null,
            null,
            "${CallLog.Calls.DATE} DESC",
        )?.use { c ->
            while (c.moveToNext() && out.size < 30) {
                val name = c.getString(0).orEmpty()
                val num = c.getString(1).orEmpty()
                val type = c.getInt(4)
                if (who != null && !name.contains(who) && !num.contains(who)) continue
                if (missedOnly && type != CallLog.Calls.MISSED_TYPE) continue
                val t = when (type) {
                    CallLog.Calls.INCOMING_TYPE -> "来电"
                    CallLog.Calls.OUTGOING_TYPE -> "去电"
                    CallLog.Calls.MISSED_TYPE -> "未接"
                    else -> "其他"
                }
                out += "${HM.format(Instant.ofEpochMilli(c.getLong(2)))} $t ${name.ifEmpty { num }} ${c.getLong(3)}秒"
            }
        }
        return if (out.isEmpty()) "没有符合条件的通话" else out.joinToString("\n")
    }
}

// ===========================================================================
// 位置：管家只拿到「家 / 公司 / 外出」这个类别（需求 10.1 的 `device_location_category`）
// ===========================================================================

@Singleton
class LocationCapability @Inject constructor(
    private val usage: DeviceUsageLog,
    private val settings: SignalSettings,
) : DeviceCapability {
    override val id = "location"
    override val title = "位置"
    override val description = "知道主人大概在哪一类地方（在家 / 在公司 / 外出），用于出门提醒、接送达、天气；家与公司只记在手机本地，不上传、不记轨迹"
    override val kind = "tool"
    override val permissions = listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
    override fun permitted(context: Context) = granted(context, Manifest.permission.ACCESS_COARSE_LOCATION)

    override val actions = listOf(
        action("category", "主人在家、在公司，还是外出（只有类别，不返回坐标）", "read"),
        action("where", "主人现在大概在哪（经纬度保留 2 位小数，约 1 公里精度）", "read"),
        action(
            "set_home", "把主人当前的位置记为“家”（只存在手机上，不上传）", "write",
            Param("label", "string", "叫什么，默认“家”", required = false),
        ),
        action(
            "set_work", "把主人当前的位置记为“公司”（只存在手机上，不上传）", "write",
            Param("label", "string", "叫什么，默认“公司”", required = false),
        ),
    )

    @SuppressLint("MissingPermission")
    override suspend fun execute(context: Context, action: String, args: Map<String, JsonElement>): String = when (action) {
        "category" -> category(context)
        "where" -> where(context)
        "set_home" -> remember(context, PlacesStore.HOME, args.str("label")?.take(20).orEmpty().ifEmpty { "家" })
        "set_work" -> remember(context, PlacesStore.WORK, args.str("label")?.take(20).orEmpty().ifEmpty { "公司" })
        else -> super.execute(context, action, args)
    }

    /** 位置类别：先认家里 Wi-Fi（准且省电），再问本地记过家/公司坐标。无论哪条路都只回类别。 */
    private suspend fun category(context: Context): String {
        usage.record("location", "管家查看位置类别")
        LocationCategory.fromWifi(currentSsid(context), settings.current().homeWifi)?.let { return LocationCategory.answer(it) }
        if (PlacesStore.isEmpty(context)) {
            return "说不准在哪：手机还没记住“家”和“公司”的位置。请主人到了家或公司说一句“把这里设为家”，以后就能判断"
        }
        val loc = lastKnown(context) ?: error("暂时拿不到位置（定位关闭或很久没有定位）")
        val ageMin = (System.currentTimeMillis() - loc.time) / 60_000
        val c = LocationCategory.classify(loc.latitude, loc.longitude, PlacesStore.homes(context), PlacesStore.works(context))
        return LocationCategory.answer(c, ageMin)
    }

    @SuppressLint("MissingPermission")
    private fun where(context: Context): String {
        usage.record("location", "管家查看大概位置")
        val loc = lastKnown(context) ?: error("暂时拿不到位置（定位关闭或很久没有定位）")
        val ageMin = (System.currentTimeMillis() - loc.time) / 60_000
        return "约在 %.2f, %.2f（%d 分钟前的定位）".format(loc.latitude, loc.longitude, ageMin)
    }

    private fun remember(context: Context, which: String, label: String): String {
        val loc = lastKnown(context) ?: error("暂时拿不到位置，设不了“$label”（定位关闭或很久没有定位）")
        PlacesStore.add(context, which, GeoPlace(label, loc.latitude, loc.longitude))
        return "已把这里记为“$label”（只存在手机上，管家拿不到坐标）"
    }

    @SuppressLint("MissingPermission")
    private fun lastKnown(context: Context): Location? {
        val lm = context.getSystemService(LocationManager::class.java) ?: return null
        return lm.getProviders(true).mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
    }

    /** 当前连着的 Wi-Fi 名（没定位权限时系统不给了，当没连处理）。 */
    private fun currentSsid(context: Context): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val caps = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull() ?: return null
        val ssid = (caps.transportInfo as? WifiInfo)?.ssid ?: return null
        val clean = ssid.trim('"').trim()
        return clean.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
    }
}

// ===========================================================================
// 相册：按时间查截图 / 照片（返回条目，具体识别走多图管线）
// ===========================================================================

@Singleton
class MediaCapability @Inject constructor(private val usage: DeviceUsageLog, private val mind: com.hearth.core.data.repository.MindRepository) : DeviceCapability {
    override val id = "media"
    override val title = "相册"
    override val description = "按时间查你的截图和照片，需要时把选中的图交给管家识别（订单、票据、聊天截图）"
    override val kind = "tool"
    override val permissions = if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.READ_MEDIA_IMAGES) else listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    override fun permitted(context: Context) = permissions.all { granted(context, it) }

    override val actions = listOf(
        action(
            "list", "列出最近的图片（时间、是否截图、尺寸），最多 30 张", "read",
            Param("days", "integer", "最近几天，默认 3", required = false),
            Param("screenshotsOnly", "boolean", "只看截图，默认 true", required = false),
        ),
        // E2b-11 按需取图：风险按 write 申报——模型发起时服务端复核（needsReview 对 device_* 生效），
        // 主人确认后才执行；端侧三道闸照常生效（私照初筛不过就不上传）
        action(
            "analyze", "按时间从相册挑图交给管家识别（证件、票据、订单截图），每次最多 5 张", "write",
            Param("days", "integer", "最近几天，默认 3（1-30）", required = false),
            Param("keyword", "string", "按路径/文件名关键词筛选，如 Screenshot，可省略", required = false),
            Param("limit", "integer", "最多几张，1-5，默认 5", required = false),
        ),
    )

    override suspend fun execute(context: Context, action: String, args: Map<String, JsonElement>): String {
        if (action == "analyze") return analyze(context, args)
        if (action != "list") return super.execute(context, action, args)
        usage.record("media", "管家查看最近的图片")
        val since = (System.currentTimeMillis() - (args.int("days") ?: 3).coerceIn(1, 60) * 86_400_000L) / 1000
        val shotsOnly = args["screenshotsOnly"]?.toString() != "false"
        val out = mutableListOf<String>()
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media.RELATIVE_PATH, MediaStore.Images.Media.WIDTH, MediaStore.Images.Media.HEIGHT),
            "${MediaStore.Images.Media.DATE_ADDED} >= ?",
            arrayOf(since.toString()),
            "${MediaStore.Images.Media.DATE_ADDED} DESC",
        )?.use { c ->
            while (c.moveToNext() && out.size < 30) {
                val path = c.getString(2).orEmpty()
                val shot = path.contains("Screenshot", ignoreCase = true) || path.contains("截屏") || path.contains("截图")
                if (shotsOnly && !shot) continue
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0))
                out += "${HM.format(Instant.ofEpochSecond(c.getLong(1)))} ${if (shot) "截图" else "照片"} ${c.getInt(3)}×${c.getInt(4)} $uri"
            }
        }
        return if (out.isEmpty()) "这段时间没有图片" else out.joinToString("\n") + "\n（要识别哪几张，请主人在相册里选中后分享给 Hearth，或打开“截图自动收录”）"
    }

    /** E2b-11：按时间选图 → 过 ImagePipeline 三道闸 → 提交多图管线。识别结论以家侧批次结果为准。 */
    private suspend fun analyze(context: Context, args: Map<String, JsonElement>): String {
        val (days, limit) = analyzeLimits(args.int("days"), args.int("limit"))
        val kw = args.str("keyword")?.take(40)
        usage.record("media", "管家按需取图识别（最近 $days 天${kw?.let { "，关键词 $it" } ?: ""}）")
        val since = (System.currentTimeMillis() - days * 86_400_000L) / 1000
        val images = mutableListOf<com.hearth.core.network.MediaImage>()
        var scanned = 0
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.RELATIVE_PATH, MediaStore.Images.Media.DISPLAY_NAME),
            "${MediaStore.Images.Media.DATE_ADDED} >= ?",
            arrayOf(since.toString()),
            "${MediaStore.Images.Media.DATE_ADDED} DESC",
        )?.use { c ->
            while (c.moveToNext() && images.size < limit && scanned < limit * 10) {
                val path = (c.getString(1).orEmpty() + "/" + c.getString(2).orEmpty())
                if (kw != null && !path.contains(kw, ignoreCase = true)) continue
                scanned++
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0))
                runCatching { ImagePipeline.gate(context, uri) }.getOrNull()?.let { images += it }
            }
        }
        if (images.isEmpty()) return "最近 $days 天没有能上传的图（没有匹配、重复、或被端侧隐私初筛挡下——人像私照不上传）"
        val batch = mind.submitMedia(source = "analyze", note = "按需取图：最近 $days 天${kw?.let { "，关键词 $it" } ?: ""}", images = images)
        return batch.fold(
            onFailure = { "上传失败：${it.message ?: "网络不稳"}，稍后可重试" },
            onSuccess = { v -> "已交给识别管线 ${images.size} 张（候选看了 $scanned 张，其余是重复或被初筛挡下）。批次 ${v.id} 状态 ${v.status}，结论出来后我以多图识别摘要为准，不要重复调用。" },
        )
    }

    companion object {
        /** 参数钳位（纯函数便于单测）：days 1..30 默认 3；limit 1..5 默认 5（设计上限 ≤5）。 */
        fun analyzeLimits(days: Int?, limit: Int?): Pair<Int, Int> =
            (days ?: 3).coerceIn(1, 30) to (limit ?: 5).coerceIn(1, 5)
    }
}

// ===========================================================================
// 本机通知：管家直接在手机上弹一条通知（不经服务器推送）
// ===========================================================================

@Singleton
class NotifyCapability @Inject constructor() : DeviceCapability {
    override val id = "notify"
    override val title = "本机通知"
    override val description = "管家直接在手机上弹通知（出门提醒、到家提醒）"
    override val kind = "tool"
    override fun permitted(context: Context) =
        Build.VERSION.SDK_INT < 33 || granted(context, Manifest.permission.POST_NOTIFICATIONS)

    override val actions = listOf(
        action(
            "show", "在主人手机上弹一条通知", "write",
            Param("title", "string", "标题"),
            Param("body", "string", "内容", required = false),
        ),
    )

    @SuppressLint("MissingPermission")
    override suspend fun execute(context: Context, action: String, args: Map<String, JsonElement>): String {
        if (action != "show") return super.execute(context, action, args)
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "管家提醒", NotificationManager.IMPORTANCE_HIGH))
        }
        val title = args.str("title")?.take(60) ?: error("缺少标题")
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(args.str("body")?.take(300))
            .setAutoCancel(true)
            .build()
        nm.notify(title.hashCode(), n)
        return "已在手机上弹出通知：$title"
    }

    private companion object { const val CHANNEL = "hearth_device_notify" }
}

// ===========================================================================
// 起草与打开：短信 / 邮件 / 电话 / 网址 / 导航，内容预填，主人按发送或拨打
// ===========================================================================

@Singleton
class DraftCapability @Inject constructor(private val usage: DeviceUsageLog) : DeviceCapability {
    override val id = "draft"
    override val title = "起草与打开"
    override val description = "替你把短信、邮件、电话、网页、导航准备好并打开，内容已经填好，由你按发送或拨打"
    override val kind = "tool"
    override fun permitted(context: Context) = true

    override val actions = listOf(
        action(
            "sms", "打开短信，收件人和内容已填好（不发送，由主人按发送）", "external",
            Param("text", "string", "短信内容"),
            Param("to", "string", "手机号；给了 contact 可以不给", required = false),
            Param("contact", "string", "联系人姓名（完整号码由手机自己查，不经管家）", required = false),
        ),
        action("email", "打开邮件 App，收件人、主题、正文已填好（主人按发送）", "external", Param("to", "string", "邮箱"), Param("subject", "string", "主题"), Param("body", "string", "正文")),
        action(
            "dial", "打开拨号盘并填好号码（主人按拨打）", "external",
            Param("number", "string", "电话号码；给了 contact 可以不给", required = false),
            Param("contact", "string", "联系人姓名（完整号码由手机自己查）", required = false),
        ),
        action("url", "用浏览器打开一个普通网页（看通知、看说明书这类；缴费 / 付款页请用「打开缴费页」能力）", "external", Param("url", "string", "https 开头的网址")),
        action("navigate", "打开地图导航到某个地点", "write", Param("place", "string", "地点名称或地址")),
        action("share", "打开系统分享面板，把一段文字分享给微信等 App（主人选择联系人并发送）", "external", Param("text", "string", "要分享的文字")),
    )

    override suspend fun execute(context: Context, action: String, args: Map<String, JsonElement>): String {
        val intent = when (action) {
            "sms" -> Intent(
                Intent.ACTION_SENDTO,
                Uri.parse("smsto:${recipient(context, args.str("to"), args.str("contact"))}"),
            ).putExtra("sms_body", args.str("text").orEmpty())
            "email" -> Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).apply {
                putExtra(Intent.EXTRA_EMAIL, arrayOf(args.str("to") ?: error("缺少收件人")))
                putExtra(Intent.EXTRA_SUBJECT, args.str("subject").orEmpty())
                putExtra(Intent.EXTRA_TEXT, args.str("body").orEmpty())
            }
            "dial" -> Intent(Intent.ACTION_DIAL, Uri.parse("tel:${recipient(context, args.str("number"), args.str("contact"))}"))
            "url" -> {
                val u = args.str("url") ?: error("缺少网址")
                if (!u.startsWith("https://") && !u.startsWith("http://")) error("只能打开 http / https 网址")
                Intent(Intent.ACTION_VIEW, Uri.parse(u))
            }
            "navigate" -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(args.str("place") ?: error("缺少地点"))}"))
            "share" -> Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, args.str("text") ?: error("缺少内容")), "分享给")
            else -> return super.execute(context, action, args)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        usage.record("draft", "管家准备好了：$action")
        if (intent.resolveActivity(context.packageManager) == null && action != "share") error("手机上没有能处理的 App")
        context.startActivity(intent)
        return when (action) {
            "sms", "email", "share" -> "已打开并填好内容，等主人按发送"
            "dial" -> "已打开拨号盘，等主人按拨打"
            else -> "已打开"
        }
    }

    /**
     * 收件人：管家给了号码就用号码；只给了名字就在本机查完整号码。
     * 完整号码从不上报给管家（需求 10.1：查联系人只回后 4 位），也不出手机。
     */
    private fun recipient(context: Context, direct: String?, contact: String?): String {
        direct?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val name = contact?.trim()?.takeIf { it.isNotEmpty() } ?: error("缺少号码，也缺少联系人名字")
        if (!granted(context, Manifest.permission.READ_CONTACTS)) error("没有读通讯录的权限，请主人给号码或在权限中心打开通讯录")
        val numbers = linkedSetOf<String>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
            arrayOf("%$name%"),
            null,
        )?.use { c -> while (c.moveToNext()) c.getString(0)?.let { if (ContactMask.hasNumber(it)) numbers += it } }
        return when (numbers.size) {
            0 -> error("通讯录里没有“$name”的号码，请主人直接给号码")
            1 -> numbers.first()
            else -> error("“$name”手机里存了几个号码：${numbers.joinToString("、") { ContactMask.mask(it) }}，请主人说一下用哪个")
        }
    }
}
