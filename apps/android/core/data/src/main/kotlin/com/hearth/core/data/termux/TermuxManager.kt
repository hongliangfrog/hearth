package com.hearth.core.data.termux

/*
 * Termux 与手机上的 Hearth（Phone_Core）的执行层（docs/R05_PLAN.md W11.2，任务 15）。
 *
 * App 能做的有限，也**应该**有限：
 *   一、看 Termux 装没装、从哪装的（PackageManager + 签名摘要，判定在 TermuxDetect）；
 *   二、问 127.0.0.1:8700/healthz 本机服务在不在（30 秒一次，不联网、不出手机）；
 *   三、把主人粘贴的 hearth://pair 地址存成本机端点（令牌进 Keystore）；
 *   四、给保活与安装的步骤文案。
 * 安装、执行脚本、开机自启都是主人在 Termux 里自己动手 —— App 不代跑（docs/R05_PLAN.md 第 11 章）。
 *
 * 未在真机验证：包可见性、RUN_COMMAND 权限、Termux 的 allow-external-apps 都要真机确认。
 */

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.hearth.core.data.endpoint.EndpointSwitch
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** 一屏要显示的全部事实。 */
data class TermuxState(
    val install: TermuxInstall = TermuxInstall(installed = false),
    /** null = 还没问过 / 问不到 */
    val core: PhoneCoreStatus? = null,
    /** 上一次发命令的结果，null = 没发过 */
    val lastCommand: String? = null,
) {
    /** 页面顶部那一句话：现在能不能把事交给手机上的 Hearth。 */
    val headline: String
        get() = when {
            !install.installed -> InstallCommand.NOT_INSTALLED
            install.needsFdroid -> InstallCommand.PLAY_WARNING
            core?.running == true -> core.summary
            else -> "Termux 装好了，但手机上的 Hearth 还没运行"
        }

    /** 只有 F-Droid 版（或来源存疑但没判定成 Play 版）才允许显示安装步骤。 */
    val canShowInstallSteps: Boolean get() = install.installed && !install.needsFdroid
}

/** 发命令的结果：成功只是「Intent 发出去了」，不代表跑完了 —— 要看下一次 /healthz。 */
enum class CommandOutcome { Sent, TermuxMissing, PermissionMissing }

