package com.hearth.app.lock

import android.os.SystemClock
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 应用锁：开启后，App 在后台超过 1 分钟再回到前台，需要生物识别或设备密码解锁。
 * 挂在进程生命周期上（ProcessLifecycleOwner），而不是某个 Activity。
 */
class AppLock(private val enabled: () -> Boolean) : DefaultLifecycleObserver {
    private val _locked = MutableStateFlow(false)
    val locked: StateFlow<Boolean> = _locked.asStateFlow()
    private var backgroundedAt: Long? = null
    private var coldStart = true

    override fun onStart(owner: LifecycleOwner) {
        val since = backgroundedAt
        if (enabled() && (coldStart || (since != null && SystemClock.elapsedRealtime() - since > GRACE_MS))) {
            _locked.value = true
        }
        coldStart = false
        backgroundedAt = null
    }

    override fun onStop(owner: LifecycleOwner) {
        backgroundedAt = SystemClock.elapsedRealtime()
    }

    fun unlock() {
        _locked.value = false
    }

    /** 关闭应用锁时立即解锁。 */
    fun onDisabled() {
        _locked.value = false
    }

    fun prompt(activity: FragmentActivity, title: String, subtitle: String) {
        val authenticators = BIOMETRIC_STRONG or DEVICE_CREDENTIAL
        if (BiometricManager.from(activity).canAuthenticate(authenticators) != BiometricManager.BIOMETRIC_SUCCESS) {
            // 设备没有设置任何锁屏方式：无法验证，直接放行，避免把用户锁在外面
            unlock()
            return
        }
        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = unlock()
            },
        )
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setAllowedAuthenticators(authenticators)
                .build(),
        )
    }

    private companion object {
        const val GRACE_MS = 60_000L
    }
}
