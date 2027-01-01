package com.hearth.core.signals.device

import android.content.Context
import com.hearth.core.data.repository.StewardRepository
import com.hearth.core.model.CapabilityState
import com.hearth.core.model.CapabilityView
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 手机能力的总调度（docs/STEWARD.md 第 4 节）：
 * - [syncManifest]：把本机所有能力（及系统权限状态）上报给家里的 Hearth，拿回授权状态；
 * - [collect]：从主人开启的感官采集新观察并上传；
 * - [runCommands]：领取管家要手机执行的动作，执行后回传结果。
 *
 * 由后台同步（约 15 分钟一次）和 App 回到前台时调用。
 */
@Singleton
class DeviceSenses @Inject constructor(
    @ApplicationContext private val context: Context,
    private val capabilities: Set<@JvmSuppressWildcards DeviceCapability>,
    private val repo: StewardRepository,
    private val mind: com.hearth.core.data.repository.MindRepository,
) {
    private val lock = Mutex()

    /** 最近一次拿到的授权状态（设置页也会读取）。 */
    @Volatile var catalog: List<CapabilityView> = emptyList()
        private set

    val all: List<DeviceCapability> get() = capabilities.sortedBy { it.id }

    fun find(id: String): DeviceCapability? = capabilities.firstOrNull { it.id == id }

    private fun enabled(id: String) = catalog.any { it.id == id && it.state == CapabilityState.Enabled }

    suspend fun syncManifest(): Result<List<CapabilityView>> =
        repo.putManifest(capabilities.map { it.spec(context) }).onSuccess { catalog = it }

    /** 同步一轮：上报清单 → 采集观察 → 执行指令。任一步失败不影响其余。 */
    suspend fun syncAll() = lock.withLock {
        withContext(Dispatchers.IO) {
            syncManifest()
            collect()
            runCommands()
        }
    }

    private suspend fun collect() {
        for (cap in capabilities) {
            if (!enabled(cap.id) || !cap.permitted(context)) continue
            val items = runCatching { cap.collect(context) }.getOrDefault(emptyList())
            if (items.isNotEmpty()) repo.observe(items)
            if (cap is ScreenshotCapability) uploadScreenshots(cap)
        }
    }

    /**
     * 新截图一次打包交给多图管线（需求 24.5）：同一批里相关的图（同一段聊天分屏、同一个订单）
     * 会被合并理解，比逐张识别更准。批次提交失败时退回旧的逐张上传，截图不丢。
     */
    private suspend fun uploadScreenshots(cap: ScreenshotCapability) {
        val shots = cap.newScreenshots(context)
        if (shots.isEmpty()) return
        // E2b-06~08：每张先过三道闸（哈希去重 → 初筛 → 打码），过闸才进批次
        val gated = shots.mapNotNull { (uri, at) ->
            runCatching { ImagePipeline.gate(context, uri) }.getOrNull()?.let { Triple(uri, at, it) }
        }
        if (gated.isEmpty()) return
        val batch = mind.submitMedia(
            source = "screenshot",
            note = null,
            images = gated.map { (_, _, img) -> img },
        )
        if (batch.isFailure) {
            for ((uri, at, img) in gated) {
                repo.observeImage(cap.id, img.data, img.mimeType, "shot:$uri", Instant.ofEpochMilli(at).toString())
            }
        }
    }

    /**
     * 执行管家交给手机的动作（R05 W9.3）。
     * 能力被关掉、权限没了、执行出错、**30 秒没做完**，都如实回报给管家，并且附一句「替代办法」
     * （需求 10.4）——不然管家只会原地重试或直接放弃。
     */
    suspend fun runCommands() {
        val commands = repo.commands().getOrNull().orEmpty()
        for (cmd in commands) {
            val cap = find(cmd.capability)
            val (ok, text) = when {
                cap == null -> false to FailureAdvice.advise("这台手机没有「${cmd.capability}」能力", cmd.capability, cmd.action)
                !enabled(cap.id) -> false to FailureAdvice.advise("主人没有开启「${cap.title}」", cap.title, cmd.action)
                !cap.permitted(context) -> false to FailureAdvice.advise("「${cap.title}」缺少系统权限", cap.title, cmd.action)
                else -> runCatching {
                    withTimeout(FailureAdvice.TIMEOUT_MS) { true to cap.execute(context, cmd.action, cmd.args) }
                }.getOrElse { e ->
                    val reason = if (e is TimeoutCancellationException) FailureAdvice.timeout(cap.title, cmd.action) else (e.message ?: "执行失败")
                    false to FailureAdvice.advise(reason, cap.title, cmd.action)
                }
            }
            repo.reportCommand(cmd.id, ok, text)
        }
    }
}

/** 首批能力注册。新增能力：写实现，再在这里加一行 @Binds @IntoSet。 */
@Module
@InstallIn(SingletonComponent::class)
abstract class DeviceCapabilityModule {
    @Binds @IntoSet abstract fun calendar(impl: CalendarCapability): DeviceCapability
    @Binds @IntoSet abstract fun screenshot(impl: ScreenshotCapability): DeviceCapability
    @Binds @IntoSet abstract fun notes(impl: NotesCapability): DeviceCapability
    @Binds @IntoSet abstract fun contacts(impl: ContactsCapability): DeviceCapability
    @Binds @IntoSet abstract fun usage(impl: UsageCapability): DeviceCapability
    @Binds @IntoSet abstract fun alarm(impl: AlarmCapability): DeviceCapability
    @Binds @IntoSet abstract fun apps(impl: AppsCapability): DeviceCapability

    // 全量权限（需求 23）：主人授予系统权限后即可用，每次使用都进使用审计
    @Binds @IntoSet abstract fun sms(impl: SmsCapability): DeviceCapability
    @Binds @IntoSet abstract fun callLog(impl: CallLogCapability): DeviceCapability
    @Binds @IntoSet abstract fun location(impl: LocationCapability): DeviceCapability
    @Binds @IntoSet abstract fun media(impl: MediaCapability): DeviceCapability
    @Binds @IntoSet abstract fun notify(impl: NotifyCapability): DeviceCapability
    @Binds @IntoSet abstract fun draft(impl: DraftCapability): DeviceCapability
    @Binds @IntoSet abstract fun open(impl: OpenCapability): DeviceCapability
    @Binds @IntoSet abstract fun screen(impl: ScreenCapability): DeviceCapability
}
