package com.hearth.core.signals.device

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import com.hearth.core.data.knowledge.Chunk
import com.hearth.core.data.knowledge.LocalKnowledge
import com.hearth.core.data.ondevice.OnDevicePrefs
import com.hearth.core.data.ondevice.OnDeviceSettings
import com.hearth.core.data.security.TokenCipher
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/*
 * 屏幕记忆 L1（docs/shengji/FULL_SENSE_BUTLER_UPGRADE.md U2，TODO S1-1～S1-9）。
 *
 * 只在主人勾选的白名单 App 里、页面停留 ≥ 1.5 秒后读一次无障碍文字树（几乎零成本，文字准确）：
 *   - 硬排除优先：支付 / 银行 / 证券 / 密码类 App 勾了也不采（ScreenGuard）；
 *   - 密码框不读；整页出现支付密码 / 转账等字样整页丢弃；验证码打码；
 *   - 同一页文字没变不重复存；每个 App 每分钟最多 2 次；
 *   - 规则价值打分：有金额、日期、单号、截止类关键词才存内容，其余什么都不留；
 *   - 原图默认不留（D-S2）；主人打开开关后加密存 App 私有目录，按天数自动删除。
 * 存进 LocalKnowledge（source=screen），端侧管家检索时能查到，并标「屏幕记忆·App 名」出处。
 */
@Singleton
class ScreenMemory @Inject constructor(
    @ApplicationContext private val context: Context,
    prefs: OnDevicePrefs,
    private val knowledge: LocalKnowledge,
    private val cipher: TokenCipher,
    private val ingestor: com.hearth.core.data.brain.Ingestor,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val settings = prefs.settings.stateIn(scope, SharingStarted.Eagerly, OnDeviceSettings())
    private var pending: Job? = null
    private val lastHash = HashMap<String, String>()
    private val recent = HashMap<String, ArrayDeque<Long>>()
    @Volatile var lastStored: String? = null
        private set

    /** 无障碍事件入口（主线程）：只做过滤与防抖，真正读屏在 1.5 秒后。 */
    fun onEvent(service: AccessibilityService, pkg: String?) {
        val s = settings.value
        if (pkg.isNullOrEmpty() || pkg == context.packageName) return
        if (!s.screenActive() || pkg !in s.screenWhitelist || ScreenGuard.excluded(pkg)) return
        pending?.cancel()
        pending = scope.launch {
            delay(SETTLE_MS)
            runCatching { capture(service, pkg, s) }
        }
    }

    private suspend fun capture(service: AccessibilityService, pkg: String, s: OnDeviceSettings) {
        val root = service.rootInActiveWindow ?: return
        if (root.packageName?.toString() != pkg) return
        val lines = ArrayList<String>()
        var secret = false
        walk(root) { n ->
            if (n.isPassword) { secret = true; return@walk }
            val t = (n.text ?: n.contentDescription)?.toString()?.trim().orEmpty()
            if (t.isNotEmpty() && t.length < 400 && (lines.isEmpty() || lines.last() != t)) lines += t
        }
        if (lines.isEmpty()) return
        val raw = lines.joinToString("\n")
        if (ScreenGuard.RISKY_TEXT.containsMatchIn(raw)) return
        val text = ValueScorer.mask(raw).take(MAX_CHARS)
        val hash = sha1(text)
        synchronized(lastHash) {
            if (lastHash[pkg] == hash) return
            lastHash[pkg] = hash
        }
        val now = System.currentTimeMillis()
        synchronized(recent) {
            val q = recent.getOrPut(pkg) { ArrayDeque() }
            while (q.isNotEmpty() && now - q.first() > 60_000) q.removeFirst()
            if (q.size >= PER_MINUTE) return
            q.addLast(now)
        }
        val score = ValueScorer.score(text)
        if (score < ValueScorer.THRESHOLD) return
        val label = appLabel(pkg)
        val chunk = Chunk(
            id = "screen:${UUID.randomUUID()}",
            source = "screen",
            title = label,
            date = LocalDate.now().toString(),
            sensitivity = if (secret) "private" else "private",
            text = text,
            createdAt = now,
        )
        if (knowledge.put(chunk, hash)) {
            lastStored = "$label · ${text.lineSequence().firstOrNull().orEmpty().take(30)}"
            knowledge.refreshStats()
            // 屏幕里的缴费、取件、预约也进事务（只抽取，不重复存时间线）
            runCatching { ingestor.ingest(com.hearth.core.data.brain.RawItem("screen", label, text, now, "屏幕记忆·$label"), timeline = false) }
            if (s.keepRawImages) saveRaw(service, chunk.id)
            pruneRaw(s.rawRetentionDays)
        }
    }

    private fun saveRaw(service: AccessibilityService, id: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        service.takeScreenshot(Display.DEFAULT_DISPLAY, context.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                scope.launch(Dispatchers.IO) {
                    runCatching {
                        val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace) ?: return@runCatching
                        val bmp = hw.copy(Bitmap.Config.ARGB_8888, false)
                        result.hardwareBuffer.close()
                        val scale = 1080f / maxOf(bmp.width, bmp.height)
                        val small = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
                        val out = ByteArrayOutputStream()
                        small.compress(Bitmap.CompressFormat.JPEG, 70, out)
                        val enc = cipher.encrypt(android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP))
                        File(rawDir(), id.removePrefix("screen:") + ".enc").writeText(enc)
                    }
                }
            }

            override fun onFailure(errorCode: Int) = Unit // FLAG_SECURE 页面系统直接拒绝，正好
        })
    }

    private fun rawDir() = File(context.filesDir, "screen-raw").apply { mkdirs() }

    fun pruneRaw(days: Int) {
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        rawDir().listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
    }

    fun deleteAllRaw() {
        rawDir().listFiles()?.forEach { it.delete() }
    }

    fun rawCount(): Int = rawDir().listFiles()?.size ?: 0

    private fun appLabel(pkg: String): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    private fun walk(node: AccessibilityNodeInfo, depth: Int = 0, visit: (AccessibilityNodeInfo) -> Unit) {
        if (depth > 40) return
        visit(node)
        for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, depth + 1, visit) }
    }

    private fun sha1(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Access {
        fun screenMemory(): ScreenMemory
    }

    companion object {
        private const val SETTLE_MS = 1_500L
        private const val PER_MINUTE = 2
        private const val MAX_CHARS = 1_500
    }
}

