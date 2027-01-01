package com.hearth.core.data.ondevice

import com.hearth.core.model.OnDeviceLlm
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.fold

/**
 * 端侧推理基准（docs/shengji/UPGRADE_REQUIREMENTS.md D-0）：把「换运行时要实测」变成按一下就出数。
 *
 * 协议（docs/shengji/D0_ONDEVICE_BENCHMARK.md）：
 *   用 3 个固定负载（短对话 / 长输入 / 工具 JSON）各跑一次，报告
 *   首字延迟、生成速度（近似 tokens/s）、总耗时。选型标准：
 *   8GB 机型 1.7B Q4 首字 < 1.5s、生成 ≥ 12 tokens/s、可用内存内不崩。
 */
object DeviceBenchmark {

    data class Run(
        val name: String,
        val inputChars: Int,
        val outputChars: Int,
        /** 从开始到第一个增量（首字） */
        val firstTokenMs: Long,
        val totalMs: Long,
        /** 近似 tokens/s：增量块数 × 1000 / 生成毫秒（块数 ≈ token 数，含标点合并误差） */
        val approxTokensPerSecond: Float,
    )

    data class Result(val modelId: String, val runs: List<Run>) {
        val worstFirstTokenMs: Long get() = runs.maxOf { it.firstTokenMs }
        val worstTokensPerSecond: Float get() = runs.minOf { it.approxTokensPerSecond }
        fun passes(ramGb: Int): Boolean {
            val firstTokenLimit = if (ramGb >= 8) 1_500L else 2_500L
            val speedLimit = if (ramGb >= 8) 12f else 6f
            return worstFirstTokenMs <= firstTokenLimit && worstTokensPerSecond >= speedLimit
        }
    }

    private val CASES = listOf(
        "短对话" to Pair("帮我把明天的提醒改到下午三点", 64),
        "长输入" to Pair(
            "这是这个月的账单记录：" + "餐饮 35 元；".repeat(40) + "帮我总结一句",
            96,
        ),
        "工具 JSON" to Pair(
            "把「提醒我交物业费」解析成 {\"tool\":\"reminder_create\",\"args\":{\"title\":\"交物业费\",\"due\":\"…\"}} 的格式，只输出 JSON",
            96,
        ),
    )

    /** 跑完整协议。now 可注入假时钟供测试；真机直接调用。 */
    suspend fun run(
        llm: OnDeviceLlm,
        now: () -> Long = { System.currentTimeMillis() },
    ): Result {
        val runs = CASES.map { (name, pair) ->
            val (prompt, maxTokens) = pair
            var firstTokenMs = -1L
            var chunks = 0
            val started = now()
            var ended = started
            llm.generate(prompt, maxTokens)
                .onEach {
                    if (firstTokenMs < 0) firstTokenMs = now() - started
                    chunks++
                    ended = now()
                }
                .fold(0) { acc, _ -> acc + 1 }
            Run(
                name = name,
                inputChars = prompt.length,
                outputChars = chunks,
                firstTokenMs = firstTokenMs.coerceAtLeast(0),
                totalMs = ended - started,
                approxTokensPerSecond = if (ended - started > 0) chunks * 1000f / (ended - started) else 0f,
            )
        }
        return Result(llm.modelId, runs)
    }
}
