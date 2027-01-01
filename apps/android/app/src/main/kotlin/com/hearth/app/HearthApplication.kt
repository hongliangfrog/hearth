package com.hearth.app

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.hearth.app.notify.Notifications
import com.hearth.app.notify.OutboxPuller
import com.hearth.core.data.stream.StreamEvent
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.withContext
import com.hearth.app.reminder.AlarmSync
import com.hearth.app.work.BackgroundWork
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.hearth.app.service.ButlerDutyService
import com.hearth.core.data.prefs.AppPreferences
import com.hearth.core.data.stream.HearthStream
import com.hearth.core.signals.PresenceMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class HearthApplication : Application(), Configuration.Provider {
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var alarmSync: AlarmSync
    @Inject lateinit var presence: PresenceMonitor
    @Inject lateinit var prefs: AppPreferences
    @Inject lateinit var stream: HearthStream
    @Inject lateinit var outboxPuller: OutboxPuller
    @Inject lateinit var modelPacks: com.hearth.core.data.ondevice.ModelPackStore
    @Inject lateinit var journalPack: com.hearth.core.data.knowledge.JournalPackImporter
    /** 注入即注册进网络层（端侧模式下 App 的接口请求由它在本机回答） */
    @Inject lateinit var localBackend: com.hearth.core.data.local.LocalBackend

    @Inject lateinit var brainScheduler: com.hearth.app.brain.BrainScheduler
    @Inject lateinit var onDevicePrefs: com.hearth.core.data.ondevice.OnDevicePrefs
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
        // 端侧管家：模型目录（可追加自定义模型）、出网断言、后台任务时间表
        com.hearth.core.data.ondevice.ModelCatalog.load(this)
        appScope.launch {
            onDevicePrefs.settings.collect { s ->
                // 端侧模式（大脑 = 本机 / 云端）下只放行回环与明确允许的主机；"家里"模式不限制
                com.hearth.core.network.EgressGuard.strict = s.brain != com.hearth.core.data.ondevice.BRAIN_HOME
            }
        }
        brainScheduler.start()
        // 端侧管家开箱即用：电脑 adb push 过来的模型 / 日记包，启动时自动校验并导入（没有就什么都不做）
        appScope.launch(Dispatchers.IO) {
            runCatching { modelPacks.importFromExternal() }
            runCatching { if (journalPack.dir?.resolve("manifest.json")?.isFile == true) journalPack.import() }
            modelPacks.refresh()
        }
        BackgroundWork.schedule(this)
        alarmSync.start()
        // 到家离家：未设置家里 Wi-Fi 时监听器不做任何事
        presence.start(this)
        ButlerDutyService.createChannel(this)
        // 管家值班（docs/LEAP.md L3.3）：跟随主人的开关启停前台服务
        appScope.launch {
            prefs.preferences.map { it.onDuty }.distinctUntilChanged().collect { on ->
                if (on) runCatching { ButlerDutyService.start(this@HearthApplication) } else ButlerDutyService.stop(this@HearthApplication)
            }
        }
        // 未开值班时：App 在前台就连实时通道，退到后台就断开（不耗电）
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                stream.start()
                // R08 P5：值班可能被系统停掉（超时、省电清理），偏好仍是“开”。回到前台时补拉一次（重复启动无副作用）
                appScope.launch {
                    if (prefs.preferences.first().onDuty) runCatching { ButlerDutyService.start(this@HearthApplication) }
                }
                // 回到前台立刻同步提醒并重设本机闹钟（不依赖 WorkManager 的网络判定）
                alarmSync.syncNow()
            }
            override fun onStop(owner: LifecycleOwner) {
                appScope.launch { if (!prefs.preferences.first().onDuty) stream.stop() }
            }
        })
        appScope.launch {
            @OptIn(FlowPreview::class)
            merge(stream.events.map { }, stream.reconnected)
                .debounce(1_500)
                .collect {
                    // 提醒直接同步（闹钟必达）；其余仍交给后台任务
                    alarmSync.syncNow()
                    BackgroundWork.syncSoon(this@HearthApplication)
                    // 管家的“双手”要快（R05 W9.3）：服务端那个设备工具最多等 20 秒，
                    // 所以单独走 expedited 短任务，不等 15 分钟的周期同步
                    BackgroundWork.runCommandsNow(this@HearthApplication)
                }
        }
        // R08 P3：管家通知走快路径。后台时 WorkManager 可能把同步推迟几分钟，
        // 所以收到 outbox 事件（或断线重连）就在进程里直接拉取弹出；上面的整轮同步照常兜底
        appScope.launch {
            @OptIn(FlowPreview::class)
            merge(stream.events.filter { it == StreamEvent.Outbox }.map { }, stream.reconnected)
                .debounce(300)
                .collect { withContext(Dispatchers.IO) { runCatching { outboxPuller.pull() } } }
        }
    }
}
