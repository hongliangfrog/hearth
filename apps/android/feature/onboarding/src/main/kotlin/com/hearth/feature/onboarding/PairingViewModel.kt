package com.hearth.feature.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hearth.core.data.repository.AuthRepository
import com.hearth.core.model.HearthException
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class PairingUiState(
    val step: Step = Step.Welcome,
    val url: String = "",
    val token: String = "",
    val loading: Boolean = false,
    val error: String? = null,
    val connectedTo: String? = null,
) {
    enum class Step { Welcome, Connect, Done }

    val canSubmit: Boolean get() = url.isNotBlank() && token.isNotBlank() && !loading
}

@HiltViewModel
class PairingViewModel @Inject constructor(
    private val auth: AuthRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(PairingUiState())
    val state: StateFlow<PairingUiState> = _state.asStateFlow()

    fun start() = _state.update { it.copy(step = PairingUiState.Step.Connect) }

    fun back() = _state.update { it.copy(step = PairingUiState.Step.Welcome, error = null) }

    fun onUrl(value: String) = _state.update { it.copy(url = value.trim(), error = null) }

    fun onToken(value: String) = _state.update { it.copy(token = value.trim(), error = null) }

    /** 深链 hearth://pair?url=...&token=... 预填并直接校验。 */
    fun prefill(url: String?, token: String?) {
        if (url.isNullOrBlank() && token.isNullOrBlank()) return
        _state.update {
            it.copy(step = PairingUiState.Step.Connect, url = url.orEmpty(), token = token.orEmpty(), error = null)
        }
        if (!url.isNullOrBlank() && !token.isNullOrBlank()) submit()
    }

    fun submit() {
        val s = _state.value
        if (!s.canSubmit) return
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            auth.pair(s.url, s.token)
                .onSuccess { me ->
                    _state.update { it.copy(loading = false, step = PairingUiState.Step.Done, connectedTo = me.household.name) }
                }
                .onFailure { e ->
                    val message = when {
                        (e as? HearthException)?.isUnauthorized == true -> "令牌无效或已被吊销，请在主机上重新签发"
                        (e as? HearthException)?.code == "invalid_code" -> "邀请码无效或已过期，请管理员重新生成"
                        else -> e.message ?: "连接失败"
                    }
                    _state.update { it.copy(loading = false, error = message) }
                }
        }
    }
}
