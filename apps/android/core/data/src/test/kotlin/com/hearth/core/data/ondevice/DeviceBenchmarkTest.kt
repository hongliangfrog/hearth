package com.hearth.core.data.ondevice

import com.hearth.core.model.OnDeviceLlm
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** D-0 基准协议的纯逻辑（docs/shengji/UPGRADE_REQUIREMENTS.md D-0）：假时钟驱动，不依赖真机。 */
class DeviceBenchmarkTest {

    /** 假模型：每个增量间隔一个固定的假时钟步长。 */
    private class FakeLlm(private val chunks: Int, private val stepMs: Long) : OnDeviceLlm {
        override val modelId = "fake-1b"
        override suspend fun isReady() = true
        override fun generate(prompt: String, maxTokens: Int): Flow<String> = flow {
            repeat(chunks) { i ->
                emit("块${i} ")
                kotlinx.coroutines.delay(1) // 让 flow 真正流动
            }
        }
    }

    @Test
    fun reportsFirstTokenAndSpeed() = runTest {
        var clock = 0L
        val llm = FakeLlm(chunks = 12, stepMs = 100)
        val r = DeviceBenchmark.run(llm, now = { clock += 100; clock })
        assertEquals(3, r.runs.size)
        for (run in r.runs) {
            assertTrue(run.firstTokenMs > 0)
            assertEquals(12, run.outputChars)
            assertTrue(run.approxTokensPerSecond > 0f)
        }
        assertEquals("fake-1b", r.modelId)
    }

    @Test
    fun passCriteriaMatchDocThresholds() {
        // 达标判定与 D-0 文档一致：8GB 机型首字 <1.5s、≥12 tokens/s
        val fast = DeviceBenchmark.Result(
            "m",
            listOf(DeviceBenchmark.Run("短对话", 10, 10, firstTokenMs = 1_200, totalMs = 2_000, approxTokensPerSecond = 14f)),
        )
        assertTrue(fast.passes(ramGb = 8))
        val slow = DeviceBenchmark.Result(
            "m",
            listOf(DeviceBenchmark.Run("短对话", 10, 10, firstTokenMs = 2_000, totalMs = 3_000, approxTokensPerSecond = 10f)),
        )
        assertFalse(slow.passes(ramGb = 8))
        // 低配机型阈值放宽
        assertTrue(slow.passes(ramGb = 6))
    }
}
