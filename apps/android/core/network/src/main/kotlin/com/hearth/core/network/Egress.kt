package com.hearth.core.network

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 出网断言（ODA M7-2）：端侧模式（大脑 = 本机 / 云端）下，只允许访问本机回环和你明确放行的主机
 * （云端模型地址、模型下载站、你开启了"联网同步家里"时的家里地址）。其余一律拒绝并记下来，
 * 飞行模式加抓包验证"端侧零出网"时，这里的 [blocked] 就是证据。
 */
object EgressGuard {
    @Volatile var strict: Boolean = false

    private val allowed = ConcurrentHashMap.newKeySet<String>().apply { addAll(listOf("127.0.0.1", "localhost", LOCAL_BACKEND_HOST, "hearth.invalid")) }
    val blocked = CopyOnWriteArrayList<String>()

    fun allow(host: String?) {
        if (!host.isNullOrBlank()) allowed.add(host.lowercase())
    }

    fun disallow(host: String?) {
        if (!host.isNullOrBlank()) allowed.remove(host.lowercase())
    }

    fun check(host: String): Boolean = !strict || allowed.contains(host.lowercase())

    fun record(host: String) {
        blocked.add("${System.currentTimeMillis()} $host")
        while (blocked.size > 100) blocked.removeAt(0)
    }

    fun hostOf(url: String?): String? = url?.let { runCatching { java.net.URI(it).host }.getOrNull() }
}

class EgressInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val host = chain.request().url.host
        if (!EgressGuard.check(host)) {
            EgressGuard.record(host)
            throw IOException("端侧模式不允许访问 $host：数据只留在这台手机上（设置里可改大脑）")
        }
        return chain.proceed(chain.request())
    }
}
