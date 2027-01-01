package com.hearth.core.signals.device

import android.content.Context
import com.hearth.core.data.brain.Extractors
import com.hearth.core.data.brain.ValueMetrics
import com.hearth.core.signals.SmsBackfill
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.ZonedDateTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * V1 基线（错过截止的比例）：用手机短信库里最近 90 天的账单类短信回算，
 * 出现"逾期 / 滞纳 / 欠费"字样的占全部账单类短信的比例。只算一次，之后拿来对比"用了管家以后有没有变好"。
 * 需要短信读取权限；没有权限就不算（宁可没有基线，也不编一个）。
 */
@Singleton
class V1Baseline @Inject constructor(@ApplicationContext private val context: Context, private val metrics: ValueMetrics) {
    suspend fun run(): String {
        if (metrics.baseline("v1") != null) return "V1 基线已存在"
        val sms = runCatching { SmsBackfill.read(context, 90, 600) }.getOrDefault(emptyList())
        if (sms.size < 10) return "短信不足或没有读取权限，暂不能算 V1 基线"
        val now = ZonedDateTime.now()
        var bills = 0
        var late = 0
        for (s in sms) {
            val ex = Extractors.extract(s.text, "sms", s.sender, now).firstOrNull { it.mkind == "bill" } ?: continue
            bills++
            if (Regex("逾期|滞纳|欠费|已停").containsMatchIn(s.text)) late++
        }
        if (bills < 3) return "账单类短信太少（$bills 条），不足以算基线"
        val rate = late.toDouble() / bills
        metrics.setBaseline("v1", rate, "近 90 天账单类短信 $bills 条，其中逾期欠费类 $late 条")
        return "V1 基线：${(rate * 100).toInt()}%（$late/$bills）"
    }
}
