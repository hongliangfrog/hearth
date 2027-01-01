package com.hearth.core.data.ondevice

import android.content.Context
import com.hearth.core.model.OnDeviceLlm
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.ServiceLoader
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 端侧推理运行时的注册点（docs/shengji/UPGRADE_REQUIREMENTS.md D-1）。
 *
 * 抽象在 `core/model/OnDeviceLlm`。具体运行时（MNN-LLM / LiteRT-LM / llama.cpp JNI）以独立实现提供，
 * 通过 Java ServiceLoader 注册：实现模块在自己的 jar 里放
 * `META-INF/services/com.hearth.core.data.ondevice.OnDeviceRuntime` 文件即可被加载，
 * App 主工程不必依赖任何推理库——没有实现时一切照旧（ holder.isReady() == false）。
 *
 * 选型基准（D-0）：8GB 机型 1.7B Q4 首字 < 1.5s、生成 ≥ 12 tokens/s；接口不动，换运行时不改业务。
 */
interface OnDeviceRuntime {
    /** 运行时标识，例如 mnn / litert / llama-cpp */
    val id: String

    /** 能否加载指定模型文件（运行时自检：ABI、文件格式） */
    fun supports(modelFile: String): Boolean

    /** 加载模型；失败返回 null（实现里记自己的日志） */
    fun create(context: Context, modelFile: String): OnDeviceLlm?
}

/** 没有任何运行时实现时的默认状态：永远不就绪。 */
@Singleton
class OnDeviceLlmHolder @Inject constructor(
    @ApplicationContext private val context: Context,
    private val models: DeviceModelManager,
) {
    private val runtimes: List<OnDeviceRuntime> by lazy {
        ServiceLoader.load(OnDeviceRuntime::class.java).toList()
    }

    val runtimeIds: List<String> get() = runtimes.map { it.id }

    /** 当前已就绪的端侧模型；null 表示不可用（未安装运行时或未下载模型）。 */
    suspend fun current(): OnDeviceLlm? {
        if (runtimes.isEmpty()) return null
        val file = models.installedFile() ?: return null
        for (r in runtimes) {
            if (!r.supports(file.absolutePath)) continue
            val llm = runCatching { r.create(context, file.absolutePath) }.getOrNull()
            if (llm != null && runCatching { llm.isReady() }.getOrDefault(false)) return llm
        }
        return null
    }
}
