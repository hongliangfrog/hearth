package com.hearth.core.data.repository

import com.hearth.core.model.AdviceBadgeDto
import com.hearth.core.model.AdviceOpenDto
import com.hearth.core.model.AdviceParser
import com.hearth.core.model.AdviceViewDto
import com.hearth.core.model.HearthException
import com.hearth.core.network.AdviceSubjectBody
import com.hearth.core.network.AdviceOpenBody
import com.hearth.core.network.AdvicePlanResult
import com.hearth.core.network.HearthApi
import com.hearth.core.network.apiCall
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/*
 * 专家建议数据层（R06 M7 B-12）。四个方法对应 routes/advice.ts 的四个端点，
 * 深嵌套的建议体在核心用 AdviceParser 手动解析（与卡片同一套「能解就画、解不了就跳过」的策略）。
 */

/** 引用一个对象：非 topic 带 id，topic 带 title（服务端 subjectRefSchema 是 strict）。 */
data class AdviceSubjectRef(val kind: String, val id: String? = null, val title: String? = null) {
    /** summary 批量查询用的键：kind:id（topic 用 kind:title，与徽标 id 字段一致）。 */
    fun summaryToken(): String = if (kind == "topic") "topic:${title.orEmpty()}" else "$kind:${id.orEmpty()}"
    fun badgeKey(): String = summaryToken()
}

@Singleton
class AdviceRepository @Inject constructor(
    private val api: HearthApi,
    private val json: Json,
) {
    /** 打开（必要时生成）某对象的建议。refresh=true 强制重新生成一版。 */
    suspend fun open(ref: AdviceSubjectRef, refresh: Boolean = false): Result<AdviceOpenDto> =
        apiCall(json) {
            val r = api.openAdvice(AdviceOpenBody(AdviceSubjectBody(ref.kind, ref.id, ref.title), if (refresh) true else null))
            AdviceOpenDto(r.adviceId, r.conversationId, r.status, r.version, r.stale, r.taskId)
        }

    /** 读某一版建议；解不了（缺 id/conversationId）当作失败上抛，界面据此显示错误态。 */
    suspend fun view(id: String, version: Int? = null): Result<AdviceViewDto> =
        apiCall(json) {
            AdviceParser.parseView(api.adviceView(id, version))
                ?: throw HearthException("advice_unparseable", "这份建议读不出来，稍后再试")
        }

    /** 列表徽标：一次批量查 ≤50 个对象，返回 键→徽标；未生成建议的对象不在表里。 */
    suspend fun badges(refs: List<AdviceSubjectRef>): Result<Map<String, AdviceBadgeDto>> =
        apiCall(json) {
            val subjects = refs.map { it.summaryToken() }.distinct().take(50).joinToString(",")
            if (subjects.isBlank()) emptyMap()
            else api.adviceSummary(subjects).items.associate {
                "${it.kind}:${it.id}" to AdviceBadgeDto(it.kind, it.id, it.adviceId, it.status, it.version, it.stale)
            }
        }

    /** 一键执行行动计划第 index 步；result 是回写文案（渲染前过 TextSanitizer）。 */
    suspend fun runPlan(id: String, index: Int): Result<AdvicePlanResult> =
        apiCall(json) { api.runAdvicePlan(id, index) }
}
