package com.hearth.core.ui

import androidx.compose.runtime.compositionLocalOf

/**
 * 界面需要的会话信息（成员名、是否管理员、家庭时区）。由 app 模块在登录后提供，
 * 功能模块通过 LocalSessionUi.current 读取，避免每个页面都去查询会话。
 */
data class SessionUi(
    val memberName: String,
    val isAdmin: Boolean,
    val householdName: String,
    val timezone: String,
    val serverUrl: String,
) {
    val time: TimeFormat by lazy { TimeFormat(timezone) }
    /** 端侧模式（大脑 = 云端 / 本机）：页面由手机上的本机后端回答，只有家里能做的入口（专家建议等）不显示。 */
    val onDevice: Boolean get() = serverUrl.contains("hearth.local")

    /** 访客模式（没配对、没有家里的地址）：对话直接走手机上的云端千问，不存在「还没连上家里」这回事。 */
    val guest: Boolean get() = serverUrl.isEmpty()
}

val LocalSessionUi = compositionLocalOf<SessionUi> { error("SessionUi 未提供：需要在登录后的界面中使用") }
