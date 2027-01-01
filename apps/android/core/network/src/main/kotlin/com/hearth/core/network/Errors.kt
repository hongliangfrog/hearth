package com.hearth.core.network

import com.hearth.core.model.HearthException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import retrofit2.HttpException
import java.io.IOException
import javax.net.ssl.SSLException

@Serializable
private data class ErrorBody(val error: ErrorDetail)

@Serializable
private data class ErrorDetail(val code: String, val message: String)

/** 把网络层的各种异常统一转换为 HearthException，文案优先使用服务端返回的中文说明。 */
fun Throwable.toHearthException(json: Json): HearthException = when (this) {
    is HearthException -> this
    is CancellationException -> throw this
    is HttpException -> {
        val body = response()?.errorBody()?.string()
        val parsed = body?.let { runCatching { json.decodeFromString<ErrorBody>(it) }.getOrNull() }
        HearthException(
            code = parsed?.error?.code ?: "http_${code()}",
            message = parsed?.error?.message ?: defaultMessage(code()),
            status = code(),
            cause = this,
        )
    }
    is SSLException -> HearthException("tls_error", "安全连接失败，请检查服务器证书（建议使用 Tailscale 的 HTTPS 地址）", 0, this)
    is IOException -> HearthException.network(this)
    is SerializationException -> HearthException("bad_response", "服务器返回的数据格式不正确，可能需要升级 App 或服务端", 0, this)
    // 其他异常的原文多半是英文堆栈说明，不给主人看（V3 4.2）；原因留在 cause 里供日志
    else -> HearthException("unknown", "出了点问题，请再试一次", 0, this)
}

fun defaultMessage(status: Int): String = when (status) {
    401 -> "登录已失效，请重新配对"
    403 -> "需要管理员权限"
    404 -> "内容不存在或已被删除"
    409 -> "这项操作已经处理过了"
    413 -> "内容太大了，换个小一点的文件试试"
    429 -> "操作太频繁了，歇一会儿再试"
    502, 503 -> "管家的大脑暂时连不上，稍后再试；一直这样请检查家里主机和模型配置"
    in 500..599 -> "家里的 Hearth 暂时出了问题，请稍后再试"
    else -> "请求失败（$status）"
}

/** 在仓库中包装网络调用：把异常转换为 Result.failure(HearthException)，取消异常照常抛出。 */
suspend inline fun <T> apiCall(json: Json, crossinline block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e.toHearthException(json))
    }
