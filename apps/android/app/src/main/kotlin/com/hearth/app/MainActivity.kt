package com.hearth.app

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.compose.rememberNavController
import com.hearth.app.lock.AppLock
import com.hearth.app.lock.LockScreen
import com.hearth.app.reminder.LocalAlarms
import com.hearth.app.ui.HearthMainApp
import com.hearth.app.widget.ButlerWidget
import com.hearth.app.work.BackgroundWork
import com.hearth.core.data.prefs.AppPreferences
import com.hearth.core.data.prefs.LocalPreferences
import com.hearth.core.data.prefs.ThemePreference
import com.hearth.core.data.repository.AuthRepository
import com.hearth.core.data.session.SessionState
import com.hearth.core.data.session.SessionStore
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.ThemeMode
import com.hearth.core.ui.HomeSection
import com.hearth.core.ui.LocalSessionUi
import com.hearth.core.ui.SessionUi
import com.hearth.feature.onboarding.PairingRoute
import com.hearth.feature.reminders.RemindersDestination
import com.hearth.feature.settings.SettingsDestination
import com.hearth.feature.today.TodayDestination
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 单 Activity。根据会话状态显示配对页或主界面；应用锁覆盖在最上层。
 * 继承 FragmentActivity 是 BiometricPrompt 的要求。
 */
@AndroidEntryPoint
class MainActivity : FragmentActivity() {
    @Inject lateinit var session: SessionStore
    @Inject lateinit var evalRunner: com.hearth.app.brain.EvalRunner
    @Inject lateinit var onDevicePrefs: com.hearth.core.data.ondevice.OnDevicePrefs
    @Inject lateinit var prefs: AppPreferences
    @Inject lateinit var auth: AuthRepository
    @Inject lateinit var homeSections: Set<@JvmSuppressWildcards HomeSection>
    @Inject lateinit var senses: com.hearth.core.signals.device.DeviceSenses
    @Inject lateinit var butler: com.hearth.core.data.repository.ButlerRepository
    @Inject lateinit var debugRecords: com.hearth.core.data.brain.LocalRecords
    @Inject lateinit var debugKnowledge: com.hearth.core.data.knowledge.LocalKnowledge
    @Inject lateinit var debugJobs: com.hearth.core.data.brain.BrainJobs
    @Inject lateinit var debugChats: com.hearth.core.data.agent.LocalChatStore

    private var latestPrefs = LocalPreferences()

    /** 配对深链 hearth://pair?url=...&token=...（冷启动与 onNewIntent 都会更新） */
    private val pairingLink = mutableStateOf<Uri?>(null)

    /** 从其他 App 分享过来的文字，登录后弹出“交给管家” */
    private val sharedText = mutableStateOf<String?>(null)

    /** 分享过来的图片（票据、截图、作业） */
    private val sharedImage = mutableStateOf<Uri?>(null)

    /** 一次分享过来的多张图片（相册多选） */
    private val sharedImages = mutableStateOf<List<Uri>>(emptyList())

    /** 从系统助手入口进来，等待进入语音对话 */
    private val voiceRequested = mutableStateOf(false)

    /** 仅调试包：adb 启动时带 --es debug_chat "文字"，打开新对话并把文字填进输入框（adb 打不出中文，真机自测用）。 */
    private val debugChat = mutableStateOf<String?>(null)

    /** 点智能体的通知进来：打开它的会话（智能体团队） */
    private val openConversation = mutableStateOf<String?>(null)
    private val appLock = AppLock(enabled = { latestPrefs.appLock })

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ProcessLifecycleOwner.get().lifecycle.addObserver(appLock)

        var ready = false
        splash.setKeepOnScreenCondition { !ready }

