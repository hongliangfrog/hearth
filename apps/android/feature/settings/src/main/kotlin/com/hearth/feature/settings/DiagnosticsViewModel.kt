package com.hearth.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.endpoint.EndpointStatus
import com.hearth.core.data.endpoint.EndpointSwitch
import com.hearth.core.data.repository.DiagnosticsRepository
import com.hearth.core.network.DiagnosticsResponse
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 诊断页状态（docs/R05_PLAN.md W11.4，需求 20.2）。
 *
 * 八块内容一次请求拿全；端点状态来自 EndpointSwitch（本机的事实，不问服务端）。
 * 出错时保留上一次的数据，只在顶部如实说明为什么没刷新成功 —— 主人来看诊断
 * 的时候，最需要的是「上次已知的情况 + 现在哪里不对」，不是一片空白。
 */
data class DiagnosticsUiState(
    val loading: Boolean = true,
    val data: DiagnosticsResponse? = null,
    val error: String? = null,
    /** 「让家里重新查一遍漏发」进行中 */
    val rescanning: Boolean = false,
    /** 一次性提示（重新检查的结果条数），界面读过就清 */
    val note: String? = null,
)

@HiltViewModel
class DiagnosticsViewModel @Inject constructor(
    private val diagnostics: DiagnosticsRepository,
    private val endpoints: EndpointSwitch,
) : ViewModel() {
    private val remote = MutableStateFlow(DiagnosticsUiState())
    val state: StateFlow<DiagnosticsUiState> = remote.asStateFlow()

    /** 顶栏那颗芯片看的是同一个状态源，不各算各的。 */
    val endpoint: StateFlow<EndpointStatus> = endpoints.status

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            // 先探一次端点：这一栏要说的是「现在能不能去、去的哪一个」
            endpoints.refresh(needsHouseholdData = false)
            val result = diagnostics.diagnostics()
            remote.update {
                it.copy(
                    loading = false,
                    data = result.getOrNull() ?: it.data,
                    error = result.exceptionOrNull()?.message,
                )
            }
        }
    }

    /** 提醒漏发的重新自查：服务端扫完把结果条数如实报出来（需求 15.5）。 */
    fun rescan() {
        viewModelScope.launch {
            remote.update { it.copy(rescanning = true) }
            val found = diagnostics.rescanMisses()
            remote.update { it.copy(rescanning = false, note = found.fold({ "家里查出 $it 条漏发的提醒" }, { e -> e.message ?: "重新检查没成功" })) }
            load()
        }
    }

    fun consumeNote() = remote.update { it.copy(note = null) }
}