/** 规则价值打分与打码（纯函数，可单测）。 */
object ValueScorer {
    const val THRESHOLD = 2

    private val MONEY = Regex("(¥|￥|元|RMB)\\s?\\d|\\d+(\\.\\d{1,2})?\\s?元")
    private val DATE = Regex("\\d{1,2}月\\d{1,2}[日号]|20\\d{2}[-/.年]\\d{1,2}|\\d{1,2}:\\d{2}|周[一二三四五六日天]|明天|后天|今天")
    private val ORDER = Regex("(订单|运单|单号|快递|取件码|物流|编号)[：: ]?\\s?[A-Za-z0-9-]{4,}")
    private val DEADLINE = Regex("截止|到期|逾期|缴费|还款|预约|挂号|取件|派送|签收|开学|考试|作业|通知|会议|报名|退款|退货|发货|待支付|待收货")
    private val PHONE = Regex("1[3-9]\\d{9}")
    private val ADDRESS = Regex("(省|市|区|县|路|街|号楼|单元|小区)")
    private val CODE = Regex("(验证码|校验码|动态码|code)[^\\d]{0,6}(\\d{4,8})", RegexOption.IGNORE_CASE)
    private val CARD = Regex("\\b\\d{15,19}\\b")
    private val ID = Regex("\\b\\d{17}[0-9Xx]\\b")

    fun score(text: String): Int {
        var s = 0
        if (MONEY.containsMatchIn(text)) s += 1
        if (DATE.containsMatchIn(text)) s += 1
        if (ORDER.containsMatchIn(text)) s += 2
        s += DEADLINE.findAll(text).take(2).count()
        if (PHONE.containsMatchIn(text)) s += 1
        if (ADDRESS.findAll(text).count() >= 2) s += 1
        return s
    }

    fun mask(text: String): String = text
        .replace(CODE) { m -> m.value.replace(m.groupValues[2], "******") }
        .replace(ID) { "<身份证号>" }
        .replace(CARD) { m -> "<卡号尾号${m.value.takeLast(4)}>" }
}
