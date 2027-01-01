package com.hearth.core.signals.device

import android.Manifest
import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 权限中心（需求 23.1–23.3）：Hearth 能申请的全部权限目录、当前状态、一键申请。
 *
 * - 运行时权限：分组交给系统弹框（RequestMultiplePermissions）。后台定位必须在前台定位已授予之后
 *   单独申请（Android 11+ 的系统要求），所以“一键授予”分两轮：先 [runtimeBatch]，再 [backgroundBatch]。
 * - 特殊授权（通知使用权、使用情况、无障碍、悬浮窗、所有文件、勿扰、修改系统设置、精确闹钟、电池白名单）
 *   只能跳到系统设置页由主人打开；回到 App 时页面重新调用 [status] 复查。
 * - [adbScript]：用电脑一次授完全部（不想逐个点的时候）。
 */
@Singleton
class PermissionCenter @Inject constructor(@ApplicationContext private val context: Context) {

    enum class Kind { Runtime, Background, Special }

    data class Entry(
        val id: String,
        val title: String,
        /** 开了之后管家能做什么 */
        val why: String,
        val kind: Kind,
        /** 运行时权限名（Special 为空） */
        val permissions: List<String> = emptyList(),
        val granted: Boolean,
    )

    private class Group(val id: String, val title: String, val why: String, val permissions: List<String>)

    private class Special(val id: String, val title: String, val why: String, val check: () -> Boolean, val intent: () -> Intent)

