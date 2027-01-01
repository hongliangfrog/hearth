package com.hearth.core.model

import kotlinx.coroutines.flow.Flow

/**
 * 端侧大模型接口（P2 实现，见 docs/ARCHITECTURE.md 12.5 与 docs/ANDROID.md 8.5）。
 *
 * 约束：端侧模型只读本机缓存、只写待同步队列，不直接执行任何写操作。
 * 所有写操作回到家里的 Hearth 主机后，仍由授权模块决定。
 */
interface OnDeviceLlm {
    val modelId: String

    suspend fun isReady(): Boolean

    /** 流式生成。取消收集即停止推理。 */
    fun generate(prompt: String, maxTokens: Int): Flow<String>
}
