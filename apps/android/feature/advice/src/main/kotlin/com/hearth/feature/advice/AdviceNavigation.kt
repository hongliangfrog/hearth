package com.hearth.feature.advice

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import kotlinx.serialization.Serializable

/** 建议页路由：绑定一个对象（kind/id 或 kind/title）。 */
@Serializable
data class AdviceDestination(val kind: String, val id: String? = null, val title: String? = null)

/**
 * 「继续讨论 / 问题胶囊」交给外壳的导航载荷：除了会话与预填，还带上建议对象与版号，
 * 供会话页顶部横幅「正在讨论：… · 第 N 版」与「查看建议」回跳使用（R06 M7 B-13）。
 */
data class AdviceDiscuss(
    val conversationId: String,
    val prefill: String?,
    val kind: String,
    val id: String?,
    val title: String,
    val version: Int,
)

/**
 * 注册建议页。「继续讨论」与问题胶囊走 [onDiscuss]（打开绑定会话，可预填一句话）；
 * 返回走 [onBack]；「查看这类对象」等跳转由外层导航器处理，这里不越界依赖别的 feature。
 */
fun NavGraphBuilder.adviceScreen(
    onBack: () -> Unit,
    onDiscuss: (AdviceDiscuss) -> Unit,
) {
    composable<AdviceDestination> {
        AdviceRoute(onBack = onBack, onDiscuss = onDiscuss)
    }
}