    private val pkg: String get() = context.packageName
    private fun pkgUri(): Uri = Uri.parse("package:$pkg")
    private fun has(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

    /** 运行时权限分组（已按系统版本过滤，空组不出现）。 */
    private val groups: List<Group> by lazy {
        val sdk = Build.VERSION.SDK_INT
        listOf(
            Group("notifications", "通知", "准时提醒、主动告诉你它发现的事", if (sdk >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()),
            Group("sms", "短信", "自动识别账单、快递、行程、学校通知；验证码不交给管家", listOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS)),
            Group("calendar", "日历", "看到你的日程、替你加日程、发现冲突", listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)),
            Group("contacts", "通讯录", "按名字找到电话，替你准备好要打的电话", listOf(Manifest.permission.READ_CONTACTS)),
            Group("calllog", "通话记录与电话状态", "知道该回谁的电话、上次联系是什么时候", listOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_PHONE_STATE)),
            Group("location", "位置", "到家离家、出门提醒、附近的事", listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)),
            Group(
                "photos", "照片与视频", "截图自动收录、多张图片一起识别",
                if (sdk >= 33) listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO) else listOf(Manifest.permission.READ_EXTERNAL_STORAGE),
            ),
            Group("camera", "相机", "拍票据、作业、体检报告直接交给管家", listOf(Manifest.permission.CAMERA)),
            Group("microphone", "麦克风", "语音和管家对话", listOf(Manifest.permission.RECORD_AUDIO)),
            Group("activity", "身体活动", "步数与运动，用于健康目标", if (sdk >= 29) listOf(Manifest.permission.ACTIVITY_RECOGNITION) else emptyList()),
            Group(
                "nearby", "附近设备", "识别家里的 Wi-Fi 和蓝牙设备，判断到家",
                buildList {
                    if (sdk >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
                    if (sdk >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
                },
            ),
        ).filter { it.permissions.isNotEmpty() }
    }

    private val background: Group? by lazy {
        if (Build.VERSION.SDK_INT >= 29) {
            Group("background_location", "始终允许定位", "App 不在前台时也能判断到家离家（只给类别，不记轨迹）", listOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
        } else {
            null
        }
    }

    private val specials: List<Special> by lazy {
        val sdk = Build.VERSION.SDK_INT
        buildList {
            add(
                Special(
                    "notification_listener", "通知使用权", "读到各 App 的通知（快递、账单、群消息里的安排）",
                    { NotificationManagerCompat.getEnabledListenerPackages(context).contains(pkg) },
                    { Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) },
                ),
            )
            add(
                Special(
                    "accessibility", "无障碍（看屏幕与代操作）", "看懂你正在用的 App，替你点按、填写；支付和银行类 App 除外",
                    { HearthAccessibilityService.enabled(context) },
                    { Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS) },
                ),
            )
            add(
                Special(
                    "usage_stats", "使用情况访问", "统计各 App 用了多久，用于屏幕时间和作息",
                    { usageAllowed() },
                    { Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS) },
                ),
            )
            add(
                Special(
                    "battery", "不限制后台", "管家值班不被系统杀掉，提醒准时",
                    { context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(pkg) },
                    { Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri()) },
                ),
            )
            if (sdk >= 31) {
                add(
                    Special(
                        "exact_alarm", "准时闹钟", "提醒精确到分钟",
                        { context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms() },
                        { Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkgUri()) },
                    ),
                )
            }
            add(
                Special(
                    "overlay", "悬浮窗", "在其他 App 上方显示管家的提示（代操作时的“叫停”条用无障碍自带的窗口，不依赖它）",
                    { Settings.canDrawOverlays(context) },
                    { Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri()) },
                ),
            )
            if (sdk >= 30) {
                add(
                    Special(
                        "all_files", "所有文件", "读取下载目录里的账单 PDF、合同、成绩单",
                        { Environment.isExternalStorageManager() },
                        { Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkgUri()) },
                    ),
                )
            }
            add(
                Special(
                    "dnd", "勿扰模式", "开会、睡觉时替你开关勿扰",
                    { context.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted },
                    { Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS) },
                ),
            )
            add(
                Special(
                    "write_settings", "修改系统设置", "调亮度、铃声等",
                    { Settings.System.canWrite(context) },
                    { Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, pkgUri()) },
                ),
            )
        }
    }

    private fun usageAllowed(): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java)
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), pkg)
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), pkg)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /** 当前全部权限的状态：运行时 → 后台定位 → 特殊授权。 */
    fun status(): List<Entry> = buildList {
        groups.forEach { g -> add(Entry(g.id, g.title, g.why, Kind.Runtime, g.permissions, g.permissions.all(::has))) }
        background?.let { g -> add(Entry(g.id, g.title, g.why, Kind.Background, g.permissions, g.permissions.all(::has))) }
        specials.forEach { s -> add(Entry(s.id, s.title, s.why, Kind.Special, granted = runCatching(s.check).getOrDefault(false))) }
    }

    /** 第一轮：所有还没授予的运行时权限，一次交给系统弹框。 */
    fun runtimeBatch(): Array<String> = groups.flatMap { it.permissions }.filterNot(::has).distinct().toTypedArray()

    /** 第二轮：后台定位（前台定位已授予才申请，否则系统会直接拒绝）。 */
    fun backgroundBatch(): Array<String> {
        val bg = background ?: return emptyArray()
        if (!has(Manifest.permission.ACCESS_COARSE_LOCATION)) return emptyArray()
        return bg.permissions.filterNot(::has).toTypedArray()
    }

    /** 还没打开的特殊授权，按顺序逐个跳转。 */
    fun pendingSpecial(): List<Entry> = status().filter { it.kind == Kind.Special && !it.granted }

    /** 某项特殊授权的系统设置页；系统没有这个页面时退回到应用详情页。 */
    fun intentFor(id: String): Intent {
        val special = specials.firstOrNull { it.id == id }
        val intent = special?.intent?.invoke() ?: appDetails()
        val resolved = intent.resolveActivity(context.packageManager) != null
        return (if (resolved) intent else appDetails()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun appDetails(): Intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun grantedCount(): Pair<Int, Int> = status().let { all -> all.count { it.granted } to all.size }

    /**
     * 用电脑一次授完全部：手机连上电脑、打开 USB 调试后执行这段脚本。
     * 运行时权限用 pm grant，特殊授权用 appops / settings。
     */
    fun adbScript(): String = buildString {
        appendLine("# Hearth 全部权限一键授予（在电脑上执行，手机需开启 USB 调试）")
        (groups.flatMap { it.permissions } + (background?.permissions ?: emptyList())).distinct().forEach {
            appendLine("adb shell pm grant $pkg $it")
        }
        appendLine("adb shell appops set $pkg GET_USAGE_STATS allow")
        appendLine("adb shell appops set $pkg SYSTEM_ALERT_WINDOW allow")
        appendLine("adb shell appops set $pkg MANAGE_EXTERNAL_STORAGE allow")
        appendLine("adb shell appops set $pkg WRITE_SETTINGS allow")
        appendLine("adb shell appops set $pkg SCHEDULE_EXACT_ALARM allow")
        appendLine("adb shell cmd notification allow_listener $pkg/com.hearth.core.signals.HearthNotificationListener")
        appendLine("adb shell cmd notification allow_dnd $pkg")
        appendLine("adb shell dumpsys deviceidle whitelist +$pkg")
        appendLine("# 下面两行会覆盖已开启的其它无障碍服务；如果你在用别的无障碍 App，请改为在手机设置里手动开启")
        appendLine("adb shell settings put secure enabled_accessibility_services $pkg/com.hearth.core.signals.device.HearthAccessibilityService")
        append("adb shell settings put secure accessibility_enabled 1")
    }
}
