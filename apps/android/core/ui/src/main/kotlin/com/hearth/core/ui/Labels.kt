package com.hearth.core.ui

import com.hearth.core.model.Repeat
import com.hearth.core.model.Zone

fun Repeat.label(): String? = when (this) {
    Repeat.None -> null
    Repeat.Daily -> "每天"
    Repeat.Weekly -> "每周"
    Repeat.Monthly -> "每月"
    Repeat.Yearly -> "每年"
}

fun Zone.label(): String = when (this) {
    Zone.Home -> "家里"
    Zone.Device -> "手机"
    Zone.SelfRemote -> "自有服务器"
    Zone.Cloud -> "云端"
}

/** 引擎 ID 的展示名。未知引擎直接显示 ID。 */
fun engineLabel(id: String): String = when (id) {
    "hermes" -> "Hermes"
    "dsh" -> "DeepSeek Harness"
    "device" -> "手机上的管家"
    "butler" -> "管家"
    "butler-think" -> "管家 · 深度思考"
    else -> id
}
