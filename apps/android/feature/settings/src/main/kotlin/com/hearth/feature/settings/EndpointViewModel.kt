package com.hearth.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.endpoint.EndpointStatus
import com.hearth.core.data.endpoint.EndpointStore
import com.hearth.core.data.endpoint.EndpointSwitch
import com.hearth.core.data.endpoint.RunLocation
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 「在哪里办」设置页状态（docs/R05_PLAN.md W11.1，任务 17.3）。
 *
 * 两项主人能改的：运行位置（三选一）、云端处理家庭数据（开关）。
 * 可达性与当前端点由 EndpointSwitch 探出来，这一页只呈现，不另算一套。
 */
data class EndpointUiState(
    val loading: Boolean = true,
    val pref: RunLocation = RunLocation.Auto,
    /** 主人是否同意「涉及家里数据的事可以交给会出网的端点」 */
    val cloudConsent: Boolean = false,
    /** 同意时间（ISO），没同意为 null —— 同意要可追溯 */
    val cloudConsentAt: String? = null,
    /** 家里端点的地址，空 = 还没配对 */
    val homeUrl: String = "",
    /** 家里的模型会不会出网（探测诊断接口得到的结论） */
    val homeSendsToCloud: Boolean = false,
    val error: String? = null,
)

@HiltViewModel
class EndpointViewModel @Inject constructor(
    private val store: EndpointStore,
    private val endpoints: EndpointSwitch,
) : ViewModel() {
    private val remote = MutableStateFlow(EndpointUiState())
    val state: StateFlow<EndpointUiState> = remote.asStateFlow()

    /** 当前实际用哪个端点、上一次被挡的原因。 */
    val status: StateFlow<EndpointStatus> = endpoints.status

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            val config = runCatching { store.config() }
            val home = config.getOrNull()?.home
            remote.update {
                it.copy(
                    loading = false,
                    pref = config.getOrNull()?.pref ?: it.pref,
                    cloudConsent = config.getOrNull()?.cloudForHouseholdData == true,
                    cloudConsentAt = config.getOrNull()?.cloudConsentAt,
                    homeUrl = home?.baseUrl.orEmpty(),
                    homeSendsToCloud = home?.sendsToCloud == true,
                    error = config.exceptionOrNull()?.message,
                )
            }
            // 顺带重新探一次：这一页要说的是「现在能不能去」，旧结论会让人误判
            endpoints.refresh(needsHouseholdData = false)
            remote.update { it.copy(pref = endpoints.status.value.pref) }
        }
    }

    /** 改运行位置；改完马上重新判一次，顶栏那颗芯片跟着变。 */
    fun setPref(pref: RunLocation) {
        viewModelScope.launch {
            endpoints.setRunLocation(pref)
            remote.update { it.copy(pref = pref) }
            endpoints.refresh(needsHouseholdData = false)
        }
    }

    /**
     * 记录主人对「云端处理家庭数据」的表态。
     * 打开必须由界面先弹过同意框才会调到这里（需求 17.3）；关掉随时可以，不需要理由。
     */
    fun setCloudConsent(agree: Boolean) {
        viewModelScope.launch {
            store.setCloudConsent(agree)
            val config = store.config()
            remote.update { it.copy(cloudConsent = config.cloudForHouseholdData, cloudConsentAt = config.cloudConsentAt) }
            // 这个开关直接影响路由结论，改完要重新判一次，免得顶栏还显示旧结果
            endpoints.refresh(needsHouseholdData = false)
        }
    }
}
