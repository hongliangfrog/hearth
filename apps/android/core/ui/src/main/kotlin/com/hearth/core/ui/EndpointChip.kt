package com.hearth.core.ui

/*
 * 顶栏的「在哪里办」标记（docs/R05_PLAN.md W11.1，任务 17.2）。
 *
 * 主人必须随时看得见这一轮是谁在处理：家里、本机，还是没连上。
 * 这里只有界面，没有 I/O —— 数据由 app 模块通过 LocalEndpoint 注入，
 * core:ui 因此不必依赖 core:data（模块独立，铁律 R7）。
 */

import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.HelpOutline
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import com.hearth.core.designsystem.component.Tag
import com.hearth.core.designsystem.theme.HearthTheme

/** 端点的展示信息。kind："home" / "local" / ""（空 = 还没连上任何端点）。 */
data class EndpointView(
    val kind: String = "",
    /** 被挡时的原因，非空就原样给主人看（不静默换端点） */
    val blockedReason: String? = null,
    /** 这个端点处理时会不会把内容送到云端模型（隐私提示） */
    val sendsToCloud: Boolean = false,
    /**
     * 本会话是否已经发起过至少一轮请求（R06 B-1，修 DELIVERY_PLAN B-P0-1）。
     * kind=="" 且还没发生过第一轮时显示「待命」，只有请求真的失败（有轮次却没端点）才显示「还没连上」。
     */
    val hasTurn: Boolean = false,
) {
    val label: String
        get() = when (kind) {
            "home" -> "在家里办"
            "local" -> "在本机办"
            else -> if (hasTurn) "还没连上" else "待命"
        }

    /** 短字，用于宽度不够的位置。 */
    val shortLabel: String
        get() = when (kind) {
            "home" -> "家里"
            "local" -> "本机"
            else -> if (hasTurn) "离线" else "待命"
        }

    val icon: ImageVector
        get() = when (kind) {
            "home" -> Icons.Rounded.Home
            "local" -> Icons.Rounded.PhoneAndroid
            else -> Icons.Rounded.HelpOutline
        }
}

val LocalEndpoint = staticCompositionLocalOf { EndpointView() }

/**
 * 端点标记。被挡时换成警示色，文字仍然说清楚是哪个端点（状态不只靠颜色表达）。
 * @param onClick 点一下进「运行位置」设置；为 null 时不可点
 * @param hasTurn 调用方传入「本会话是否已有轮次」，覆盖注入视图里的同名字段（R06 B-1）；为 null 时沿用 view
 */
@Composable
fun EndpointChip(
    modifier: Modifier = Modifier,
    view: EndpointView = LocalEndpoint.current,
    onClick: (() -> Unit)? = null,
    hasTurn: Boolean? = null,
) {
    val effective = if (hasTurn != null && hasTurn != view.hasTurn) view.copy(hasTurn = hasTurn) else view
    val s = HearthTheme.semantic
    val container = when {
        effective.blockedReason != null -> MaterialTheme.colorScheme.errorContainer
        effective.kind == "local" -> s.cloudContainer
        effective.kind == "home" -> s.safeContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val content = when {
        effective.blockedReason != null -> MaterialTheme.colorScheme.onErrorContainer
        effective.kind == "local" -> s.cloud
        effective.kind == "home" -> s.safe
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val clickableModifier = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier
    Tag(effective.label, modifier.then(clickableModifier), effective.icon, container, content)
}

/** 「在哪里办」的一行说明，设置页与诊断页共用（需求 17.4）。 */
@Composable
fun EndpointHint(view: EndpointView, modifier: Modifier = Modifier) {
    val text = when {
        view.blockedReason != null -> view.blockedReason
        view.kind == "local" && view.sendsToCloud -> "这一轮在手机上的 Hearth 处理，它的模型在云端"
        view.kind == "local" -> "这一轮在手机上的 Hearth 处理"
        view.kind == "home" -> "这一轮在家里的 Hearth 处理"
        view.hasTurn -> "还没连上任何 Hearth，连上以后这里会告诉你谁在处理"
        else -> "管家待命，发一句话就开始处理"
    }
    Text(text, style = MaterialTheme.typography.bodySmall, modifier = modifier)
}
