package com.hearth.feature.butler

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.termux.CommandOutcome
import com.hearth.core.data.termux.InstallCommand
import com.hearth.core.data.termux.TermuxManager
import com.hearth.core.data.termux.TermuxState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 手机上的 Hearth（Termux 里的 Phone_Core）状态页（docs/R05_PLAN.md W11.2，任务 15）。
 *
 * App 只做三件事：看装没装、问本机 8700 在不在运行、把主人粘贴的配对地址存成本机端点。
 * 安装脚本与开机自启都由主人在 Termux 里自己动手 —— 这一页只给命令与步骤，不代跑
 * （docs/R05_PLAN.md 第 11 章：装东西、跑脚本要主人点头）。
 * 「启动手机上的 Hearth」这颗按钮是主人主动点的明确动作，才走 RUN_COMMAND。
 */
@HiltViewModel
class TermuxViewModel @Inject constructor(
    private val termux: TermuxManager,
) : ViewModel() {
    val state: StateFlow<TermuxState> = termux.state
    private val messages = Channel<String>(Channel.BUFFERED)
    val messageFlow = messages.receiveAsFlow()

    /** 保活引导（需求 15.5）：步骤由 TermuxManager 给，界面不各写一份。 */
    val keepAliveSteps: List<String> = termux.keepAliveSteps()

    /**
     * 安装命令模板。发布包地址与配对地址是每次部署才知道的东西，这里留占位符，
     * 不写死一个看起来像真的、其实可能假的 URL。
     */
    val installCommand: String = InstallCommand.build(
        releaseUrl = "<换成你的 hearth-phone 发布包地址>",
        pairLink = "<phone-install.sh 跑完会打印 hearth://pair?…>",
    )

    /**
     * 启动命令。启动与保活一并做掉：termux-wake-lock 是幂等的，重复执行没有副作用。
     * 页面上既给主人看（可以自己在 Termux 里敲），也用于那颗「启动」按钮。
     */
    val startCommand: String = "termux-wake-lock; hearth-phone start"

    private val busy = MutableStateFlow(false)
    val checking: StateFlow<Boolean> = busy.asStateFlow()

    init {
        // 前台期间每 30 秒问一次本机（需求 15.3）；ViewModel 清掉时停止
        termux.startPolling(viewModelScope)
        refresh()
    }

    override fun onCleared() {
        termux.stopPolling()
    }

    fun refresh() {
        viewModelScope.launch {
            busy.value = true
            termux.refresh()
            busy.value = false
        }
    }

    /** 粘贴配对地址 → 存成本机端点（令牌进 Keystore）。返回值已是给人看的一句话。 */
    fun pair(link: String) {
        if (link.isBlank()) return
        viewModelScope.launch {
            val note = termux.pairFromLink(link)
            messages.send(note ?: "已保存本机端点")
        }
    }

    /** 让 Termux 启动本机服务：只在主人主动点这一颗按钮时发命令。 */
    fun startCore() {
        // 这里不在协程里（runCommand 是同步的），而 Channel.send() 是 suspend：
        // 用 trySend，消息队列是 BUFFERED 的，塞进去不会丢，也不必为此开一个协程。
        when (termux.runCommand(startCommand)) {
            CommandOutcome.Sent -> messages.trySend("命令已发给 Termux，稍等十几秒它会起来")
            CommandOutcome.TermuxMissing -> messages.trySend(InstallCommand.NOT_INSTALLED)
            CommandOutcome.PermissionMissing -> messages.trySend(InstallCommand.ALLOW_EXTERNAL)
        }
        refresh()
    }
}
