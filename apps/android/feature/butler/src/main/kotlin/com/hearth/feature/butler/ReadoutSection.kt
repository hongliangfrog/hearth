package com.hearth.feature.butler

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.StewardRepository
import com.hearth.core.designsystem.component.CategoryTag
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.StatusChip
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.designsystem.theme.Tone
import com.hearth.core.ui.HomeNavigator
import com.hearth.core.ui.HomeSection
import com.hearth.core.ui.LocalSessionUi
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 管家最近一次运行，Today 页“本轮读取”卡的数据源。 */
@HiltViewModel
class ReadoutViewModel @Inject constructor(private val steward: StewardRepository) : ViewModel() {
    private val _runs = MutableStateFlow<List<com.hearth.core.model.StewardRun>>(emptyList())
    val runs: StateFlow<List<com.hearth.core.model.StewardRun>> = _runs.asStateFlow()

    fun load() {
        viewModelScope.launch {
            steward.state().onSuccess { s -> _runs.update { s.runs } }
        }
    }
}

/**
 * Today 页“本轮读取”卡（order 160：在管家简报之后）：管家最近一次工作读了什么。
 * 没有运行记录时不占位置；点击进入“管家的感官与双手”查看详情。
 */
class ReadoutSection @Inject constructor() : HomeSection {
    override val key = "steward-readout"
    override val order = 160

    @Composable
    override fun Content(refreshKey: Int, navigator: HomeNavigator) {
        val vm: ReadoutViewModel = hiltViewModel()
        val runs by vm.runs.collectAsStateWithLifecycle()
        LaunchedEffect(refreshKey) { vm.load() }
        val tz = LocalSessionUi.current.timezone
        val zone = runCatching { ZoneId.of(tz) }.getOrDefault(ZoneId.systemDefault())
        val readout = readoutOf(runs, Instant.now(), zone) ?: return

        val tone = when (readout.status) {
            "failed" -> Tone.Red
            "running" -> Tone.Blue
            "idle" -> Tone.Gray
            else -> Tone.Teal
        }
        HearthCard(
            onClick = { navigator.openSteward() },
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = Spacing.xs).animateContentSize(),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                CategoryTag("本轮读取", Icons.Rounded.Visibility, Tone.Teal, modifier = Modifier.weight(1f))
                StatusChip(readout.statusLabel, tone)
            }
            Spacer(Modifier.height(Spacing.xs))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(readout.headline, style = MaterialTheme.typography.titleMedium)
                Text(readout.detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (readout.whenText.isNotEmpty()) {
                    Text(readout.whenText, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
