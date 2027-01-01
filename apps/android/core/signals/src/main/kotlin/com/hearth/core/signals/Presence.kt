package com.hearth.core.signals

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.hearth.core.data.repository.ButlerRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 到家 / 离家（docs/NEXT_ITERATION.md 4.2）：连上家里 Wi-Fi 视为到家，断开 3 分钟后视为离家。
 * 不使用 GPS 定位，只比较 Wi-Fi 名称；状态变化时上报 PUT /api/v1/presence。
 */
@Singleton
class PresenceMonitor @Inject constructor(
    private val butler: ButlerRepository,
    private val settings: SignalSettings,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var leaveJob: Job? = null
    private var registered = false

    fun start(context: Context) {
        if (registered) return
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        val callback = if (Build.VERSION.SDK_INT >= 31) {
            // Android 12+：需要 FLAG_INCLUDE_LOCATION_INFO 才能在回调里拿到 SSID
            object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    onWifi((caps.transportInfo as? WifiInfo)?.ssid)
                }
                override fun onLost(network: Network) = onWifi(null)
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = onWifi(legacySsid(context))
                override fun onLost(network: Network) = onWifi(null)
            }
        }
        runCatching { cm.registerNetworkCallback(request, callback) }.onSuccess { registered = true }
    }

    /** 当前连接的 Wi-Fi 名称（入职时用于“把当前 Wi-Fi 设为家里的”）。没有定位权限时返回 null。 */
    fun currentSsid(context: Context): String? {
        if (!hasLocation(context)) return null
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        if (Build.VERSION.SDK_INT >= 31) {
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return null
            return clean((caps.transportInfo as? WifiInfo)?.ssid)
        }
        return legacySsid(context)
    }

    private fun onWifi(rawSsid: String?) {
        val ssid = clean(rawSsid)
        scope.launch {
            val p = settings.current()
            val home = p.homeWifi ?: return@launch
            if (!p.presence) return@launch
            if (ssid == home) {
                leaveJob?.cancel()
                report(true, p.lastAtHome)
            } else if (ssid == null) {
                // Wi-Fi 短暂断开很常见（信号差、路由器重启），延迟确认离家
                leaveJob?.cancel()
                leaveJob = scope.launch {
                    delay(LEAVE_GRACE_MS)
                    report(false, settings.current().lastAtHome)
                }
            }
        }
    }

    private suspend fun report(atHome: Boolean, last: Boolean?) {
        if (last == atHome) return
        butler.presence(atHome).onSuccess { settings.setLastAtHome(atHome) }
    }

    @Suppress("DEPRECATION")
    private fun legacySsid(context: Context): String? {
        if (!hasLocation(context)) return null
        val wm = context.applicationContext.getSystemService(WifiManager::class.java) ?: return null
        return clean(wm.connectionInfo?.ssid)
    }

    private fun hasLocation(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val LEAVE_GRACE_MS = 3 * 60_000L

        /** 系统返回的 SSID 带引号；没有权限时为 "<unknown ssid>"。 */
        fun clean(ssid: String?): String? = ssid?.trim('"')?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
    }
}