@Singleton
class TermuxManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val json: Json,
    private val endpoints: EndpointSwitch,
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(TermuxState())
    val state: StateFlow<TermuxState> = _state.asStateFlow()

    private var pollJob: Job? = null

    /** 轮询节拍（需求 15.3：30 秒问一次本机）。 */
    private val pollIntervalSec = 30L

    fun detect(): TermuxInstall {
        val info = runCatching { packageInfo() }.getOrNull()
        return TermuxDetect.classify(
            installed = info != null,
            installerPackage = if (info != null) installerOf() else null,
            signatureSha256 = info?.let(::signatureOf),
            versionName = info?.versionName,
        )
    }

    /** 查一次本机服务；只在回环上问，绝不走外网。 */
    suspend fun health(): PhoneCoreStatus? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("http://127.0.0.1:8700/healthz").get().build()
        runCatching {
            client.newCall(request).execute().use { res ->
                if (!res.isSuccessful) return@use null
                // /healthz 正常就该回 JSON；万一服务端只回 "ok"，也只能说「活着」，不能编出 pid 和版本
                HealthProbe.parse(res.body?.string(), json) ?: PhoneCoreStatus(running = true)
            }
        }.getOrNull()
    }

    /** 页面进来时调一次：装没装 + 跑没跑。 */
    suspend fun refresh(): TermuxState {
        val install = detect()
        // Play 版根本跑不起来，就不用再白问一次本机了
        val core = if (install.installed && !install.needsFdroid) health() else null
        _state.update { it.copy(install = install, core = core) }
        return _state.value
    }

    /** 前台期间每 30 秒问一次；离开前台由调用方 cancel。 */
    fun startPolling(scope: CoroutineScope) {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (true) {
                delay(pollIntervalSec * 1000)
                val current = _state.value.install
                // Play 版跑不起来，不用白问；探到的结果只存进状态，
                // 要真用本机端点还得主人先粘配对地址（EndpointSwitch 会因没令牌判不可达）
                if (current.installed && !current.needsFdroid) {
                    _state.update { it.copy(core = health()) }
                }
            }
        }
    }

    fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    /**
     * 主人粘贴配对地址 → 存成本机端点（令牌只落 Keystore）。
     * 地址认不出来就返回原因，不猜端口也不补令牌。
     */
    suspend fun pairFromLink(link: String): String? {
        val spec = PairLink.parse(link) ?: return "这段配对地址认不出来，应该长这样：hearth://pair?host=127.0.0.1&port=8700&token=…"
        endpoints.saveLocal(spec.baseUrl, spec.token)
        val status = refresh()
        return if (status.core?.running == true) "已配好，手机上的 Hearth 正在运行" else "已保存地址，但手机上的 Hearth 还没响应，先按下面的步骤把它启动"
    }

    /**
     * 通过 RUN_COMMAND 让 Termux 执行一条命令。
     * 只用于主人在设置页主动点「启动手机上的 Hearth」这类明确动作，不用于安装。
     */
    fun runCommand(command: String): CommandOutcome {
        if (!detect().installed) return CommandOutcome.TermuxMissing
        // RUN_COMMAND 是 Hearth 自己该拿到的权限（Termux 会弹框让主人点一次），
        // 没拿到就直接告诉主人去给，不静默发一个会被丢掉 Intent
        if (context.checkSelfPermission(RUN_COMMAND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            return CommandOutcome.PermissionMissing
        }
        val intent = Intent(RUN_COMMAND_ACTION)
            .setPackage(TermuxDetect.PACKAGE)
            .putExtra(RUN_COMMAND_EXTRA, command)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            _state.update { it.copy(lastCommand = command) }
            CommandOutcome.Sent
        }.getOrDefault(CommandOutcome.TermuxMissing)
    }

    /** 保活引导（需求 15.5）：三项都要主人自己在系统里点，App 只给步骤。编号由界面加。 */
    fun keepAliveSteps(): List<String> = listOf(
        "系统设置 → 应用 → Termux → 电池 → 改成「无限制」（不然熄屏久了会被停掉）",
        "系统设置 → 应用 → Termux → 允许自启动（国产 ROM 才有这一项）",
        "Termux 里执行：termux-wake-lock（值班期间不让手机休眠）",
        "Termux 里把启动脚本放到 ~/.termux/boot/hearth-phone.sh，开机自动拉起",
    )

    private fun packageInfo(): PackageInfo? = runCatching {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(TermuxDetect.PACKAGE, PackageManager.PackageInfoFlags.of(0))
        } else {
            context.packageManager.getPackageInfo(TermuxDetect.PACKAGE, 0)
        }
    }.getOrNull()

    /** 是谁把 Termux 装上的（F-Droid / Play）。取不到就交给签名指纹兜底。 */
    private fun installerOf(): String? = runCatching {
        // PackageInfo 上并没有 installerPackageName 这个字段（拿 android-35 的 android.jar 查过），
        // 所以不能写成 info.installerPackageName。API 30 起走 getInstallSourceInfo()，
        // 更早的版本才用已废弃的 getInstallerPackageName()。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.packageManager.getInstallSourceInfo(TermuxDetect.PACKAGE).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getInstallerPackageName(TermuxDetect.PACKAGE)
        }
    }.getOrNull()

    /** 签名的 SHA-256（形如 AA:BB:…），installer 认不出来时给 TermuxDetect 兜底用。 */
    private fun signatureOf(info: PackageInfo): String? = runCatching {
        val certs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            arrayOf(info.signatures?.firstOrNull())
        }?.filterNotNull()
        val first = certs?.firstOrNull() ?: return null
        val digest = MessageDigest.getInstance("SHA-256").digest(first.toByteArray())
        digest.joinToString(":") { "%02X".format(it) }
    }.getOrNull()

    private companion object {
        const val RUN_COMMAND_ACTION = "com.termux.RUN_COMMAND"
        const val RUN_COMMAND_PERMISSION = "com.termux.permission.RUN_COMMAND"
        const val RUN_COMMAND_EXTRA = "com.termux.app.RUN_COMMAND"
    }
}
