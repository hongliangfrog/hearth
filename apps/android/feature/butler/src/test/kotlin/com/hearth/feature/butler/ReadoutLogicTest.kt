package com.hearth.feature.butler

import com.hearth.core.model.StewardRun
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReadoutLogicTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = Instant.parse("2026-10-07T06:00:00Z")

    private fun run(id: String, at: String, obs: Int = 0, calls: Int = 0, status: String = "done", summary: String? = null) =
        StewardRun(id = id, trigger = "wake", observations = obs, toolCalls = calls, summary = summary, status = status, startedAt = at)

    @Test fun `没有运行记录不显示`() {
        assertNull(readoutOf(emptyList(), now, zone))
    }

    @Test fun `取最新一条`() {
        val r = readoutOf(
            listOf(run("a", "2026-10-07T01:00:00Z", obs = 1), run("b", "2026-10-07T05:30:00Z", obs = 7, calls = 2)),
            now,
            zone,
        )!!
        assertEquals("这一轮读了 7 条新内容", r.headline)
        assertEquals("读了 7 条，动手 2 次", r.detail)
        assertEquals("30 分钟前", r.whenText)
        assertEquals("done", r.status)
    }

    @Test fun `有总结时用总结`() {
        val r = readoutOf(listOf(run("a", "2026-10-07T05:59:40Z", obs = 3, summary = "记了 2 笔账")), now, zone)!!
        assertEquals("记了 2 笔账", r.detail)
        assertEquals("刚刚", r.whenText)
    }

    @Test fun `没读到东西是空闲`() {
        val r = readoutOf(listOf(run("a", "2026-10-07T04:00:00Z", obs = 0)), now, zone)!!
        assertEquals("idle", r.status)
        assertEquals("没有新东西", r.statusLabel)
    }

    @Test fun `失败和进行中`() {
        assertEquals("failed", readoutOf(listOf(run("a", "2026-10-07T05:00:00Z", status = "failed")), now, zone)!!.status)
        assertEquals("running", readoutOf(listOf(run("a", "2026-10-07T05:00:00Z", status = "running")), now, zone)!!.status)
    }

    @Test fun `跨天显示日期`() {
        val r = readoutOf(listOf(run("a", "2026-10-05T04:30:00Z", obs = 1)), now, zone)!!
        assertEquals("10月5日 12:30", r.whenText)
    }

    @Test fun `今天较早显示时刻`() {
        val r = readoutOf(listOf(run("a", "2026-10-07T00:30:00Z", obs = 1)), now, zone)!!
        assertEquals("今天 08:30", r.whenText)
    }
}
