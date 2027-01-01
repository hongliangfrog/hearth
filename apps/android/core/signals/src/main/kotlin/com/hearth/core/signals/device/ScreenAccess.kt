package com.hearth.core.signals.device

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.RequiresApi
import com.hearth.core.data.repository.MindRepository
import com.hearth.core.network.MediaImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonElement
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/*
 * 读屏与代操作（需求 23.4–23.6）：无障碍服务 + 手机能力 screen。
 *
 * 安全边界：
 * - 支付、银行、密码管理类 App 一律不读、不点（EXCLUDED_PACKAGES / 包名关键词）；
 * - 密码框（isPassword）永远不读、不填；
 * - 屏幕上出现“支付密码 / 确认付款 / 转账”等字样时拒绝点按和输入；
 * - 点按、输入的风险等级是 external：服务端策略先请主人确认，确认后才下发到手机执行。
 */

/** 无障碍服务本体：管家调用时读取当前窗口；屏幕记忆打开后只在白名单 App 内记录有价值的页面（见 ScreenMemory）。 */
class HearthAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    private val screenMemory: ScreenMemory by lazy {
        dagger.hilt.android.EntryPointAccessors.fromApplication(applicationContext, ScreenMemory.Access::class.java).screenMemory()
    }

    /** 屏幕记忆（FULL_SENSE U2）：只有主人打开并勾选的白名单 App 才处理，其余事件直接丢弃。 */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            e.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            e.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) return
        runCatching { screenMemory.onEvent(this, e.packageName?.toString()) }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        hideBanner()
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ---------------- 代操作提示条（需求 23.5）----------------
    // 用无障碍服务自己的覆盖层窗口（TYPE_ACCESSIBILITY_OVERLAY），不需要“悬浮窗”权限。
    // 操作期间屏幕顶部显示“管家正在操作”和“叫停”；叫停后 2 分钟内拒绝一切点按和输入。

    private var banner: android.view.View? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val autoHide = Runnable { hideBanner() }

    @Volatile private var haltedUntil = 0L

    /** 主人按了“叫停”之后一段时间内，代操作一律拒绝。 */
    fun halted(): Boolean = System.currentTimeMillis() < haltedUntil

    fun showBanner(text: String) {
        handler.post {
            handler.removeCallbacks(autoHide)
            if (banner == null) banner = buildBanner()
            (banner as? android.widget.LinearLayout)?.let { bar ->
                (bar.getChildAt(0) as? android.widget.TextView)?.text = text
            }
            handler.postDelayed(autoHide, 6_000)
        }
    }

    fun hideBanner() {
        handler.post {
            handler.removeCallbacks(autoHide)
            banner?.let { runCatching { getSystemService(android.view.WindowManager::class.java).removeView(it) } }
            banner = null
        }
    }

    private fun buildBanner(): android.view.View {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val label = android.widget.TextView(this).apply {
            text = "管家正在操作"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 14f
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val stop = android.widget.Button(this).apply {
            text = "叫停"
            isAllCaps = false
            setOnClickListener {
                haltedUntil = System.currentTimeMillis() + 120_000
                hideBanner()
            }
        }
        val bar = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(8), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#E6263238"))
                cornerRadius = dp(24).toFloat()
            }
            addView(label)
            addView(stop)
        }
        val lp = android.view.WindowManager.LayoutParams(
            android.view.WindowManager.LayoutParams.MATCH_PARENT,
            android.view.WindowManager.LayoutParams.WRAP_CONTENT,
            android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = android.view.Gravity.TOP
            x = 0
            y = dp(48)
        }
        getSystemService(android.view.WindowManager::class.java).addView(bar, lp)
        return bar
    }

    /** 当前前台 App 的包名与可见文字（带编号，编号用于点按 / 输入）。 */
    fun snapshot(): ScreenSnapshot {
        val root = rootInActiveWindow ?: error("现在读不到屏幕（可能在锁屏或系统界面）")
        val pkg = root.packageName?.toString().orEmpty()
        if (ScreenGuard.excluded(pkg)) error("出于安全，管家不读取支付、银行和密码类 App 的屏幕")
        val nodes = mutableListOf<ScreenNode>()
        walk(root) { n ->
            if (nodes.size >= MAX_NODES) return@walk
            if (n.isPassword) return@walk
            val text = (n.text ?: n.contentDescription)?.toString()?.trim().orEmpty()
            val editable = n.isEditable
            if (text.isEmpty() && !editable) return@walk
            nodes += ScreenNode(index = nodes.size, text = text.take(80), clickable = n.isClickable || clickableParent(n) != null, editable = editable)
        }
        return ScreenSnapshot(pkg, nodes)
    }

    /** 点按：target 为编号（#12）或可见文字的一部分。 */
    fun tap(target: String): String {
        val root = rootInActiveWindow ?: error("现在读不到屏幕")
        guardWrite(root)
        val node = find(root, target) ?: error("屏幕上没有找到「$target」")
        val clickable = if (node.isClickable) node else clickableParent(node) ?: error("「$target」不能点")
        if (!clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) error("点「$target」没有反应")
        return "已点了「${(node.text ?: node.contentDescription ?: target)}」"
    }

    /** 往输入框里填字：target 为编号或输入框提示文字；不填密码框。 */
    fun input(target: String, value: String): String {
        val root = rootInActiveWindow ?: error("现在读不到屏幕")
        guardWrite(root)
        val node = find(root, target, editableOnly = true) ?: error("屏幕上没有找到输入框「$target」")
        if (node.isPassword) error("管家不填写密码")
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) error("填写失败")
        return "已在「$target」里填好内容"
    }

    fun scroll(forward: Boolean): String {
        val root = rootInActiveWindow ?: error("现在读不到屏幕")
        var target: AccessibilityNodeInfo? = null
        walk(root) { n -> if (target == null && n.isScrollable) target = n }
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        if (target?.performAction(action) != true) error("这一屏不能滚动")
        return if (forward) "已向下翻" else "已向上翻"
    }

    fun global(action: Int, label: String): String {
        if (!performGlobalAction(action)) error("$label 失败")
        return "已$label"
    }

    /** 截屏（Android 11+）。返回 JPEG base64，长边 1600。 */
    @RequiresApi(Build.VERSION_CODES.R)
    suspend fun capture(): String {
        rootInActiveWindow?.packageName?.toString()?.let { if (ScreenGuard.excluded(it)) error("出于安全，管家不截支付、银行和密码类 App 的屏幕") }
        val bitmap = suspendCancellableCoroutine<Bitmap> { cont ->
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                        val soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        result.hardwareBuffer.close()
                        if (soft != null) cont.resume(soft) else cont.resumeWithException(IllegalStateException("截屏失败"))
                    }

                    override fun onFailure(errorCode: Int) {
                        cont.resumeWithException(IllegalStateException("截屏失败（$errorCode），稍后再试"))
                    }
                },
            )
        }
        val scale = 1600f / maxOf(bitmap.width, bitmap.height)
        val scaled = if (scale < 1f) Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true) else bitmap
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    // ---------------- 内部 ----------------

    private fun guardWrite(root: AccessibilityNodeInfo) {
        if (halted()) error("主人刚刚按了“叫停”，2 分钟内管家不会再操作屏幕")
        val pkg = root.packageName?.toString().orEmpty()
        if (ScreenGuard.excluded(pkg)) error("出于安全，管家不在支付、银行和密码类 App 里操作")
        var risky = false
        walk(root) { n ->
            if (!risky && n.text?.let { ScreenGuard.RISKY_TEXT.containsMatchIn(it) } == true) risky = true
        }
        if (risky) error("这一屏涉及付款或密码，需要主人亲自操作")
    }

    private fun find(root: AccessibilityNodeInfo, target: String, editableOnly: Boolean = false): AccessibilityNodeInfo? {
        val wanted = target.removePrefix("#").toIntOrNull()
        var i = 0
        var found: AccessibilityNodeInfo? = null
        walk(root) { n ->
            if (found != null || n.isPassword) return@walk
            val text = (n.text ?: n.contentDescription)?.toString()?.trim().orEmpty()
            if (text.isEmpty() && !n.isEditable) return@walk
            val hint = if (Build.VERSION.SDK_INT >= 26) n.hintText?.toString().orEmpty() else ""
            val match = when {
                wanted != null -> i == wanted
                else -> text.contains(target) || hint.contains(target)
            }
            if (match && (!editableOnly || n.isEditable)) found = n
            i++
        }
        return found
    }

    private fun clickableParent(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var p = n.parent
        var depth = 0
        while (p != null && depth < 6) {
            if (p.isClickable) return p
            p = p.parent
            depth++
        }
        return null
    }

    private fun walk(node: AccessibilityNodeInfo, visit: (AccessibilityNodeInfo) -> Unit) {
        visit(node)
        for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, visit) }
    }

    companion object {
        private const val MAX_NODES = 150

        @Volatile var instance: HearthAccessibilityService? = null
            private set

        fun enabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            val me = ComponentName(context, HearthAccessibilityService::class.java)
            return flat.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }
}

