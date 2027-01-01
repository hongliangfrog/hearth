package com.hearth.core.data.agent

/**
 * 出厂默认的直连云端模型（docs/ANDROID.md「打开即用」）：
 * App 未配对、未做过任何设置时，对话直接用这把千问——打开就能聊，不必先连接家里主机。
 *
 * Key 由 app 模块从 local.properties（gitignored）经 BuildConfig 注入；没有内置 Key 时为 null，
 * 此时用户仍可在「手机直连云端」设置里自己填。
 */
data class DefaultCloudModel(val config: CloudModelConfig, val apiKey: String?)
