package com.hearth.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R06 M7 B-12：专家建议 DTO 解析对拍。正例（contracts/advice/examples 下非 invalid- 开头的 json）
 * 必须全部解析成功、summary 非空、视角数落在 3–5、计划至少一步；反例（invalid- 开头）只要求「不崩」——
 * 校验与拒绝是服务端的事，App 只负责能解就画、解不了就跳过。
 *
 * 样例是引擎输入的 AdviceInput（不带 version / disciplines 等 Hearth 补全字段），用 parseVersion 直接吃。
 * 工作目录为 Gradle 单测默认的模块目录（core/model），examples 在仓库根 contracts 下，相对路径上溯四级。
 */
class AdviceParseTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun examplesDir(): File {
        val abs = File("../../../../contracts/advice/examples").absoluteFile
        assertTrue("找不到样例目录：cwd=${File(".").absolutePath} 解析到 ${abs.path}", abs.isDirectory)
        return abs
    }

    private fun parseFile(f: File): JsonObject? = json.parseToJsonElement(f.readText()) as? JsonObject

    @Test
    fun positivesAllParseAndKeepStructure() {
        val positives = examplesDir().listFiles { f -> f.extension == "json" && !f.name.startsWith("invalid-") }
            ?.sortedBy { it.name }
            .orEmpty()
        assertTrue("正例目录为空", positives.isNotEmpty())
        for (f in positives) {
            val v = AdviceParser.parseVersion(parseFile(f))
            assertNotNull("正例应解析成功：${f.name}", v)
            if (v == null) continue
            assertTrue("summary 应非空：${f.name}", v.summary.isNotBlank())
            assertTrue("视角数应在 3–5：${f.name}=${v.perspectives.size}", v.perspectives.size in 3..5)
            assertTrue("每个视角应有要点：${f.name}", v.perspectives.all { it.points.isNotEmpty() })
            assertTrue("计划至少一步：${f.name}", v.plan.isNotEmpty())
            assertTrue("因为至少一条：${f.name}", v.because.isNotEmpty())
        }
    }

    @Test
    fun negativesDoNotCrash() {
        val negatives = examplesDir().listFiles { f -> f.name.startsWith("invalid-") }?.sortedBy { it.name }.orEmpty()
        assertTrue("反例目录为空", negatives.isNotEmpty())
        for (f in negatives) {
            AdviceParser.parseVersion(parseFile(f)) // 不抛异常即通过（解出 null 或残缺都允许）
        }
    }

    @Test
    fun tripExampleHasActionableStepAndRisk() {
        val v = AdviceParser.parseVersion(parseFile(File(examplesDir(), "trip-november.json")))
        assertNotNull(v)
        if (v == null) return
        assertTrue("应有可一键执行的步骤", v.plan.any { it.actionable })
        assertTrue("health 视角应带风险提示", v.perspectives.any { it.discipline == "health" && it.risk != null })
        assertEquals("取舍两侧应是专业 id", 2, v.tradeoffs.first().between.size)
        assertTrue("证据应落地", v.evidence.isNotEmpty())
    }

    @Test
    fun viewEnvelopeParsesWithInjectedFields() {
        val obj = json.parseToJsonElement(
            """
            {
              "id": "adv_x", "status": "ready", "version": 2, "stale": true, "conversationId": "cnv_x",
              "subject": {"kind": "matter", "id": "mat_1", "title": "11 月出行"},
              "versions": [{"version": 2, "createdAt": "2026-10-01", "changeNote": "改了预算"}],
              "current": {"version": 2, "summary": "错峰更省", "because": ["你只有四天年假"],
                "perspectives": [{"discipline": "travel", "headline": "比价", "points": ["提前 45 天"]}],
                "tradeoffs": [{"between": ["finance", "travel"], "text": "省钱要多两小时"}],
                "plan": [{"step": "订机票", "who": "me", "do": {"kind": "tool", "name": "reminder_create", "args": {}}}],
                "disciplines": [{"id": "health", "label": "健康", "regulated": true}], "createdAt": "2026-10-01"}
            }
            """.trimIndent(),
        ) as JsonObject
        val view = AdviceParser.parseView(obj)
        assertNotNull(view)
        if (view == null) return
        assertEquals("adv_x", view.id)
        assertEquals("ready", view.status)
        assertTrue("stale 应为 true", view.stale)
        assertEquals(2, view.version)
        assertEquals(1, view.versions.size)
        assertEquals("健康", view.current?.disciplines?.firstOrNull()?.label)
        assertTrue("受监管专业应落地", view.current?.disciplines?.firstOrNull()?.regulated == true)
        assertTrue("计划步骤应可执行", view.current?.plan?.firstOrNull()?.actionable == true)
    }

    @Test
    fun missingIdOrConversationIsUnparsable() {
        val obj = json.parseToJsonElement("""{"status": "ready", "version": 1}""") as JsonObject
        assertEquals(null, AdviceParser.parseView(obj))
    }
}