data class ScreenNode(val index: Int, val text: String, val clickable: Boolean, val editable: Boolean)

data class ScreenSnapshot(val packageName: String, val nodes: List<ScreenNode>) {
    fun render(appLabel: String): String = buildString {
        appendLine("当前屏幕：$appLabel")
        nodes.forEach { n ->
            append('#').append(n.index).append(' ')
            if (n.editable) append("[输入框] ") else if (n.clickable) append("[可点] ")
            appendLine(n.text.ifEmpty { "（空）" })
        }
    }.trimEnd()
}

/** 读屏与代操作的排除名单。 */
object ScreenGuard {
    private val EXCLUDED_PACKAGES = setOf(
        "com.eg.android.AlipayGphone",
        "com.tencent.mm.plugin.wallet",
        "com.unionpay",
        "com.chinamworld.main", // 建设银行
        "com.icbc",
        "cmb.pb", // 招商银行
        "com.android.bankabc",
        "com.chinamworld.bocmbci",
        "com.x1password.android",
        "com.agilebits.onepassword",
        "com.lastpass.lpandroid",
        "com.bitwarden.android",
        "com.google.android.apps.walletnfcrel",
    )
    private val EXCLUDED_KEYWORDS = listOf("bank", "wallet", "pay", "password", "securities", "stock", "alipay", "unionpay")

