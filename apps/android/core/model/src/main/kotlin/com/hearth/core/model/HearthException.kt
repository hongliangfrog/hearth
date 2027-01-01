package com.hearth.core.model

/**
 * 统一的错误类型。code 与服务端错误码一致（snake_case），message 为可直接展示给用户的中文说明。
 * status 为 HTTP 状态码；网络层错误（无法连接、超时）为 0。
 */
class HearthException(
    val code: String,
    override val message: String,
    val status: Int = 0,
    cause: Throwable? = null,
) : Exception(message, cause) {
    val isUnauthorized: Boolean get() = status == 401
    val isForbidden: Boolean get() = status == 403
    val isNetwork: Boolean get() = status == 0

    companion object {
        fun network(cause: Throwable) = HearthException(
            code = "network_error",
            message = "连不上家里的 Hearth，请检查网络或 Tailscale 是否已连接",
            status = 0,
            cause = cause,
        )
    }
}