        // 隐藏预览：FLAG_SECURE 禁止截屏，最近任务中不显示内容
        lifecycleScope.launch {
            prefs.preferences.collect { p ->
                val lockTurnedOff = latestPrefs.appLock && !p.appLock
                latestPrefs = p
                if (lockTurnedOff) appLock.onDisabled()
                if (p.hidePreviews) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }

        // 登录后：请求通知权限、立即同步一次、刷新成员信息
        lifecycleScope.launch {
            session.state.map { it is SessionState.SignedIn }.distinctUntilChanged().collect { signedIn ->
                if (signedIn) {
                    requestNotificationPermission()
                    // 退出登录会取消周期任务，重新登录后恢复
                    BackgroundWork.schedule(this@MainActivity)
                    BackgroundWork.syncNow(this@MainActivity)
                    auth.refreshMe()
                }
            }
        }

        // App 在前台时：每 5 秒看一下管家有没有要手机做的事（日历、笔记等），让它等得到结果
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
                if (session.current() == null) return@repeatOnLifecycle
                runCatching { senses.syncManifest() }
                while (true) {
                    runCatching { senses.runCommands() }
                    kotlinx.coroutines.delay(5_000)
                }
            }
        }

        val startDestination = intent?.getStringExtra(EXTRA_DESTINATION)
        openConversation.value = intent?.getStringExtra(EXTRA_OPEN_CONVERSATION) ?: if (BuildConfig.DEBUG) intent?.getStringExtra("debug_open") else null
        if (BuildConfig.DEBUG) debugChat.value = intent?.getStringExtra("debug_chat")
        if (BuildConfig.DEBUG && intent?.hasExtra("debug_eval") == true) runDebugEval()
        if (BuildConfig.DEBUG) intent?.let(::applyDebugSettings)
        pairingLink.value = intent?.pairingUri()
        sharedText.value = intent?.sharedText()
        sharedImage.value = intent?.sharedImage()
        sharedImages.value = intent?.sharedImages().orEmpty()
        // 桌面小组件 / 快捷磁贴：直接打开“交给管家”
        if (intent?.getBooleanExtra(EXTRA_QUICK_CAPTURE, false) == true) sharedText.value = ""
        if (intent?.getBooleanExtra(EXTRA_VOICE, false) == true) voiceRequested.value = true
        reportOpened(intent)

        setContent {
            val state by session.state.collectAsStateWithLifecycle(SessionState.Loading)
            val local by prefs.preferences.collectAsStateWithLifecycle(LocalPreferences())
            val locked by appLock.locked.collectAsStateWithLifecycle()
            if (state !is SessionState.Loading) ready = true

            HearthTheme(
                themeMode = when (local.theme) {
                    ThemePreference.System -> ThemeMode.System
                    ThemePreference.Light -> ThemeMode.Light
                    ThemePreference.Dark -> ThemeMode.Dark
                },
                dynamicColor = local.dynamicColor,
            ) {
                when (val s = state) {
                    SessionState.Loading -> Unit
                    SessionState.SignedOut -> {
                        // 配对深链 hearth://pair 优先：点这条链接的人就是来配对的，不能被访客首页吞掉
                        //（换服务器地址重新配对时，这是唯一入口）。
                        val link = pairingLink.value
                        if (link != null) {
                            PairingRoute(
                                deepLinkUrl = link.getQueryParameter("url"),
                                deepLinkToken = link.getQueryParameter("token"),
                                onPaired = { pairingLink.value = null },
                                onSkipToGuest = { lifecycleScope.launch { prefs.setGuestMode(true) } },
                            )
                        } else if (local.guestMode) {
                            // 访客模式（docs/ANDROID.md「打开即用」）：未配对也能用，对话直接走内置千问。
                            // 配对随时可以从「设置 → 连接家里的主机」进入。
                            val nav = rememberNavController()
                            openConversation.value?.let { id ->
                                LaunchedEffect(id) {
                                    nav.navigate(com.hearth.feature.chat.ConversationDestination(conversationId = id))
                                    openConversation.value = null
                                }
                            }
                            CompositionLocalProvider(
                                LocalSessionUi provides SessionUi(
                                    memberName = "你",
                                    isAdmin = false,
                                    householdName = "未连接",
                                    timezone = java.util.TimeZone.getDefault().id,
                                    serverUrl = "",
                                ),
                            ) {
                                HearthMainApp(
                                    nav = nav,
                                    homeSections = homeSections,
                                    guest = true,
                                    onSignedOut = {},
                                    onOpenPairing = {
                                        lifecycleScope.launch { prefs.setGuestMode(false) }
                                    },
                                    sharedText = sharedText.value,
                                    onSharedConsumed = { sharedText.value = null },
                                    sharedImage = sharedImage.value,
                                    onSharedImageConsumed = { sharedImage.value = null },
                                    sharedImages = sharedImages.value,
                                    onSharedImagesConsumed = { sharedImages.value = emptyList() },
                                    voiceRequested = voiceRequested.value,
                                    onVoiceConsumed = { voiceRequested.value = false },
                                )
                            }
                        } else {
                            PairingRoute(
                                deepLinkUrl = null,
                                deepLinkToken = null,
                                onPaired = {},
                                onSkipToGuest = { lifecycleScope.launch { prefs.setGuestMode(true) } },
                            )
                        }
                    }
                    is SessionState.SignedIn -> {
                        val nav = rememberNavController()
                        val ui = remember(s.session) {
                            SessionUi(
                                memberName = s.session.member.name,
                                isAdmin = s.session.member.isAdmin,
                                householdName = s.session.household.name,
                                timezone = s.session.household.timezone,
                                serverUrl = s.session.baseUrl,
                            )
                        }
                        LaunchedEffect(startDestination) {
                            when (startDestination) {
                                DEST_REMINDERS -> nav.navigate(RemindersDestination)
                                DEST_TODAY -> nav.navigate(TodayDestination) { launchSingleTop = true }
                                // 升档提议点完按钮，通知里那句「已改成 X」想细看就进设置（里面有「放手档位」）
                                DEST_SETTINGS -> nav.navigate(SettingsDestination) { launchSingleTop = true }
                            }
                        }
                        debugChat.value?.let { text ->
                            LaunchedEffect(text) {
                                nav.navigate(com.hearth.feature.chat.ConversationDestination(prefill = text))
                                debugChat.value = null
                            }
                        }
                        openConversation.value?.let { id ->
                            LaunchedEffect(id) {
                                nav.navigate(com.hearth.feature.chat.ConversationDestination(conversationId = id))
                                openConversation.value = null
                            }
                        }
                        CompositionLocalProvider(LocalSessionUi provides ui) {
                            HearthMainApp(
                                nav = nav,
                                homeSections = homeSections,
                                onSignedOut = {
                                    ButlerWidget.clear(this@MainActivity)
                                    LocalAlarms.cancelAll(this@MainActivity)
                                    BackgroundWork.cancelAll(this@MainActivity)
                                },
                                sharedText = sharedText.value,
                                onSharedConsumed = { sharedText.value = null },
                                sharedImage = sharedImage.value,
                                onSharedImageConsumed = { sharedImage.value = null },
                                sharedImages = sharedImages.value,
                                onSharedImagesConsumed = { sharedImages.value = emptyList() },
                                voiceRequested = voiceRequested.value,
                                onVoiceConsumed = { voiceRequested.value = false },
                            )
                        }
                    }
                }
                if (locked && state is SessionState.SignedIn) {
                    LockScreen(onUnlock = {
                        appLock.prompt(this@MainActivity, getString(R.string.unlock_title), getString(R.string.unlock_subtitle))
                    })
                }
            }
        }
    }

    /** 仅调试包：adb 启动时带 --es debug_eval 1，跑 外部文件目录/eval/in.jsonl 里的场景（scripts/oda/run_eval.py）。 */
    private fun runDebugEval() {
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val r = runCatching { evalRunner.run() }.getOrElse { "eval 失败：${it.message}" }
            android.util.Log.i("ODA", r)
        }
    }

    /**
     * 仅调试包：--es debug_cleanup dry|run，清掉自动化测试留下的数据（标题带「测试」的档案、事项、提醒，
     * 以及 --es debug_cleanup_since 毫秒时间之后、标题命中 --es debug_cleanup_extra（| 分隔）的条目）。dry 只列不删。
     * chatdry|chatrun：只动私聊、群聊里的消息（since 之后、内容命中 extra 的），档案、事项、提醒都不碰。
     */
    private fun debugCleanup(i: Intent) {
        val mode = i.getStringExtra("debug_cleanup") ?: return
        val since = i.getStringExtra("debug_cleanup_since")?.toLongOrNull() ?: Long.MAX_VALUE
        val extra = i.getStringExtra("debug_cleanup_extra").orEmpty().split('|').filter { it.isNotBlank() }
        fun hit(title: String, created: Long) = title.contains("测试") || (created >= since && extra.any { title.contains(it) })
        val chatOnly = mode.startsWith("chat")
        val del = mode == "run" || mode == "chatrun"
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            if (!chatOnly) {
                // txn：走查记的账，模型常把「测试加油」记成商户「加油」，只能靠 since + extra 命中；
                // review：改系统日期验证月度回顾时生成的「每月复盘 YYYY-MM」，不清掉会挡住真正的月复盘
                for (kind in listOf("fact", "matter", "txn", "review")) for (r in debugRecords.list(kind, null, 500)) if (hit(r.title, r.createdAt)) {
                    android.util.Log.i("ODA-CLEAN", "$mode $kind ${r.title}")
                    if (mode == "run") {
                        r.s("reminderId")?.let { debugKnowledge.deleteReminder(it) }
                        debugRecords.delete(r.id)
                    }
                }
                for (r in debugKnowledge.reminders()) if (hit(r.title, r.createdAt)) {
                    android.util.Log.i("ODA-CLEAN", "$mode reminder ${r.title}")
                    if (mode == "run") debugKnowledge.deleteReminder(r.id)
                }
                // 评测注入的假短信（正文带 [eval-…]）
                if (mode == "run") android.util.Log.i("ODA-CLEAN", "run chunk eval ${debugKnowledge.deleteContaining("[eval-")}")
            }
            // 私聊、群聊里的消息：只认 since 之后、内容命中 extra 的（不按「测试」二字删：主人自己的对话里也常有）
            if (since != Long.MAX_VALUE && extra.isNotEmpty()) {
                val n = debugChats.deleteMessagesSince(java.time.Instant.ofEpochMilli(since).toString()) { m ->
                    val hitMsg = extra.any { m.content.contains(it) }
                    if (hitMsg) android.util.Log.i("ODA-CLEAN", "$mode chat ${m.convId} ${m.createdAt} ${m.role} ${m.content.take(40).replace('\n', ' ')}")
                    hitMsg && del
                }
                android.util.Log.i("ODA-CLEAN", "$mode chat deleted $n")
            }
            android.util.Log.i("ODA-CLEAN", "done $mode")
        }
    }

    /** 仅调试包：--es debug_brain device|cloud|home，真机自动化测试时切换大脑。 */
    private fun applyDebugSettings(i: Intent) {
        debugCleanup(i)
        // 仅调试包（系统收敛 J1 走查）：--es debug_pair '<地址>|<令牌>' 配对家里的 Hearth（不改大脑）；
        // --es debug_job homeSync 立刻跑一次后台任务，结果写 logcat（tag ODA-JOB）。令牌不进日志。
        i.getStringExtra("debug_pair")?.split('|', limit = 2)?.takeIf { it.size == 2 }?.let { (u, t) ->
            lifecycleScope.launch { val r = auth.pair(u, t); android.util.Log.i("ODA-JOB", "pair " + if (r.isSuccess) "ok" else "failed: ${r.exceptionOrNull()?.message} / ${r.exceptionOrNull()?.cause}") }
        }
        i.getStringExtra("debug_job")?.let { job ->
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val r = runCatching { debugJobs.run(job) }.getOrElse { "失败：${it.message}" }
                android.util.Log.i("ODA-JOB", "$job: $r")
            }
        }
        val b = i.getStringExtra("debug_brain") ?: return
        if (b !in com.hearth.core.data.ondevice.BRAINS) return
        lifecycleScope.launch { onDevicePrefs.setBrain(b) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pairingLink.value = intent.pairingUri()
        if (BuildConfig.DEBUG) intent.getStringExtra("debug_chat")?.let { debugChat.value = it }
        (intent.getStringExtra(EXTRA_OPEN_CONVERSATION) ?: if (BuildConfig.DEBUG) intent.getStringExtra("debug_open") else null)?.let { openConversation.value = it }
        if (BuildConfig.DEBUG && intent.hasExtra("debug_eval")) runDebugEval()
        if (BuildConfig.DEBUG) applyDebugSettings(intent)
        intent.sharedText()?.let { sharedText.value = it }
        intent.sharedImage()?.let { sharedImage.value = it }
        intent.sharedImages().takeIf { it.isNotEmpty() }?.let { sharedImages.value = it }
        if (intent.getBooleanExtra(EXTRA_QUICK_CAPTURE, false)) sharedText.value = ""
        if (intent.getBooleanExtra(EXTRA_VOICE, false)) voiceRequested.value = true
        reportOpened(intent)
    }

    /** 从管家推送点进来：上报“被点开”（docs/LEAP.md L4.2）。只报一次。 */
    private fun reportOpened(intent: Intent?) {
        val id = intent?.getStringExtra(com.hearth.app.notify.Notifications.EXTRA_OPENED_OUTBOX) ?: return
        intent.removeExtra(com.hearth.app.notify.Notifications.EXTRA_OPENED_OUTBOX)
        lifecycleScope.launch {
            butler.reportSignals(listOf(com.hearth.core.network.FeedbackSignal("outbox", id, "opened")))
        }
    }

    private fun Intent.pairingUri(): Uri? = data?.takeIf { it.scheme == "hearth" && it.host == "pair" }

    private fun Intent.sharedImage(): Uri? {
        if (action != Intent.ACTION_SEND || type?.startsWith("image/") != true) return null
        return if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") getParcelableExtra(Intent.EXTRA_STREAM)
    }

    /** 多张图片：SEND_MULTIPLE 的 EXTRA_STREAM 列表。只有一张时也走多图管线（统一识别 + 分析）。 */
    private fun Intent.sharedImages(): List<Uri> {
        if (action != Intent.ACTION_SEND_MULTIPLE || type?.startsWith("image/") != true) return emptyList()
        val list: List<Uri>? = if (Build.VERSION.SDK_INT >= 33) getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") getParcelableArrayListExtra(Intent.EXTRA_STREAM)
        return list.orEmpty().distinct()
    }

    /** 分享的文字：标题（例如网页标题）与正文合并。 */
    private fun Intent.sharedText(): String? {
        if (action != Intent.ACTION_SEND || type?.startsWith("text/") != true) return null
        val text = getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
        val subject = getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()
        return listOf(subject, text).filter { it.isNotBlank() }.distinct().joinToString("\n").takeIf { it.isNotBlank() }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    companion object {
        const val EXTRA_DESTINATION = "destination"

        /** 打开某个会话（智能体的通知点进来） */
        const val EXTRA_OPEN_CONVERSATION = "open_conversation"
        const val DEST_TODAY = "today"
        const val DEST_REMINDERS = "reminders"

        /** 设置页：放手档位升档后的「已改成 X」通知点进来落在这里 */
        const val DEST_SETTINGS = "settings"

        /** 桌面小组件与快捷磁贴：打开后直接弹出“交给管家” */
        const val EXTRA_QUICK_CAPTURE = "quick_capture"

        /** 系统助手入口：直接进入语音对话 */
        const val EXTRA_VOICE = "voice"
    }
}