    val RISKY_TEXT = Regex("(支付密码|确认付款|立即支付|确认支付|付款码|转账|输入密码|交易密码|指纹支付)")

    fun excluded(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        if (EXCLUDED_PACKAGES.any { pkg == it || pkg.startsWith("$it.") }) return true
        val lower = pkg.lowercase()
        return EXCLUDED_KEYWORDS.any { lower.contains(it) }
    }
}

/** 手机能力 screen：读屏、截屏识别、点按、输入、翻页、返回。 */
@Singleton
class ScreenCapability @Inject constructor(
    private val usage: DeviceUsageLog,
    private val mind: MindRepository,
) : DeviceCapability {
    override val id = "screen"
    override val title = "看屏幕与代操作"
    override val description =
        "看懂你正在用的 App 屏幕（订单、行程、聊天里的安排），需要时替你点按、填写、翻页；" +
            "支付、银行、密码类 App 不读也不点，涉及付款的一屏一律交还给你"
    override val kind = "tool"
    override val specialPermission = "需要在系统设置 → 无障碍 → 已下载的应用 中开启“Hearth 管家”"

    override fun permitted(context: Context) = HearthAccessibilityService.enabled(context)

    override val actions = listOf(
        action("read", "读取当前屏幕上的文字（带编号，点按和输入时用编号）", "read"),
        action("capture", "截屏并交给视觉模型识别，返回识别结果（Android 11+）", "read", Param("note", "string", "想从这一屏得到什么", required = false)),
        action("tap", "点按屏幕上的一个元素", "external", Param("target", "string", "编号（如 #12）或可见文字")),
        action("input", "在输入框里填写文字（不填密码）", "external", Param("target", "string", "编号或输入框提示文字"), Param("text", "string", "要填的内容")),
        action("scroll", "翻页", "write", Param("direction", "string", "down 或 up", required = false)),
        action("back", "返回上一页", "write"),
        action("home", "回到桌面", "write"),
    )

    override suspend fun execute(context: Context, action: String, args: Map<String, JsonElement>): String {
        val svc = HearthAccessibilityService.instance ?: error("无障碍服务没有运行，请在系统设置里重新开启“Hearth 管家”")
        return when (action) {
            "read" -> {
                val snap = svc.snapshot()
                usage.record("screen", "管家读取屏幕：${snap.packageName}")
                snap.render(appLabel(context, snap.packageName))
            }
            "capture" -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) error("这台手机的系统版本不支持截屏，请用 read 读屏")
                usage.record("screen", "管家截屏识别")
                val data = svc.capture()
                val batch = mind.submitMedia("screenshot", args.str("note"), listOf(MediaImage(data, "image/jpeg"))).getOrThrow()
                // 识别通常 10~40 秒；最多等 60 秒，等不到就把批次号交给管家稍后查
                repeat(20) {
                    delay(3_000)
                    val b = mind.mediaBatch(batch.id).getOrNull()
                    if (b != null && b.finished) {
                        val text = b.items.firstOrNull()?.let { it.visionText ?: it.ocrText }.orEmpty()
                        return "<资料 来源=\"屏幕截图 ${batch.id}\">\n${b.summary.orEmpty()}\n${text.take(3000)}\n</资料>"
                    }
                }
                "截图已交给识别（批次 ${batch.id}），还没出结果，稍后可用 media_search 查"
            }
            "tap" -> {
                val t = args.str("target") ?: error("缺少 target")
                usage.record("screen", "管家点按：$t")
                svc.showBanner("管家正在操作：点「${t.take(12)}」")
                svc.tap(t)
            }
            "input" -> {
                val t = args.str("target") ?: error("缺少 target")
                val v = args.str("text") ?: error("缺少 text")
                usage.record("screen", "管家填写：$t")
                svc.showBanner("管家正在操作：填写「${t.take(12)}」")
                svc.input(t, v.take(500))
            }
            "scroll" -> {
                svc.showBanner("管家正在操作：翻页")
                svc.scroll(args.str("direction") != "up")
            }
            "back" -> svc.global(AccessibilityService.GLOBAL_ACTION_BACK, "返回")
            "home" -> svc.global(AccessibilityService.GLOBAL_ACTION_HOME, "回到桌面")
            else -> super.execute(context, action, args)
        }
    }

    private fun appLabel(context: Context, pkg: String): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)
}
