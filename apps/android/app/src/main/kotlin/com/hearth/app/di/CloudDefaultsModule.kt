package com.hearth.app.di

import com.hearth.app.BuildConfig
import com.hearth.core.data.agent.CloudModelConfig
import com.hearth.core.data.agent.DefaultCloudModel
import com.hearth.core.data.agent.KeyVeil
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * 出厂默认的直连模型（docs/ANDROID.md「打开即用」）：
 * 未配对、未设置时，对话默认走内置的千问 qwen3.8-flash。
 * Key 与接入地址都来自 local.properties（gitignored，经 BuildConfig 注入）：
 * `hearth.qwenApiKey` + `hearth.qwenBaseUrl`。两者必须成对——百炼的按量 / Coding Plan /
 * Token Plan 是三套隔离的凭证，Key 配错地址直接 401（实测），所以地址不能写死在这里。
 * 地址留空时退回按量付费的通用端点，行为与不配 `hearth.qwenBaseUrl` 时一致。
 * BuildConfig 里的 Key 是遮挡过的（[KeyVeil]），这里还原。
 */
@Module
@InstallIn(SingletonComponent::class)
object CloudDefaultsModule {
    private const val PAY_AS_YOU_GO_BASE = "https://dashscope.aliyuncs.com/compatible-mode/v1"

    @Provides
    @Singleton
    fun defaultCloudModel(): DefaultCloudModel {
        val key = KeyVeil.open(BuildConfig.HEARTH_QWEN_KEY_VEILED)
        return DefaultCloudModel(
            config = CloudModelConfig(
                enabled = key != null,
                baseUrl = BuildConfig.HEARTH_QWEN_BASE.ifBlank { PAY_AS_YOU_GO_BASE },
                model = "qwen3.8-flash",
                provider = "dashscope",
                hasKey = key != null,
            ),
            apiKey = key,
        )
    }
}
