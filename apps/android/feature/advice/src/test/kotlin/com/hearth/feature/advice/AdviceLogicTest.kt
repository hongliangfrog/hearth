package com.hearth.feature.advice

import com.hearth.core.model.AdvicePlanStepDto
import com.hearth.core.model.AdviceSubjectDto
import com.hearth.core.model.AdviceVersionDto
import com.hearth.core.model.AdviceViewDto
import com.hearth.core.model.DisciplineMetaDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/*
 * 建议页纯逻辑对拍（R06 M7 B-14）：轮询节奏、阶段判定、可执行步挑选、中文标签。
 * 不起 ViewModel、不连网络，直接喂 AdviceViewDto。
 */

private fun view(
    status: String,
    current: AdviceVersionDto? = null,
) = AdviceViewDto(
    id = "a1",
    subject = AdviceSubjectDto(kind = "matter", id = "m1", title = "冬天去哪玩"),
    status = status,
    version = current?.version ?: 0,
    stale = false,
    versions = emptyList(),
    current = current,
    conversationId = "c1",
    error = null,
)

private fun version(plan: List<AdvicePlanStepDto>) = AdviceVersionDto(
    version = 1,
    summary = "结论",
    because = emptyList(),
    perspectives = emptyList(),
    tradeoffs = emptyList(),
    plan = plan,
    questions = emptyList(),
    evidence = emptyList(),
    disciplines = emptyList(),
    disclaimer = null,
    changeNote = null,
    createdAt = "2026-10-11T00:00:00Z",
)

class AdviceLogicTest {
    @Test
    fun generatingIsNotTerminalOthersAre() {
        assertFalse(isTerminalStatus("generating"))
        assertTrue(isTerminalStatus("ready"))
        assertTrue(isTerminalStatus("failed"))
    }

    @Test
    fun pollTimesOutAtThreeMinutes() {
        assertFalse(pollTimedOut(ADVICE_POLL_TIMEOUT_MS - 1))
        assertTrue(pollTimedOut(ADVICE_POLL_TIMEOUT_MS))
        assertTrue(pollTimedOut(ADVICE_POLL_TIMEOUT_MS + 1000))
    }

    @Test
    fun keepPollingWhileGeneratingAndNotTimedOut() {
        assertTrue(shouldKeepPolling(view("generating"), elapsedMs = 0))
        assertTrue(shouldKeepPolling(null, elapsedMs = 0))
        assertFalse(shouldKeepPolling(view("ready"), elapsedMs = 0))
        // 超时后即使还在生成也停
        assertFalse(shouldKeepPolling(view("generating"), elapsedMs = ADVICE_POLL_TIMEOUT_MS))
    }

    @Test
    fun phaseForViewMapsStatusToPhase() {
        assertEquals(AdvicePhase.Skeleton, phaseForView(view("generating"), timedOut = false))
        assertEquals(AdvicePhase.Failed, phaseForView(view("generating"), timedOut = true))
        assertEquals(AdvicePhase.Ready, phaseForView(view("ready", current = version(emptyList())), timedOut = false))
        assertEquals(AdvicePhase.Failed, phaseForView(view("failed"), timedOut = false))
        assertEquals(AdvicePhase.Failed, phaseForView(null, timedOut = false))
    }

    @Test
    fun actionableStepsKeepOnlyToolAndBatch() {
        val plan = listOf(
            AdvicePlanStepDto(step = "第一步", who = "me", due = null, doKind = "tool"),
            AdvicePlanStepDto(step = "想想", who = "me", due = null, doKind = "think"),
            AdvicePlanStepDto(step = "批量", who = "butler", due = null, doKind = "batch"),
        )
        assertEquals(listOf(0, 2), actionableStepIndexes(view("ready", current = version(plan))))
        assertTrue(actionableStepIndexes(view("generating")).isEmpty())
    }

    @Test
    fun subjectAndWhoLabels() {
        assertEquals("事务", subjectKindLabel("matter"))
        assertEquals("话题", subjectKindLabel("topic"))
        assertEquals("这件事", subjectKindLabel("unknown"))
        assertEquals("管家", whoLabel("butler"))
        assertEquals("家人", whoLabel("family"))
        assertEquals("你", whoLabel("me"))
    }

    @Test
    fun disciplineMetaDtoConstructible() {
        // 仅确保 DTO 构造可用，配色在 Screen 侧固定映射
        val meta = DisciplineMetaDto(id = "travel", label = "旅行规划", regulated = false)
        assertEquals("travel", meta.id)
    }
}
