package com.hearth.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.prefs.AppPreferences
import com.hearth.core.data.prefs.LocalPreferences
import com.hearth.core.data.prefs.ThemePreference
import com.hearth.core.data.repository.AuthRepository
import com.hearth.core.data.repository.SystemRepository
import com.hearth.core.model.AuditEntry
import com.hearth.core.model.ButlerPrefs
import com.hearth.core.model.EngineInfo
import com.hearth.core.model.ProviderStatus
import com.hearth.core.model.Settings
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SettingsUiState(
    val loading: Boolean = true,
    val server: Settings? = null,
    val engines: List<EngineInfo> = emptyList(),
    val providers: List<ProviderStatus> = emptyList(),
    val local: LocalPreferences = LocalPreferences(),
    val error: String? = null,
    val saving: Boolean = false,
    val exporting: Boolean = false,
)

enum class PauseOption(val label: String) { Hour("1 小时"), Today("到今天结束"), Forever("直到我恢复") }

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val system: SystemRepository,
    private val prefs: AppPreferences,
    private val auth: AuthRepository,
) : ViewModel() {
    private val remote = MutableStateFlow(SettingsUiState())
    private val messages = Channel<String>(Channel.BUFFERED)
    val messageFlow = messages.receiveAsFlow()

    val state: StateFlow<SettingsUiState> = combine(remote, prefs.preferences) { r, local -> r.copy(local = local) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            val s = async { system.settings() }
            val e = async { system.engines() }
            val m = async { system.models() }
            val settings = s.await()
            remote.update {
                it.copy(
                    loading = false,
                    server = settings.getOrNull() ?: it.server,
                    engines = e.await().getOrDefault(it.engines),
                    providers = m.await().getOrDefault(it.providers),
                    error = settings.exceptionOrNull()?.message,
                )
            }
        }
    }

    fun setDefaultEngine(id: String) = saveRemote { system.setDefaultEngine(id) }

    fun setLocalOnly(value: Boolean) = saveRemote { system.setLocalOnly(value) }

    fun setPersona(value: com.hearth.core.model.Persona) = saveRemote { system.setPersona(value) }

    // ---------------- docs/ENTERPRISE_ROUNDS.md ----------------

    fun setButlerPrefs(value: ButlerPrefs) = saveRemote { system.setButlerPrefs(value) }

    /** 暂停管家：PauseOption 见 SettingsScreen；恢复传 null。 */
    fun pause(option: PauseOption?) = saveRemote {
        when (option) {
            null -> system.pauseButler(null)
            PauseOption.Hour -> system.pauseButler(60)
            PauseOption.Today -> system.pauseButler(null, "today")
            PauseOption.Forever -> system.pauseButler(null, "forever")
        }
    }

    /** 导出我的数据：拉取 JSON 写入用户在系统文件选择器里选的位置。 */
    fun export(write: suspend (ByteArray) -> Unit) {
        remote.update { it.copy(exporting = true) }
        viewModelScope.launch {
            system.exportData()
                .onSuccess { bytes ->
                    runCatching { write(bytes) }
                        .onSuccess { messages.send("已导出 ${bytes.size / 1024} KB") }
                        .onFailure { messages.send("保存文件失败：${it.message ?: "未知错误"}") }
                }
                .onFailure { e -> messages.send(e.message ?: "导出失败") }
            remote.update { it.copy(exporting = false) }
        }
    }

    fun resetSteward() {
        viewModelScope.launch {
            system.resetSteward()
                .onSuccess { r -> messages.send("已清除：${r.observations} 条观察、${r.notes} 条规矩、${r.portrait} 条画像") }
                .onFailure { e -> messages.send(e.message ?: "清除失败") }
        }
    }

    private fun saveRemote(block: suspend () -> Result<Settings>) {
        remote.update { it.copy(saving = true) }
        viewModelScope.launch {
            block()
                .onSuccess { s -> remote.update { it.copy(server = s, saving = false) } }
                .onFailure { e ->
                    remote.update { it.copy(saving = false) }
                    messages.send(e.message ?: "保存失败")
                }
        }
    }

    fun setTheme(value: ThemePreference) = viewModelScope.launch { prefs.setTheme(value) }
    fun setDynamicColor(value: Boolean) = viewModelScope.launch { prefs.setDynamicColor(value) }
    fun setAppLock(value: Boolean) = viewModelScope.launch { prefs.setAppLock(value) }
    fun setHidePreviews(value: Boolean) = viewModelScope.launch { prefs.setHidePreviews(value) }
    fun setLocalReminders(value: Boolean) = viewModelScope.launch { prefs.setLocalReminders(value) }
    fun setConfirmationAlerts(value: Boolean) = viewModelScope.launch { prefs.setConfirmationAlerts(value) }
    fun setOnDuty(value: Boolean) = viewModelScope.launch { prefs.setOnDuty(value) }

    fun signOut(onDone: () -> Unit) {
        viewModelScope.launch {
            auth.signOut()
            onDone()
        }
    }
}

data class EgressUiState(
    val loading: Boolean = true,
    val entries: List<AuditEntry> = emptyList(),
    val error: String? = null,
)

@HiltViewModel
class EgressViewModel @Inject constructor(private val system: SystemRepository) : ViewModel() {
    private val _state = MutableStateFlow(EgressUiState())
    val state: StateFlow<EgressUiState> = _state.asStateFlow()

    init {
        load()
    }

    fun load() {
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            system.egress()
                .onSuccess { list -> _state.update { EgressUiState(loading = false, entries = list) } }
                .onFailure { e -> _state.update { EgressUiState(loading = false, error = e.message) } }
        }
    }
}
