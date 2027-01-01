package com.hearth.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hearth.core.network.AutonomyCategoryRow
import com.hearth.core.data.repository.AutonomyRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 放手档位页状态（docs/R05_PLAN.md W11.5，需求 12、21）。
 *
 * 档位表整个来自服务端：改一档之后服务端会回一份新的全表（六类的档位可能被默认档
 * 影响，本地算不出来），界面因此不做乐观更新，只把「正在保存哪一类」显示出来。
 */
data class AutonomyUiState(
    val loading: Boolean = true,
    /** 家里有没有启用放手档位（没启用时不显示档位表，别给主人一排假滑杆） */
    val enabled: Boolean = false,
    /** 档位号 → 文案，"0"…"5"，来自服务端 LEVEL_LABEL */
    val labels: Map<String, String> = emptyMap(),
    val defaultLevel: Int = 0,
    val rows: List<AutonomyCategoryRow> = emptyList(),
    /** 正在保存的类别，null = 没有 */
    val saving: String? = null,
    val error: String? = null,
) {
    /** 六档的文案，按档位号排好，界面直接喂给分段选择器。 */
    val levelChips: List<String> get() = (0..5).map { labels[it.toString()] ?: "档位 $it" }

    fun labelOf(level: Int): String = labels[level.toString()] ?: "档位 $level"
}

@HiltViewModel
class AutonomyViewModel @Inject constructor(
    private val autonomy: AutonomyRepository,
) : ViewModel() {
    private val remote = MutableStateFlow(AutonomyUiState())
    val state: StateFlow<AutonomyUiState> = remote.asStateFlow()

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            val r = autonomy.snapshot()
            r.fold(
                onSuccess = { s -> remote.update { it.copy(loading = false, enabled = s.enabled, labels = s.labels, defaultLevel = s.defaultLevel, rows = s.categories, error = null) } },
                onFailure = { e -> remote.update { it.copy(loading = false, error = e.message ?: "连不上家里") } },
            )
        }
    }

    /**
     * 改一档。保存失败时把错误说清楚并回到服务端认的那一档（不留下一个假的成功样子）。
     * @param category "default" 表示默认档，其余是各个类别
     */
    fun setLevel(category: String, level: Int) {
        if (category == "default" && remote.value.defaultLevel == level) return
        if (category != "default" && remote.value.rows.firstOrNull { it.category == category }?.level == level) return
        viewModelScope.launch {
            remote.update { it.copy(saving = category) }
            val r = autonomy.setLevel(category, level)
            r.fold(
                onSuccess = { s ->
                    remote.update {
                        it.copy(
                            saving = null,
                            enabled = s.enabled,
                            labels = s.labels,
                            defaultLevel = s.defaultLevel,
                            rows = s.categories,
                            error = null,
                        )
                    }
                },
                onFailure = { e -> remote.update { it.copy(saving = null, error = e.message ?: "没保存成功，档位还是原来的") } },
            )
        }
    }
}
