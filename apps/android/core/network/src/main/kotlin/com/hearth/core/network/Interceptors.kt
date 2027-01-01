package com.hearth.core.network

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.Interceptor
import okhttp3.Response
import java.util.concurrent.atomic.AtomicReference

/**
 * 当前连接的服务器与令牌。配对成功后由 SessionStore 写入，网络层每次请求读取，
 * 因此切换服务器不需要重建 Retrofit 实例。
 */
class ConnectionHolder {
    data class Connection(val baseUrl: HttpUrl, val token: String)

    private val current = AtomicReference<Connection?>(null)

    fun set(baseUrl: String, token: String) {
        val url = requireNotNull(baseUrl.trimEnd('/').plus("/").toHttpUrlOrNull()) { "无效的服务器地址" }
        current.set(Connection(url, token))
    }

    fun clear() = current.set(null)

    fun get(): Connection? = current.get()
}

/** 把占位地址替换为当前服务器地址，并附加 Bearer 令牌。 */
internal class ConnectionInterceptor(private val holder: ConnectionHolder) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val conn = holder.get() ?: return chain.proceed(request)
        val base = conn.baseUrl
        val url = request.url.newBuilder()
            .scheme(base.scheme)
            .host(base.host)
            .port(base.port)
            .apply {
                // 服务器地址可能带路径前缀（反向代理），拼接在接口路径前
                val prefix = base.encodedPath.trimEnd('/')
                if (prefix.isNotEmpty() && !request.url.encodedPath.startsWith(prefix)) {
                    encodedPath(prefix + request.url.encodedPath)
                }
            }
            .build()
        val authed = request.newBuilder()
            .url(url)
            // 兑换邀请码时还没有令牌，不带 Authorization
            .apply { if (request.header("Authorization") == null && conn.token.isNotEmpty()) header("Authorization", "Bearer ${conn.token}") }
            .build()
        return chain.proceed(authed)
    }
}

/** 未配对时 Retrofit 需要的占位地址，实际请求会被 ConnectionInterceptor 改写。 */
internal const val PLACEHOLDER_BASE_URL = "http://hearth.invalid/"

/** 本机后端的地址：端侧模式下 SessionStore 把连接指向它，请求不出手机（docs/shengji/ONDEVICE_VL_RAG_AGENT.md）。 */
const val LOCAL_BACKEND_BASE_URL = "http://hearth.local/"
const val LOCAL_BACKEND_HOST = "hearth.local"

/** 本机后端的处理器（实现在 core/data 的 LocalBackend，启动时注册进来）。返回 null 交给默认响应。 */
fun interface LocalBackendHandler {
    fun handle(request: okhttp3.Request): Response?
}

/** core/network 不依赖 core/data：由 Application 启动时把 LocalBackend 放进这个槽。 */
class LocalBackendSlot {
    @Volatile var handler: LocalBackendHandler? = null
}

/** 发往 hearth.local 的请求在这里就地回答，不走网络。 */
internal class LocalBackendInterceptor(private val slot: LocalBackendSlot) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host != LOCAL_BACKEND_HOST) return chain.proceed(request)
        val h = slot.handler
        val res = runCatching { h?.handle(request) }.getOrElse { e ->
            // 原始异常只进日志（多半是英文），给页面一句人话（V3 4.2）
            android.util.Log.w("ODA", "local backend ${request.url.encodedPath} failed: ${e.javaClass.simpleName}: ${e.message}")
            localResponse(request, 500, """{"error":{"code":"local_error","message":"手机上处理这一步时出错了，请再试一次"}}""")
        }
        return res ?: localResponse(request, 503, """{"error":{"code":"local_unavailable","message":"本机后端还没准备好，请稍后重试"}}""")
    }
}

fun localResponse(request: okhttp3.Request, code: Int, body: String, contentType: String = "application/json"): Response =
    Response.Builder()
        .request(request)
        .protocol(okhttp3.Protocol.HTTP_1_1)
        .code(code)
        .message(if (code in 200..299) "OK" else "Error")
        .body(body.toResponseBody(contentType.toMediaType()))
        .build()
