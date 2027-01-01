package com.hearth.core.data.agent

import com.hearth.core.data.knowledge.Chunk
import com.hearth.core.data.knowledge.Hit
import com.hearth.core.data.knowledge.usableHits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThinkFilterTest {
    private fun stream(vararg parts: String): String { val f = ThinkFilter(); return parts.joinToString("") { f.feed(it) } + f.flush() }

    @Test fun dropsLeakedMarker() {
        assertEquals("", stream("[思考过程", "——内部推理，请勿朗读或引用]"))
        assertEquals("你想让我处理哪件事？", stream("[思考过程——内部推理]", "你想让我", "处理哪件事？"))
        assertEquals("好的", stream("<think>先想想", "再说</think>", "好的"))
    }

    @Test fun keepsNormalText() {
        assertEquals("[1] 不是标记", stream("[1] 不是", "标记"))
        assertEquals("今天没有提醒。", stream("今天", "没有提醒。"))
        assertEquals("思考过程很重要", ThinkFilter.clean("思考过程很重要"))
    }

    @Test fun claimWithoutAction() {
        assertTrue(ThinkFilter.claimsUnbackedWrite("好的，已把\"取快递\"标记为办完。", anyWriteSucceeded = false))
        assertFalse(ThinkFilter.claimsUnbackedWrite("好的，已把\"取快递\"标记为办完。", anyWriteSucceeded = true))
        assertFalse(ThinkFilter.claimsUnbackedWrite("没办成：提醒时间已经过去了。", anyWriteSucceeded = false))
        assertFalse(ThinkFilter.claimsUnbackedWrite("你明天 9 点有一个提醒：交物业费。", anyWriteSucceeded = false))
        // 20261105 回放：一个工具都没调，回答「两件事，都记下了」
        assertTrue(ThinkFilter.claimsUnbackedWrite("两件事，都记下了：回执周五前交。", anyWriteSucceeded = false))
        // 回放 t-matter_update-5：只口头答应「不用办了」，事项其实没改
        assertTrue(ThinkFilter.claimsUnbackedWrite("好的，那这件事就不用办了。", anyWriteSucceeded = false))
        assertFalse(ThinkFilter.claimsUnbackedWrite("好的，那这件事就不用办了。", anyWriteSucceeded = true))
    }

    @Test fun keywordFallbackWhenNoVector() {
        val c = Chunk("c", "journal", "日记", "2025-01-01", "private", "护照放在书房抽屉", 0)
        val weak = Hit(c, 0.3, "关键词", matched = 1, strong = false)
        assertEquals(0, usableHits(listOf(weak), haveVector = true).size)
        assertEquals(1, usableHits(listOf(weak), haveVector = false).size)
        assertEquals(0, usableHits(listOf(weak.copy(matched = 0)), haveVector = false).size)
    }

    @Test fun trailingOfferIsDropped() {
        // 走查第 6 句：答完了还要追一句客套
        assertEquals("没找到——你的提醒、事项和备忘里都没有给妈打电话这件事。",
            ThinkFilter.stripTrailingOffer("没找到——你的提醒、事项和备忘里都没有给妈打电话这件事。要不要我现在帮你建一个？"))
        assertEquals("明天 08:00。", ThinkFilter.stripTrailingOffer("明天 08:00。\n需要的话我可以提前十分钟再叫你。"))
        // 只有这一句：那是在正经问主人，不动
        assertEquals("要不要我帮你建一个？", ThinkFilter.stripTrailingOffer("要不要我帮你建一个？"))
        // 「要不要」在中间、不在结尾：不动
        val mid = "要不要换电脑看预算。我建议先等双十一。"
        assertEquals(mid, ThinkFilter.stripTrailingOffer(mid))
        // 提议后面还跟一句「你说一声我就建」；提议长一点（电脑端回放 20261101）
        assertEquals("现在去换正合适。", ThinkFilter.stripTrailingOffer("现在去换正合适。\n\n要不要我帮你把这件事建成有截止提醒的事项（比如定在11月中旬前办完）？你说一声我就建。"))
        // 最后一句的后半句是提议：只去掉后半句
        assertEquals("电费要你在支付 App 里自己交。", ThinkFilter.stripTrailingOffer("电费要你在支付 App 里自己交；需要的话我可以把金额和户号起草好给你看。"))
    }

    @Test fun `群里说放进小结了却没调工具`() {
        assertTrue(ThinkFilter.claimsProposal("28元，午饭。记进小结了。", anyWriteSucceeded = false))
        assertFalse(ThinkFilter.claimsProposal("28元，午饭。记进小结了。", anyWriteSucceeded = true))
        assertFalse(ThinkFilter.claimsProposal("这件还没放进小结，你定了时间我再提。", anyWriteSucceeded = false))
        assertFalse(ThinkFilter.claimsProposal("这个月花了 3260 元。", anyWriteSucceeded = false))
    }

    @Test fun `同一个写工具调两次：同一件事才拦`() {
        fun o(vararg p: Pair<String, String>) = kotlinx.serialization.json.JsonObject(p.associate { it.first to kotlinx.serialization.json.JsonPrimitive(it.second) })
        assertFalse(WriteSame.same("matter_upsert", o("title" to "交秋游费 120 元"), o("title" to "签好秋游回执交给老师")))
        assertTrue(WriteSame.same("matter_upsert", o("title" to "交物业费"), o("title" to "交物业费 2380 元")))
        assertTrue(WriteSame.same("txn_add", o("amount" to "28", "merchant" to "午饭"), o("amount" to "28", "merchant" to "午饭 牛肉面")))
        assertFalse(WriteSame.same("txn_add", o("amount" to "28", "merchant" to "午饭"), o("amount" to "35", "merchant" to "晚饭")))
        assertTrue(WriteSame.same("home_robot", o("action" to "clean"), o("action" to "stop"))) // 没有可比的字段：按同一件事算
        // 破折号后面跟提议
        assertEquals("这顿在家做比出去吃省。", ThinkFilter.stripTrailingOffer("这顿在家做比出去吃省——这两笔交完要不要我按你平时的开销排一下先后？"))
        // 「要我…吗？」也是提议；「要我说，…」是在下结论，不动
        assertEquals("中午回市区吃饭休息。", ThinkFilter.stripTrailingOffer("中午回市区吃饭休息。\n要我把「周六上午东湖」记进日历吗？"))
        assertEquals("这车贷三年压力不小。要我说，先别买。", ThinkFilter.stripTrailingOffer("这车贷三年压力不小。要我说，先别买。"))
    }

    @Test fun `建提醒被拦下了就不能说排好了提醒`() {
        val t = ThinkFilter.dropReminderClaims("目标已建好。\n\n另外给你排了每晚 20:30 的读书提醒，每天响一次。\n\n今天就能做的小事：翻开书。")
        assertFalse(t, t.contains("提醒"))
        assertTrue(t, t.contains("目标已建好") && t.contains("翻开书"))
        // 事项自己会催办的说法不动
        val m = "已记下，截止前 3 天、前 1 天和当天会提醒你。"
        assertEquals(m, ThinkFilter.dropReminderClaims(m))
    }

    @Test fun truncatedAnswers() {
        assertTrue(ThinkFilter.looksTruncated("具体动作包括：\n\n1. **连续一周每天18:00点公司的减肥餐**（2026-07-26）\n2. **"))
        assertTrue(ThinkFilter.looksTruncated("具体动作包括："))
        assertTrue(ThinkFilter.looksTruncated("1. **连续一周每天"))
        assertTrue(ThinkFilter.looksTruncated("具体动作包括：\n\n1. 连续一周每天"))
        assertFalse(ThinkFilter.looksTruncated("1. 送儿子上学（2026-10-07）\n2. 拉伸"))
        assertFalse(ThinkFilter.looksTruncated("今天没有提醒。"))
        assertFalse(ThinkFilter.looksTruncated("你跑的是 **1 公里**（2026-08-02）。"))
    }
}
